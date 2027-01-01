package io.github.bszapp.wifitoolbox.hashcat

import android.content.Context
import android.os.ParcelFileDescriptor
import android.util.AtomicFile
import io.github.bszapp.wifitoolbox.contract.hashcat.*
import io.github.bszapp.wifitoolbox.service.IHashcatCallback
import io.github.bszapp.wifitoolbox.service.IMainService
import java.io.File
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** App 保管持久文件，运行状态只镜像服务；Compose/ViewModel 不持有第二份任务数据。 */
class HashcatTaskController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val reportError: (String, String, Throwable, String?) -> Unit,
) : IHashcatController {
    private val lock = Any()
    private val storeLock = Any()
    private val root = File(context.filesDir, "hashcat-tasks")
    private val snapshots = linkedMapOf<String, HashcatTaskSnapshot>()
    private val dirtySnapshots = linkedSetOf<String>()
    private val changingTasks = mutableSetOf<String>()
    private val deletedTasks = mutableSetOf<String>()
    private var writeScheduled = false
    private val snapshotWriter = Executors.newSingleThreadScheduledExecutor {
        Thread(it, "hashcat-history-writer").apply { isDaemon = true }
    }
    private val _history = MutableStateFlow<List<HashcatTaskSnapshot>>(emptyList())
    override val history = _history.asStateFlow()
    private val _connected = MutableStateFlow(false)
    override val connected = _connected.asStateFlow()
    private val _memory = MutableStateFlow<HashcatMemorySnapshot?>(null)
    override val memory = _memory.asStateFlow()
    private val _kernels = MutableStateFlow<HashcatKernelSnapshot?>(null)
    override val kernels = _kernels.asStateFlow()
    private val _kernelMissingEvents = MutableSharedFlow<HashcatKernelMissingEvent>(extraBufferCapacity = 8)
    override val kernelMissingEvents = _kernelMissingEvents.asSharedFlow()
    private val program by lazy { File(context.applicationInfo.nativeLibraryDir, "libhashcat.so") }
    private val programHash by lazy {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        program.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) { val count = input.read(buffer); if (count < 0) break; digest.update(buffer, 0, count) }
        }
        digest.digest().joinToString("") { "%02x".format(it) }
    }
    private var binding: Binding? = null
    private class Binding(val service: IMainService, val callback: IHashcatCallback) {
        val ready = CompletableFuture<Unit>()
    }

    init {
        scope.launch(Dispatchers.IO) {
            synchronized(storeLock) {
                root.listFiles()?.filter { it.isDirectory }?.forEach { dir ->
                    val file = File(dir, "snapshot.json")
                    if (file.isFile) runCatching {
                        val snapshot = readSnapshot(file)
                        synchronized(lock) { if (snapshot.id !in snapshots) snapshots[snapshot.id] = snapshot }
                    }.onFailure { report("读取 Hashcat 历史", it) }
                }
                publish()
            }
        }
    }

    fun connect(service: IMainService) {
        lateinit var next: Binding
        val callback = object : IHashcatCallback.Stub() {
            override fun onHashcatKernelChanged() {
                scope.launch(Dispatchers.IO) {
                    if (isCurrent(next)) runCatching { fetchKernels(next) }.onFailure { report("读取 Hashcat 内核编译进度", it) }
                }
            }
            override fun onHashcatKernelMissing(taskId: String, reason: String) {
                if (isCurrent(next)) _kernelMissingEvents.tryEmit(HashcatKernelMissingEvent(taskId, reason))
            }
            override fun onHashcatMemoryChanged() {
                scope.launch(Dispatchers.IO) {
                    if (isCurrent(next)) runCatching { fetchMemory(next) }.onFailure { report("读取 Hashcat 内存", it) }
                }
            }
            override fun onHashcatChanged(taskId: String) {
                scope.launch(Dispatchers.IO) { if (isCurrent(next)) runCatching { fetch(next, taskId) }.onFailure { report("读取 Hashcat 进度", it) } }
            }
            override fun saveHashcatBackup(taskId: String, backup: ParcelFileDescriptor): Boolean {
                return try {
                    check(isCurrent(next)) { "服务会话已改变" }
                    synchronized(storeLock) {
                        if (synchronized(lock) { taskId in deletedTasks }) return true
                        val dir = taskDirectory(taskId)
                        val staging = File(root, ".backup-${UUID.randomUUID()}")
                        try {
                            HashcatFiles.unpack(ParcelFileDescriptor.AutoCloseInputStream(backup), staging)
                            val snapshot = readSnapshot(File(staging, "snapshot.json"))
                            require(snapshot.id == taskId && !snapshot.active) { "任务备份状态无效" }
                            staging.listFiles().orEmpty().filter { it.name != "snapshot.json" }.forEach { source ->
                                atomicCopy(source, File(dir, source.name))
                            }
                            check(File(dir, "handshake.hc22000").isFile && File(dir, "dictionary.txt").isFile)
                            save(snapshot)
                        } finally {
                            if (staging.exists()) staging.walkBottomUp().forEach { check(it.delete()) }
                        }
                    }
                    true
                } catch (error: Throwable) { report("保存 Hashcat 恢复数据", error); false }
                finally { runCatching { backup.close() } }
            }
        }
        next = Binding(service, callback)
        val old = synchronized(lock) { binding.also { binding = next; _connected.value = false; _memory.value = null; _kernels.value = null } }
        old?.ready?.completeExceptionally(IllegalStateException("服务会话已改变"))
        old?.let { scope.launch(Dispatchers.IO) { runCatching { it.service.unregisterHashcatCallback(it.callback) } } }
        scope.launch(Dispatchers.IO) {
            try {
                service.registerHashcatCallback(callback)
                if (!isCurrent(next)) {
                    next.ready.completeExceptionally(IllegalStateException("服务会话已改变"))
                    service.unregisterHashcatCallback(callback)
                    return@launch
                }
                next.ready.complete(Unit)
                _connected.value = true
                fetchMemory(next)
                var offset = 0
                while (isCurrent(next)) {
                    val ids = service.getHashcatTaskIds(offset)
                    ids.forEach { fetch(next, it) }
                    if (ids.size < 64) break
                    offset += ids.size
                }
            } catch (error: Throwable) {
                next.ready.completeExceptionally(error)
                if (isCurrent(next)) report("订阅 Hashcat 任务", error)
            }
        }
    }

    fun disconnect() {
        val previous = synchronized(lock) { binding.also { binding = null; _connected.value = false; _memory.value = null; _kernels.value = null } }
        previous?.ready?.completeExceptionally(IllegalStateException("服务已断开"))
        previous?.let { scope.launch(Dispatchers.IO) { runCatching { it.service.unregisterHashcatCallback(it.callback) } } }
        // 历史属于 App；正常退出服务的任务已经由服务备份为 PAUSED 或结束态。
    }

    override suspend fun start(handshake: String, dictionary: File, dictionaryNames: List<String>, mode: HashcatMode): String = withContext(Dispatchers.IO) {
        val active = requireBinding()
        val lines = handshake.lineSequence().filter { it.isNotBlank() }.toList()
        require(lines.isNotEmpty() && lines.all(HashcatNetwork::isValidHandshake)) { "请输入有效的握手文本" }
        require(dictionary.isFile && dictionary.length() > 0) { "字典为空" }
        val id = UUID.randomUUID().toString()
        val snapshot = HashcatTaskSnapshot(id, System.currentTimeMillis(), dictionaryNames = dictionaryNames,
            networks = HashcatNetwork.fromHandshake(handshake), mode = mode)
        synchronized(storeLock) {
            val dir = taskDirectory(id)
            AtomicFile(File(dir, "handshake.hc22000")).let { atomic ->
                val out = atomic.startWrite()
                try { out.write((lines.joinToString("\n") + "\n").toByteArray()); atomic.finishWrite(out) }
                catch (error: Throwable) { atomic.failWrite(out); throw error }
            }
            atomicCopy(dictionary, File(dir, "dictionary.txt"))
            save(snapshot)
        }
        try {
            upload(active, id, resume = false)
            fetch(active, id)
        } catch (error: Throwable) {
            synchronized(storeLock) { save(snapshot.copy(state = HashcatTaskState.FAILED, step = "启动失败", error = error.message, revision = 1)) }
            throw error
        }
        id
    }

    override suspend fun retry(taskId: String): String = withContext(Dispatchers.IO) {
        val active = requireBinding()
        synchronized(lock) {
            check(taskId in snapshots && taskId !in deletedTasks) { "任务不存在" }
            check(changingTasks.add(taskId)) { "任务正在修改" }
        }
        try {
            val (handshake, before) = synchronized(storeLock) {
                val dir = taskDirectory(taskId)
                val handshakeFile = File(dir, "handshake.hc22000")
                val dictionaryFile = File(dir, "dictionary.txt")
                check(handshakeFile.isFile) { "任务未保留握手文件，无法重试" }
                check(dictionaryFile.isFile && dictionaryFile.length() > 0) { "任务未保留字典文件，无法重试" }
                val existing = synchronized(lock) { snapshots[taskId] } ?: error("任务不存在")
                handshakeFile.readText() to existing
            }
            val stoppedRevision = active.service.deleteHashcat(taskId)
            val restarted = HashcatTaskSnapshot(
                id = taskId,
                createdAt = before.createdAt,
                revision = maxOf(before.revision, stoppedRevision) + 1,
                dictionaryNames = before.dictionaryNames,
                networks = before.networks.ifEmpty { HashcatNetwork.fromHandshake(handshake) },
                mode = before.mode,
            )
            try {
                synchronized(storeLock) {
                    val dir = taskDirectory(taskId)
                    listOf("session.restore", "result.txt", "run.log").forEach { name ->
                        val file = File(dir, name)
                        check(!file.exists() || file.delete()) { "无法清理旧任务数据：$name" }
                    }
                    save(restarted)
                }
                upload(active, taskId, resume = false)
            } catch (error: Throwable) {
                synchronized(storeLock) {
                    save(restarted.copy(state = HashcatTaskState.FAILED, step = "重试失败",
                        error = error.message, revision = restarted.revision + 1))
                }
                throw error
            }
        } finally {
            synchronized(lock) { changingTasks.remove(taskId) }
        }
        fetch(active, taskId)
        taskId
    }

    override suspend fun rerun(taskId: String, dictionary: File, dictionaryNames: List<String>, mode: HashcatMode): String = withContext(Dispatchers.IO) {
        val active = requireBinding()
        require(dictionary.isFile && dictionary.length() > 0) { "字典为空" }
        synchronized(lock) {
            check(taskId in snapshots && taskId !in deletedTasks) { "任务不存在" }
            check(changingTasks.add(taskId)) { "任务正在修改" }
        }
        try {
            val handshake = synchronized(storeLock) {
                File(taskDirectory(taskId), "handshake.hc22000").also {
                    check(it.isFile) { "任务未保留握手文件，无法重新运行" }
                }.readText()
            }
            val stoppedRevision = active.service.deleteHashcat(taskId)
            val before = synchronized(lock) { snapshots[taskId] } ?: error("任务不存在")
            val restarted = HashcatTaskSnapshot(
                id = taskId, createdAt = before.createdAt, revision = maxOf(before.revision, stoppedRevision) + 1,
                dictionaryNames = dictionaryNames,
                networks = HashcatNetwork.fromHandshake(handshake),
                mode = mode,
            )
            try {
                synchronized(storeLock) {
                    val dir = taskDirectory(taskId)
                    listOf("session.restore", "result.txt", "run.log").forEach { name ->
                        val file = File(dir, name)
                        check(!file.exists() || file.delete()) { "无法清理旧任务数据：$name" }
                    }
                    atomicCopy(dictionary, File(dir, "dictionary.txt"))
                    save(restarted)
                }
                upload(active, taskId, resume = false)
            } catch (error: Throwable) {
                synchronized(storeLock) {
                    save(restarted.copy(state = HashcatTaskState.FAILED, step = "重新运行失败",
                        error = error.message, revision = restarted.revision + 1))
                }
                throw error
            }
        } finally {
            synchronized(lock) { changingTasks.remove(taskId) }
        }
        fetch(active, taskId)
        taskId
    }

    override suspend fun delete(taskId: String) = withContext(Dispatchers.IO) {
        require(UUID.fromString(taskId).toString() == taskId) { "任务ID无效" }
        val snapshot = synchronized(lock) {
            val existing = snapshots[taskId] ?: error("任务不存在")
            check(changingTasks.add(taskId)) { "任务正在修改" }
            existing
        }
        try {
            val active = synchronized(lock) { binding }
            if (active != null) {
                active.ready.get()
                check(isCurrent(active)) { "服务会话已改变" }
                active.service.deleteHashcat(taskId)
            } else check(!snapshot.active) { "请连接服务后停止并删除运行中的任务" }
            synchronized(storeLock) {
                val directory = File(root, taskId).canonicalFile
                check(directory.parentFile == root.canonicalFile) { "任务存储目录无效" }
                if (directory.exists()) directory.walkBottomUp().forEach { file ->
                    check(file.delete()) { "无法删除任务文件：$file" }
                }
                synchronized(lock) {
                    deletedTasks.add(taskId)
                    snapshots.remove(taskId)
                    dirtySnapshots.remove(taskId)
                    publish()
                }
            }
        } finally {
            synchronized(lock) { changingTasks.remove(taskId) }
        }
    }

    override suspend fun startSpeedTest(
        mode: HashcatMode,
        protocol: HashcatSpeedTestProtocol,
        credential: HashcatSpeedTestCredential,
    ): String = withContext(Dispatchers.IO) {
        val active = requireBinding()
        val id = ParcelFileDescriptor.open(program, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
            active.service.startHashcatSpeedTest(fd, mode.name, protocol.name, credential.name)
        }
        // 本地只落一条元数据占位；握手与字典由服务合成，完成后会经备份通道归档到 App。
        synchronized(storeLock) {
            save(HashcatTaskSnapshot(id, System.currentTimeMillis(), revision = 1,
                state = HashcatTaskState.RUNNING, step = "接收运行文件", dictionaryNames = listOf("SpeedTest"), mode = mode))
        }
        fetch(active, id)
        id
    }

    override suspend fun refreshKernels() = withContext(Dispatchers.IO) {
        fetchKernels(requireBinding())
    }
    override suspend fun compileKernels() = withContext(Dispatchers.IO) {
        val active = requireBinding()
        ParcelFileDescriptor.open(program, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
            active.service.compileHashcatKernels(programHash, fd)
        }
        fetchKernels(active)
    }
    override suspend fun clearKernels() = withContext(Dispatchers.IO) {
        val active = requireBinding()
        active.service.clearHashcatKernels()
        fetchKernels(active)
    }

    override suspend fun pause(taskId: String) = withContext(Dispatchers.IO) {
        val active = requireBinding()
        check(active.service.pauseHashcat(taskId)) { "暂停任务的备份尚未保存成功" }
        fetch(active, taskId)
    }
    override suspend fun resume(taskId: String) = withContext(Dispatchers.IO) {
        val active = requireBinding()
        val snapshot = synchronized(lock) { snapshots[taskId] } ?: error("任务不存在")
        check(snapshot.state == HashcatTaskState.PAUSED) { "任务未处于暂停状态" }
        upload(active, taskId, resume = true)
        fetch(active, taskId)
    }

    override suspend fun readHandshake(taskId: String): String = withContext(Dispatchers.IO) {
        require(UUID.fromString(taskId).toString() == taskId) { "任务ID无效" }
        synchronized(storeLock) {
            val file = File(taskDirectory(taskId), "handshake.hc22000")
            check(file.isFile) { "未找到任务握手文件，请等待任务备份完成" }
            file.readText(Charsets.UTF_8)
        }
    }

    override suspend fun exportDictionary(taskId: String, output: java.io.OutputStream) = withContext(Dispatchers.IO) {
        require(UUID.fromString(taskId).toString() == taskId) { "任务ID无效" }
        synchronized(storeLock) {
            val file = File(taskDirectory(taskId), "dictionary.txt")
            check(file.isFile) { "未找到任务字典文件，请等待任务备份完成" }
            file.inputStream().use { input -> input.copyTo(output, 64 * 1024) }
        }
        Unit
    }

    suspend fun prepareServiceShutdown(service: IMainService) = withContext(Dispatchers.IO) {
        val active = requireBinding()
        check(active.service.asBinder() == service.asBinder())
        check(service.prepareHashcatShutdown()) { "Hashcat 任务保存未完成，服务仍在运行" }
        var offset = 0
        while (true) {
            val ids = service.getHashcatTaskIds(offset)
            ids.forEach { fetch(active, it) }
            if (ids.size < 64) break
            offset += ids.size
        }
    }

    private fun upload(active: Binding, id: String, resume: Boolean) {
        val dir = taskDirectory(id)
        val files = listOf("handshake.hc22000", "dictionary.txt", "snapshot.json", "session.restore", "result.txt", "run.log")
            .associateWith { File(dir, it) } + ("libhashcat.so" to File(context.applicationInfo.nativeLibraryDir, "libhashcat.so"))
        HashcatFiles.pipe { out -> HashcatFiles.pack(out, files) }.use { fd ->
            val snapshot = synchronized(storeLock) { readSnapshot(File(dir, "snapshot.json")) }
            val request = HashcatLaunch(id, snapshot.createdAt, snapshot.revision, snapshot.mode)
            if (resume) active.service.resumeHashcat(request, fd) else active.service.startHashcat(request, fd)
        }
    }
    private fun fetch(active: Binding, id: String) {
        if (synchronized(lock) { id in changingTasks || id in deletedTasks || binding !== active }) return
        val snapshot = try {
            active.service.getHashcatTask(id).let { fd ->
                ParcelFileDescriptor.AutoCloseInputStream(fd).bufferedReader().use { HashcatTaskSnapshot.fromJson(JSONObject(it.readText())) }
            }
        } catch (error: Throwable) {
            if (synchronized(lock) { id in changingTasks || id in deletedTasks }) return
            throw error
        }
        synchronized(lock) {
            if (binding !== active || id in changingTasks || id in deletedTasks) return
            val old = snapshots[id]
            if (old != null && old.revision >= snapshot.revision) return
            snapshots[id] = if (snapshot.networks.isEmpty() && old != null) snapshot.copy(networks = old.networks) else snapshot
            publish()
            dirtySnapshots.add(id)
            scheduleSnapshotWrite()
        }
    }
    private fun fetchMemory(active: Binding) {
        val measured = active.service.getHashcatMemory().let { fd ->
            ParcelFileDescriptor.AutoCloseInputStream(fd).bufferedReader().use { HashcatMemorySnapshot.fromJson(JSONObject(it.readText())) }
        }
        synchronized(lock) { if (binding === active && measured.capturedAt >= (_memory.value?.capturedAt ?: 0)) _memory.value = measured }
    }
    private fun fetchKernels(active: Binding) {
        val snapshot = active.service.getHashcatKernelStatus(programHash).let { fd ->
            ParcelFileDescriptor.AutoCloseInputStream(fd).bufferedReader().use { HashcatKernelSnapshot.fromJson(JSONObject(it.readText())) }
        }
        synchronized(lock) {
            if (binding === active) _kernels.value = snapshot
        }
    }
    private fun save(snapshot: HashcatTaskSnapshot) {
        synchronized(lock) {
            if (snapshot.id in deletedTasks) return
            val old = snapshots[snapshot.id]
            if (old != null && old.revision > snapshot.revision) return
        }
        writeSnapshot(snapshot)
        synchronized(lock) {
            if ((snapshots[snapshot.id]?.revision ?: -1) <= snapshot.revision) {
                snapshots[snapshot.id] = snapshot
                publish()
            }
        }
    }
    // Live publication never waits for fsync. One writer coalesces snapshots; backups still save synchronously.
    private fun scheduleSnapshotWrite() {
        if (writeScheduled) return
        writeScheduled = true
        snapshotWriter.schedule({
            val ids = synchronized(lock) { dirtySnapshots.toList().also { dirtySnapshots.clear() } }
            ids.forEach { id ->
                runCatching {
                    synchronized(storeLock) {
                        synchronized(lock) { snapshots[id] }?.let(::writeSnapshot)
                    }
                }.onFailure { report("保存 Hashcat 进度", it) }
            }
            synchronized(lock) {
                writeScheduled = false
                if (dirtySnapshots.isNotEmpty()) scheduleSnapshotWrite()
            }
        }, 100, TimeUnit.MILLISECONDS)
    }
    private fun writeSnapshot(snapshot: HashcatTaskSnapshot) {
        val file = AtomicFile(File(taskDirectory(snapshot.id), "snapshot.json"))
        val out = file.startWrite()
        try { out.write(snapshot.toJson().toString().toByteArray()); file.finishWrite(out) }
        catch (error: Throwable) { file.failWrite(out); throw error }
    }
    private fun publish() = synchronized(lock) { _history.value = snapshots.values.sortedByDescending { it.createdAt } }
    private fun taskDirectory(id: String): File {
        require(UUID.fromString(id).toString() == id)
        return File(root, id).also { check(it.isDirectory || it.mkdirs()) }
    }
    private fun atomicCopy(source: File, target: File) {
        val atomic = AtomicFile(target)
        val out = atomic.startWrite()
        try { source.inputStream().use { it.copyTo(out, 64 * 1024) }; atomic.finishWrite(out) }
        catch (error: Throwable) { atomic.failWrite(out); throw error }
    }
    private fun readSnapshot(file: File): HashcatTaskSnapshot {
        val snapshot = HashcatTaskSnapshot.fromJson(JSONObject(AtomicFile(file).openRead().bufferedReader().use { it.readText() }))
        if (snapshot.networks.isNotEmpty()) return snapshot
        val handshake = File(file.parentFile, "handshake.hc22000")
        return if (handshake.isFile) snapshot.copy(networks = HashcatNetwork.fromHandshake(handshake.readText())) else snapshot
    }
    private fun requireBinding(): Binding {
        val active = synchronized(lock) { binding } ?: error("服务未连接")
        active.ready.get()
        check(isCurrent(active)) { "服务会话已改变" }
        return active
    }
    private fun isCurrent(active: Binding) = synchronized(lock) { binding === active }
    private fun report(operation: String, error: Throwable) = reportError("App.Hashcat", operation, error, null)
}
