package com.pocketeverything.app.indexer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.FileObserver
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.pocketeverything.app.MainActivity
import com.pocketeverything.app.PocketEverythingApp
import com.pocketeverything.app.R
import com.pocketeverything.app.fs.StorageRootsHelper
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Optional persistent background monitor service (disabled by default).
 * Combines MediaStore ContentObserver + FileObserver on hot folders + interactive heartbeat
 * with debounced incremental refresh and live notification status.
 */
class RealtimeMonitorService : Service() {

    private val exceptionHandler = CoroutineExceptionHandler { _, _ -> }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + exceptionHandler)
    private val observers = mutableListOf<FileObserver>()
    private var mediaObserver: ContentObserver? = null
    private var screenReceiver: BroadcastReceiver? = null
    private var debounceJob: Job? = null
    private var firstPendingEventMs: Long = 0L

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        try {
            val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            } else {
                0
            }
            ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(), fgsType)
        } catch (_: Throwable) {
            stopSelf()
            return
        }
        registerWatchers()
        registerScreenReceiver()
        startInteractiveHeartbeat()
        observeSyncNotifications()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = applicationContext as? PocketEverythingApp
        if (app != null && !app.container.settingsRepository.settings.value.realtimeMonitorEnabled) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        runCatching { stopSelf() }
    }

    override fun onDestroy() {
        observers.forEach { runCatching { it.stopWatching() } }
        observers.clear()
        mediaObserver?.let { runCatching { contentResolver.unregisterContentObserver(it) } }
        screenReceiver?.let { runCatching { unregisterReceiver(it) } }
        screenReceiver = null
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun registerScreenReceiver() {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_USER_PRESENT, Intent.ACTION_SCREEN_ON -> triggerSilentHotRefresh()
                }
            }
        }
        screenReceiver = receiver
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        runCatching {
            ContextCompat.registerReceiver(this, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        }
    }

    /**
     * Lightweight periodic check only while screen is interactive (zero wakeups while screen is off),
     * catching writes in directories that FileObserver/MediaStore cannot observe (e.g. /Android/data).
     */
    private fun startInteractiveHeartbeat() {
        scope.launch {
            while (isActive) {
                delay(INTERACTIVE_HEARTBEAT_MS)
                val pm = getSystemService(PowerManager::class.java)
                if (pm?.isInteractive == true) {
                    triggerSilentHotRefresh()
                }
            }
        }
    }

    private fun observeSyncNotifications() {
        val app = applicationContext as? PocketEverythingApp ?: return
        scope.launch {
            var lastGen = app.container.indexManager.progress.value.syncGeneration
            app.container.indexManager.progress
                .map { it.syncGeneration to it.stats.totalEntries }
                .distinctUntilChanged()
                .collect { (gen, total) ->
                    if (gen != lastGen && total > 0L) {
                        lastGen = gen
                        val timeStr = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
                        updateNotification("已索引 $total 项 · $timeStr 自动同步")
                    }
                }
        }
    }

    private fun triggerSilentHotRefresh() {
        val app = applicationContext as? PocketEverythingApp ?: return
        app.container.indexManager.startQuickHotDirsRefresh(
            silentIfUnavailable = true,
            hotStorageOnly = true
        )
    }

    private fun registerWatchers() {
        val dirs = StorageRootsHelper.getHotDirectories(this)
            .map { File(it) }
            .filter { it.exists() && it.isDirectory && it.canRead() }

        val mask = FileObserver.CREATE or FileObserver.DELETE or
            FileObserver.MOVED_FROM or FileObserver.MOVED_TO or FileObserver.CLOSE_WRITE

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && dirs.isNotEmpty()) {
            val multiObserver = object : FileObserver(dirs, mask) {
                override fun onEvent(event: Int, path: String?) {
                    scheduleDebouncedSync()
                }
            }
            runCatching { multiObserver.startWatching() }
            observers.add(multiObserver)
        } else {
            for (d in dirs) {
                @Suppress("DEPRECATION")
                val single = object : FileObserver(d.absolutePath, mask) {
                    override fun onEvent(event: Int, path: String?) {
                        scheduleDebouncedSync()
                    }
                }
                runCatching { single.startWatching() }
                observers.add(single)
            }
        }

        val obs = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean, uri: Uri?) {
                scheduleDebouncedSync()
            }
        }
        mediaObserver = obs
        runCatching {
            contentResolver.registerContentObserver(
                MediaStore.Files.getContentUri("external"),
                true,
                obs
            )
        }
    }

    private fun scheduleDebouncedSync() {
        val app = applicationContext as? PocketEverythingApp
        app?.container?.indexManager?.markExternalFsDirty()

        val now = SystemClock.elapsedRealtime()
        synchronized(this) {
            val active = debounceJob?.isActive == true
            if (!active) {
                firstPendingEventMs = now
            } else if (now - firstPendingEventMs >= MAX_DEBOUNCE_WAIT_MS) {
                return
            }
            debounceJob?.cancel()
            debounceJob = scope.launch {
                delay(DEBOUNCE_MS)
                synchronized(this@RealtimeMonitorService) {
                    firstPendingEventMs = 0L
                }
                val targetApp = applicationContext as? PocketEverythingApp ?: return@launch
                targetApp.container.indexManager.startQuickHotDirsRefresh(
                    silentIfUnavailable = true,
                    hotStorageOnly = true
                )
            }
        }
    }

    private fun createNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        val ch = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.monitor_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.monitor_channel_desc)
            setShowBadge(false)
        }
        nm.createNotificationChannel(ch)
    }

    private fun updateNotification(contentText: String) {
        runCatching {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            nm.notify(NOTIFICATION_ID, buildNotification(contentText))
        }
    }

    private fun buildNotification(
        contentText: String = "正在静默追踪新建文档与下载目录变更"
    ): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_search)
            .setContentTitle("Pinpoint 实时监听中")
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openIntent)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "pocket_monitor_channel"
        private const val NOTIFICATION_ID = 1001
        private const val DEBOUNCE_MS = 1_000L
        private const val MAX_DEBOUNCE_WAIT_MS = 3_000L
        private const val INTERACTIVE_HEARTBEAT_MS = 25_000L

        fun start(context: Context) {
            val intent = Intent(context, RealtimeMonitorService::class.java)
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, RealtimeMonitorService::class.java))
        }
    }
}
