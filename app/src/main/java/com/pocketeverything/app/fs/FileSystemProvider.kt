package com.pocketeverything.app.fs

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import com.pocketeverything.app.BuildConfig
import com.pocketeverything.app.filter.FilterEngine
import com.pocketeverything.app.ipc.IPrivilegedFsService
import com.pocketeverything.app.search.AccessMode
import com.topjohnwu.superuser.Shell
import com.topjohnwu.superuser.ipc.RootService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream

object StorageRootsHelper {
    fun getNormalStorageRoots(context: Context): List<String> {
        val roots = LinkedHashSet<String>()
        val primary = Environment.getExternalStorageDirectory().absolutePath
        if (File(primary).exists()) roots.add(primary)

        val externalDirs = context.getExternalFilesDirs(null)
        for (dir in externalDirs) {
            if (dir == null) continue
            val p = dir.absolutePath
            val androidIdx = p.indexOf("/Android/data")
            if (androidIdx > 0) {
                val volRoot = p.substring(0, androidIdx)
                if (File(volRoot).exists()) roots.add(volRoot)
            }
        }
        return roots.toList()
    }

    fun getHotDirectories(context: Context): List<String> {
        val list = LinkedHashSet<String>()
        for (root in getNormalStorageRoots(context)) {
            list.add(root)
            val prioritySubDirs = listOf(
                "$root/Download",
                "$root/Download/WeiXin",
                "$root/Download/QuarkDownloads",
                "$root/Download/Browser",
                "$root/Documents",
                "$root/DCIM",
                "$root/DCIM/Camera",
                "$root/DCIM/Screenshots",
                "$root/Pictures",
                "$root/Pictures/Screenshots",
                "$root/Pictures/WeiXin",
                "$root/Movies",
                "$root/Music"
            )
            for (p in prioritySubDirs) {
                if (File(p).isDirectory) list.add(p)
            }
            val topDirs = listOf(
                "$root/Download",
                "$root/Documents",
                "$root/DCIM",
                "$root/Pictures",
                "$root/Movies",
                "$root/Music"
            )
            for (top in topDirs) {
                val f = File(top)
                if (f.isDirectory && f.canRead()) {
                    f.listFiles()?.asSequence()
                        ?.filter { it.isDirectory && !it.name.startsWith('.') && it.canRead() }
                        ?.sortedByDescending { it.lastModified() }
                        ?.take(12)
                        ?.forEach { sub ->
                            if (list.size < 64) {
                                list.add(sub.absolutePath)
                            }
                        }
                }
            }
            list.add("$root/Android/data/com.tencent.mm/MicroMsg/Download")
            list.add("$root/Android/data/com.tencent.mobileqq/Tencent/QQfile_recv")
        }
        return list.filter { File(it).exists() || it.contains("Android/data") }
    }
}

sealed interface ModeAvailability {
    data object Ready : ModeAvailability
    data class NeedsPermission(val reason: String) : ModeAvailability
    data class Unavailable(val reason: String) : ModeAvailability
}

interface FileSystemProvider {
    val mode: AccessMode
    suspend fun checkAvailability(): ModeAvailability
    suspend fun scanFullTree(
        filterEngine: FilterEngine,
        onBatch: suspend (List<ScannedFileRecord>) -> Unit
    ): Int
    suspend fun scanFullTree(
        filterEngine: FilterEngine,
        onDirListed: (String) -> Unit,
        onBatch: suspend (List<ScannedFileRecord>) -> Unit
    ): Int = scanFullTree(filterEngine) { batch ->
        batch.map { it.parentPath }.distinct().forEach(onDirListed)
        onBatch(batch)
    }
    suspend fun scanDirectories(
        roots: List<String>,
        filterEngine: FilterEngine,
        onBatch: suspend (List<ScannedFileRecord>) -> Unit
    ): Int
    suspend fun scanDirectories(
        roots: List<String>,
        filterEngine: FilterEngine,
        onDirListed: (String) -> Unit,
        onBatch: suspend (List<ScannedFileRecord>) -> Unit
    ): Int = scanDirectories(roots, filterEngine) { batch ->
        for (r in batch) onDirListed(r.parentPath)
        onBatch(batch)
    }
    suspend fun listDirectChildren(
        dirs: List<String>,
        filterEngine: FilterEngine,
        onBatch: suspend (List<ScannedFileRecord>) -> Unit
    ): Int
    suspend fun listDirectChildren(
        dirs: List<String>,
        filterEngine: FilterEngine,
        onDirListed: (String) -> Unit,
        onBatch: suspend (List<ScannedFileRecord>) -> Unit
    ): Int = listDirectChildren(dirs, filterEngine) { batch ->
        for (r in batch) onDirListed(r.parentPath)
        onBatch(batch)
    }
    suspend fun statDirectories(dirPaths: List<String>): Map<String, Long>
    suspend fun statPaths(paths: List<String>): Map<String, Long>
    suspend fun <T> openFileStream(path: String, maxBytes: Long, block: suspend (InputStream) -> T): T
    suspend fun copyFileTo(path: String, targetFile: File, maxBytes: Long): Boolean
    suspend fun deletePath(path: String): Boolean = false
}

class NormalFileProvider(
    private val context: Context
) : FileSystemProvider {
    override val mode: AccessMode = AccessMode.NORMAL

    override suspend fun checkAvailability(): ModeAvailability {
        val granted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            context.checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED
        }
        return if (granted) {
            ModeAvailability.Ready
        } else {
            ModeAvailability.NeedsPermission("需要授予“所有文件访问权限”，才能索引文档与下载目录")
        }
    }

    override suspend fun scanFullTree(
        filterEngine: FilterEngine,
        onBatch: suspend (List<ScannedFileRecord>) -> Unit
    ): Int {
        val roots = StorageRootsHelper.getNormalStorageRoots(context)
        return scanDirectories(roots, filterEngine, onBatch)
    }

    override suspend fun scanFullTree(
        filterEngine: FilterEngine,
        onDirListed: (String) -> Unit,
        onBatch: suspend (List<ScannedFileRecord>) -> Unit
    ): Int = scanDirectories(StorageRootsHelper.getNormalStorageRoots(context), filterEngine, onDirListed, onBatch)

    override suspend fun scanDirectories(
        roots: List<String>,
        filterEngine: FilterEngine,
        onBatch: suspend (List<ScannedFileRecord>) -> Unit
    ): Int = walkToPipe(roots, filterEngine, recursive = true, onDirListed = {}, onBatch = onBatch)

    override suspend fun scanDirectories(
        roots: List<String>,
        filterEngine: FilterEngine,
        onDirListed: (String) -> Unit,
        onBatch: suspend (List<ScannedFileRecord>) -> Unit
    ): Int = walkToPipe(roots, filterEngine, recursive = true, onDirListed = onDirListed, onBatch = onBatch)

    override suspend fun listDirectChildren(
        dirs: List<String>,
        filterEngine: FilterEngine,
        onBatch: suspend (List<ScannedFileRecord>) -> Unit
    ): Int = walkToPipe(dirs, filterEngine, recursive = false, onDirListed = {}, onBatch = onBatch)

    override suspend fun listDirectChildren(
        dirs: List<String>,
        filterEngine: FilterEngine,
        onDirListed: (String) -> Unit,
        onBatch: suspend (List<ScannedFileRecord>) -> Unit
    ): Int = walkToPipe(dirs, filterEngine, recursive = false, onDirListed = onDirListed, onBatch = onBatch)

    private suspend fun walkToPipe(
        roots: List<String>,
        filterEngine: FilterEngine,
        recursive: Boolean,
        onDirListed: (String) -> Unit,
        onBatch: suspend (List<ScannedFileRecord>) -> Unit
    ): Int = withContext(Dispatchers.IO) {
        if (roots.isEmpty()) return@withContext 0
        val pipe = ParcelFileDescriptor.createPipe()
        val readEnd = pipe[0]
        val writeEnd = pipe[1]
        val excludedPrefixes = (
            filterEngine.getRootExcludedPrefixes(AccessMode.NORMAL).toList() +
                listOf("/storage/emulated/0/Android/data", "/storage/emulated/0/Android/obb")
            ).toTypedArray()
        val excludedDirNames = filterEngine.getExcludedDirNames()

        coroutineScope {
            val writeJob = async(Dispatchers.IO) {
                ParcelFileDescriptor.AutoCloseOutputStream(writeEnd).use { rawOut ->
                    BinaryTreeStreamCodec.Writer(rawOut).use { writer ->
                        PrivilegedTreeWalker.walk(
                            roots = roots.toTypedArray(),
                            excludedPrefixes = excludedPrefixes,
                            excludedDirNames = excludedDirNames,
                            includedPrefixes = filterEngine.includedPrefixes(),
                            deduplicateMounts = filterEngine.config.deduplicateMounts,
                            writer = writer,
                            recursive = recursive
                        )
                    }
                }
            }
            try {
                var total = 0
                ParcelFileDescriptor.AutoCloseInputStream(readEnd).use { rawIn ->
                    total = BinaryTreeStreamCodec.readStream(
                        rawIn = rawIn,
                        accessMode = AccessMode.NORMAL,
                        onDirListed = onDirListed,
                        onBatch = onBatch
                    )
                }
                writeJob.await()
                total
            } catch (t: Throwable) {
                runCatching { readEnd.close() }
                runCatching { writeEnd.close() }
                writeJob.cancel()
                throw t
            }
        }
    }

    override suspend fun statDirectories(dirPaths: List<String>): Map<String, Long> =
        statBatch(dirPaths, requireDir = true)

    override suspend fun statPaths(paths: List<String>): Map<String, Long> =
        statBatch(paths, requireDir = false)

    private suspend fun statBatch(paths: List<String>, requireDir: Boolean): Map<String, Long> =
        withContext(Dispatchers.IO) {
            if (paths.isEmpty()) return@withContext emptyMap()
            val mtimes = PrivilegedTreeWalker.statPaths(paths.toTypedArray(), requireDir = requireDir)
            val map = HashMap<String, Long>(paths.size)
            for (i in paths.indices) {
                if (mtimes[i] >= 0L) map[paths[i]] = mtimes[i]
            }
            map
        }

    override suspend fun <T> openFileStream(
        path: String,
        maxBytes: Long,
        block: suspend (InputStream) -> T
    ): T = withContext(Dispatchers.IO) {
        FileInputStream(File(path)).use { input ->
            block(input)
        }
    }

    override suspend fun copyFileTo(path: String, targetFile: File, maxBytes: Long): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            FileInputStream(File(path)).use { input ->
                FileOutputStream(targetFile).use { out ->
                    input.copyTo(out)
                }
            }
            true
        }.getOrDefault(false)
    }

    override suspend fun deletePath(path: String): Boolean = withContext(Dispatchers.IO) {
        DeletionSafetyGuard.deleteRecursivelyNoFollow(path)
    }
}

/**
 * Shared client wrapper for RootService (libsu) and Shizuku UserService.
 */
class PrivilegedFileProvider(
    private val context: Context,
    override val mode: AccessMode
) : FileSystemProvider {

    @Volatile
    private var service: IPrivilegedFsService? = null

    private val bindMutex = Mutex()
    private var rootConn: ServiceConnection? = null
    private var shizukuConn: ServiceConnection? = null
    private var shizukuArgs: Shizuku.UserServiceArgs? = null

    override suspend fun checkAvailability(): ModeAvailability {
        return when (mode) {
            AccessMode.ROOT -> {
                val hasRoot = withContext(Dispatchers.IO) {
                    runCatching {
                        val cached = Shell.getCachedShell()
                        if (cached != null && !cached.isRoot) {
                            runCatching { cached.close() }
                        }
                        Shell.getShell().isRoot
                    }.getOrDefault(false)
                }
                if (hasRoot) ModeAvailability.Ready
                else ModeAvailability.Unavailable("当前设备未授予 Root 权限或未 Root（若刚在管理器放行请点重新检测）")
            }
            AccessMode.SHIZUKU -> {
                val alive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
                if (!alive) {
                    return ModeAvailability.Unavailable("Shizuku 服务未运行，请先启动 Shizuku")
                }
                val preV11 = runCatching { Shizuku.isPreV11() }.getOrDefault(false)
                if (preV11) {
                    return ModeAvailability.Unavailable("Shizuku 版本过低（需 v11 及以上）")
                }
                val granted = runCatching {
                    Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
                }.getOrDefault(false)
                if (granted) ModeAvailability.Ready
                else ModeAvailability.NeedsPermission("请在 Shizuku 中授权 Pinpoint")
            }
            AccessMode.NORMAL -> ModeAvailability.Ready
        }
    }

    private suspend fun ensureBound(): IPrivilegedFsService {
        val current = service
        if (current != null && current.asBinder().isBinderAlive) return current

        return bindMutex.withLock {
            val recheck = service
            if (recheck != null && recheck.asBinder().isBinderAlive) return@withLock recheck
            service = null
            when (mode) {
                AccessMode.ROOT -> bindRootService()
                AccessMode.SHIZUKU -> bindShizukuService()
                AccessMode.NORMAL -> error("Normal mode does not use privileged binder")
            }
        }
    }

    private suspend fun bindRootService(): IPrivilegedFsService {
        val deferred = CompletableDeferred<IPrivilegedFsService>()
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                val stub = IPrivilegedFsService.Stub.asInterface(binder)
                service = stub
                if (!deferred.isCompleted) deferred.complete(stub)
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                service = null
            }
        }
        rootConn = conn
        withContext(Dispatchers.Main) {
            val intent = Intent(context, RootFsService::class.java)
            RootService.bind(intent, conn)
        }
        val bound = withTimeoutOrNull(12_000L) { deferred.await() }
        if (bound == null) {
            runCatching {
                withContext(Dispatchers.Main) { RootService.unbind(conn) }
            }
            if (rootConn === conn) rootConn = null
            error("RootService 绑定超时，请检查 Root 授权状态")
        }
        return bound
    }

    private suspend fun bindShizukuService(): IPrivilegedFsService {
        val deferred = CompletableDeferred<IPrivilegedFsService>()
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                if (binder == null || !binder.isBinderAlive) {
                    if (!deferred.isCompleted) {
                        deferred.completeExceptionally(IllegalStateException("Shizuku Binder 无效"))
                    }
                    return
                }
                val stub = IPrivilegedFsService.Stub.asInterface(binder)
                service = stub
                if (!deferred.isCompleted) deferred.complete(stub)
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                service = null
            }
        }
        val args = Shizuku.UserServiceArgs(
            ComponentName(context.packageName, ShizukuFsService::class.java.name)
        )
            .daemon(false)
            .processNameSuffix("shizuku_fs")
            .tag("pocket_shizuku_fs")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)

        if (!runCatching { Shizuku.pingBinder() }.getOrDefault(false)) {
            error("Shizuku 服务未运行或暂未连接")
        }

        shizukuConn = conn
        shizukuArgs = args
        withContext(Dispatchers.Main) {
            runCatching {
                Shizuku.bindUserService(args, conn)
            }.onFailure { err ->
                if (!deferred.isCompleted) deferred.completeExceptionally(err)
            }
        }
        val bound = withTimeoutOrNull(12_000L) { deferred.await() }
        if (bound == null) {
            runCatching {
                withContext(Dispatchers.Main) { Shizuku.unbindUserService(args, conn, true) }
            }
            if (shizukuConn === conn) shizukuConn = null
            error("Shizuku UserService 启动超时，请确认 Shizuku 正常运行并已授权")
        }
        return bound
    }

    override suspend fun scanFullTree(
        filterEngine: FilterEngine,
        onBatch: suspend (List<ScannedFileRecord>) -> Unit
    ): Int {
        val roots = if (mode == AccessMode.ROOT) {
            listOf("/")
        } else {
            StorageRootsHelper.getNormalStorageRoots(context)
        }
        return scanDirectories(roots, filterEngine, onBatch)
    }

    override suspend fun scanFullTree(
        filterEngine: FilterEngine,
        onDirListed: (String) -> Unit,
        onBatch: suspend (List<ScannedFileRecord>) -> Unit
    ): Int = scanDirectories(if (mode == AccessMode.ROOT) listOf("/") else StorageRootsHelper.getNormalStorageRoots(context), filterEngine, onDirListed, onBatch)

    override suspend fun scanDirectories(
        roots: List<String>,
        filterEngine: FilterEngine,
        onBatch: suspend (List<ScannedFileRecord>) -> Unit
    ): Int = walkPrivilegedPipe(roots, filterEngine, recursive = true, onDirListed = {}, onBatch = onBatch)

    override suspend fun scanDirectories(
        roots: List<String>,
        filterEngine: FilterEngine,
        onDirListed: (String) -> Unit,
        onBatch: suspend (List<ScannedFileRecord>) -> Unit
    ): Int = walkPrivilegedPipe(roots, filterEngine, recursive = true, onDirListed = onDirListed, onBatch = onBatch)

    override suspend fun listDirectChildren(
        dirs: List<String>,
        filterEngine: FilterEngine,
        onBatch: suspend (List<ScannedFileRecord>) -> Unit
    ): Int = walkPrivilegedPipe(dirs, filterEngine, recursive = false, onDirListed = {}, onBatch = onBatch)

    override suspend fun listDirectChildren(
        dirs: List<String>,
        filterEngine: FilterEngine,
        onDirListed: (String) -> Unit,
        onBatch: suspend (List<ScannedFileRecord>) -> Unit
    ): Int = walkPrivilegedPipe(dirs, filterEngine, recursive = false, onDirListed = onDirListed, onBatch = onBatch)

    private suspend fun walkPrivilegedPipe(
        roots: List<String>,
        filterEngine: FilterEngine,
        recursive: Boolean,
        onDirListed: (String) -> Unit,
        onBatch: suspend (List<ScannedFileRecord>) -> Unit
    ): Int {
        if (roots.isEmpty()) return 0
        var total = 0
        // Chunk large path lists so IPC transactions never exceed Binder's TransactionTooLargeException limit.
        for (chunk in roots.chunked(500)) {
            total += walkPrivilegedPipeChunk(chunk, filterEngine, recursive, onDirListed, onBatch)
        }
        return total
    }

    private suspend fun walkPrivilegedPipeChunk(
        roots: List<String>,
        filterEngine: FilterEngine,
        recursive: Boolean,
        onDirListed: (String) -> Unit,
        onBatch: suspend (List<ScannedFileRecord>) -> Unit
    ): Int = coroutineScope {
        val svc = ensureBound()
        val pipe = ParcelFileDescriptor.createPipe()
        val readEnd = pipe[0]
        val writeEnd = pipe[1]
        val excludedPrefixes = filterEngine.getRootExcludedPrefixes(mode)
        val excludedDirNames = filterEngine.getExcludedDirNames()

        val remoteJob = async(Dispatchers.IO) {
            try {
                if (recursive) {
                    svc.scanTreeToPipe(
                        roots.toTypedArray(),
                        excludedPrefixes,
                        excludedDirNames,
                        filterEngine.includedPrefixes(),
                        filterEngine.config.deduplicateMounts,
                        writeEnd
                    )
                } else {
                    svc.listDirectChildrenToPipe(
                        roots.toTypedArray(),
                        excludedPrefixes,
                        excludedDirNames,
                        filterEngine.includedPrefixes(),
                        filterEngine.config.deduplicateMounts,
                        writeEnd
                    )
                }
            } finally {
                runCatching { writeEnd.close() }
            }
        }

        try {
            var total = 0
            withContext(Dispatchers.IO) {
                ParcelFileDescriptor.AutoCloseInputStream(readEnd).use { rawIn ->
                    total = BinaryTreeStreamCodec.readStream(
                        rawIn = rawIn,
                        accessMode = mode,
                        batchSize = 1500,
                        onDirListed = onDirListed,
                        onBatch = onBatch
                    )
                }
            }
            remoteJob.await()
            total
        } catch (t: Throwable) {
            remoteJob.cancel()
            abortIpc(t, readEnd, writeEnd)
        }
    }

    override suspend fun statDirectories(dirPaths: List<String>): Map<String, Long> =
        statInChunks(dirPaths) { svc, chunk -> svc.statDirectories(chunk) }

    override suspend fun statPaths(paths: List<String>): Map<String, Long> =
        statInChunks(paths) { svc, chunk -> svc.statPaths(chunk) }

    private suspend fun statInChunks(
        paths: List<String>,
        rpc: (IPrivilegedFsService, Array<String>) -> LongArray
    ): Map<String, Long> = withContext(Dispatchers.IO) {
        if (paths.isEmpty()) return@withContext emptyMap()
        val svc = ensureBound()
        val map = HashMap<String, Long>(paths.size)
        for (chunk in paths.chunked(2500)) {
            val mtimes = try {
                rpc(svc, chunk.toTypedArray())
            } catch (t: Throwable) {
                abortIpc(t)
            }
            for (i in chunk.indices) {
                if (i < mtimes.size && mtimes[i] >= 0L) {
                    map[chunk[i]] = mtimes[i]
                }
            }
        }
        map
    }

    override suspend fun <T> openFileStream(
        path: String,
        maxBytes: Long,
        block: suspend (InputStream) -> T
    ): T = coroutineScope {
        // Fast path: if file is directly readable without IPC overhead, read locally
        val localFile = File(path)
        if (localFile.isFile && localFile.canRead()) {
            return@coroutineScope withContext(Dispatchers.IO) {
                FileInputStream(localFile).use { block(it) }
            }
        }

        val svc = ensureBound()
        val pipe = ParcelFileDescriptor.createPipe()
        val readEnd = pipe[0]
        val writeEnd = pipe[1]

        try {
            val copyJob = async(Dispatchers.IO) {
                try {
                    svc.copyFileToFd(path, writeEnd, maxBytes)
                } finally {
                    runCatching { writeEnd.close() }
                }
            }

            val result = withContext(Dispatchers.IO) {
                ParcelFileDescriptor.AutoCloseInputStream(readEnd).use { input ->
                    block(input)
                }
            }
            copyJob.await()
            result
        } catch (t: Throwable) {
            abortIpc(t, readEnd, writeEnd)
        }
    }

    private fun abortIpc(t: Throwable, vararg pfds: ParcelFileDescriptor): Nothing {
        for (pfd in pfds) runCatching { pfd.close() }
        if (service?.asBinder()?.isBinderAlive != true) service = null
        throw t
    }

    override suspend fun copyFileTo(path: String, targetFile: File, maxBytes: Long): Boolean {
        return runCatching {
            openFileStream(path, maxBytes) { input ->
                FileOutputStream(targetFile).use { out ->
                    input.copyTo(out)
                }
            }
            targetFile.exists() && targetFile.length() > 0L
        }.getOrDefault(false)
    }

    override suspend fun deletePath(path: String): Boolean = withContext(Dispatchers.IO) {
        val check = DeletionSafetyGuard.evaluate(path)
        if (check.risk == DeletionRisk.BLOCKED) return@withContext false
        val svc = ensureBound()
        try {
            svc.deletePath(check.normalizedPath)
        } catch (t: Throwable) {
            abortIpc(t)
        }
    }

    fun unbind() {
        runCatching {
            rootConn?.let { RootService.unbind(it) }
        }
        runCatching {
            val args = shizukuArgs
            val conn = shizukuConn
            if (args != null && conn != null) {
                Shizuku.unbindUserService(args, conn, true)
            }
        }
        service = null
    }
}
