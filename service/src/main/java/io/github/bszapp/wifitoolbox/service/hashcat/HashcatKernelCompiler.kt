package io.github.bszapp.wifitoolbox.service.hashcat

import android.os.ParcelFileDescriptor
import io.github.bszapp.wifitoolbox.contract.hashcat.*
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors

/** GPU OpenCL 内核的独立准备过程，不创建字典评估任务；编译状态直接向原生库查询。 */
internal class HashcatKernelCompiler(
    private val onChanged: () -> Unit,
    private val onError: (String, Throwable) -> Unit,
) {
    private val lock = Any()
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "hashcat-kernel-compiler").apply { isDaemon = true } }
    private var current = HashcatKernelSnapshot()
    private var programHash = ""
    private var completion = CompletableFuture.completedFuture(Unit)
    private var activeController: HashcatController? = null
    private var cancelRequested = false
    private val cache get() = File(HashcatController.kernelCacheDirectory(), "gpu")
    private val program get() = File(cache, "libhashcat.so")

    fun snapshot(hash: String): HashcatKernelSnapshot {
        val (active, wasCompiling, seenRevision) = synchronized(lock) {
            if (hash == programHash && current.state in listOf(HashcatKernelState.COMPILING, HashcatKernelState.FAILED)) {
                return current
            }
            Triple(
                current.takeIf { hash == programHash && it.state == HashcatKernelState.READY },
                !completion.isDone,
                current.revision,
            )
        }
        val ready = nativeCheck(hash)
        return synchronized(lock) {
            if (!completion.isDone || current.revision != seenRevision || wasCompiling) {
                if (hash == programHash) current else HashcatKernelSnapshot(revision = current.revision)
            } else if (ready) {
                active ?: HashcatKernelSnapshot(HashcatKernelState.READY, "内核编译完成", revision = current.revision + 1).also {
                    programHash = hash
                    current = it
                }
            } else {
                if (current.state == HashcatKernelState.READY) {
                    programHash = ""
                    current = HashcatKernelSnapshot(revision = current.revision + 1)
                }
                HashcatKernelSnapshot(revision = current.revision)
            }
        }
    }

    fun start(hash: String, input: ParcelFileDescriptor) {
        require(hash.matches(Regex("[0-9a-f]{64}"))) { "Hashcat 程序摘要无效" }
        synchronized(lock) {
            if (!completion.isDone) {
                require(programHash == hash) { "另一版本的内核正在编译" }
                return
            }
        }
        if (nativeCheck(hash)) {
            synchronized(lock) {
                if (completion.isDone) {
                    programHash = hash
                    current = HashcatKernelSnapshot(HashcatKernelState.READY, "内核编译完成", revision = current.revision + 1)
                }
            }
            onChanged()
            return
        }
        synchronized(lock) {
            if (!completion.isDone) {
                require(programHash == hash) { "另一版本的内核正在编译" }
                return
            }
            val owned = ParcelFileDescriptor.dup(input.fileDescriptor)
            cancelRequested = false
            programHash = hash
            current = HashcatKernelSnapshot(HashcatKernelState.COMPILING, "接收 Hashcat 程序", revision = current.revision + 1)
            completion = CompletableFuture()
            worker.execute { compile(hash, owned) }
        }
        onChanged()
    }

    /** 若正在编译则立即强杀进程并在线程退出后清除半成品；否则直接清除缓存目录，不检查运行中的 GPU 任务。 */
    fun clear() {
        val (pending, controller) = synchronized(lock) {
            if (!completion.isDone) {
                cancelRequested = true
                completion to activeController
            } else {
                null to null
            }
        }
        if (pending != null) {
            controller?.stopForcibly()
            pending.get()
            return
        }
        deleteCacheDirectory()
        synchronized(lock) {
            if (completion.isDone) {
                cancelRequested = false
                programHash = ""
                current = HashcatKernelSnapshot(revision = current.revision + 1)
            }
        }
        onChanged()
    }

    /** 原生库报告内核缺失时调用，重置内存镜像态。 */
    fun invalidate() {
        val changed = synchronized(lock) {
            if (!completion.isDone) return@synchronized false
            if (current.state == HashcatKernelState.NOT_COMPILED && programHash.isEmpty()) return@synchronized false
            programHash = ""
            current = HashcatKernelSnapshot(revision = current.revision + 1)
            true
        }
        if (changed) onChanged()
    }

    fun awaitCompletion() { synchronized(lock) { completion }.get() }

    private fun nativeCheck(hash: String): Boolean = runCatching {
        if (!program.isFile || digest(program) != hash) return false
        HashcatController().use { it.checkGpuKernels(program, cache) }
    }.getOrDefault(false)

    private fun compile(hash: String, input: ParcelFileDescriptor) {
        val runtime = File(HashcatController.runtimeBaseDirectory(), "hashcat-compile-${UUID.randomUUID()}")
        val caches = linkedSetOf<File>()
        var ready = false
        try {
            check(runtime.mkdirs()) {
                "无法创建内核编译目录：$runtime，uid=${android.os.Process.myUid()}，" +
                    "父目录存在=${runtime.parentFile?.isDirectory}，可写=${runtime.parentFile?.canWrite()}"
            }
            val executable = File(runtime, "libhashcat.so")
            ParcelFileDescriptor.AutoCloseInputStream(input).use { source ->
                executable.outputStream().use { source.copyTo(it, 64 * 1024) }
            }
            check(digest(executable) == hash) { "Hashcat 程序传输校验失败" }
            val handshake = File(runtime, "handshake.hc22000").apply { writeText(SELF_TEST_HASH + "\n") }
            val dictionary = File(runtime, "dictionary.txt").apply { writeText("hashcat!\n") }
            val log = File(runtime, "run.log")
            val controller = HashcatController()
            val cancelledBeforeRun = synchronized(lock) {
                if (cancelRequested) true else { activeController = controller; false }
            }
            if (cancelledBeforeRun) return
            val result = controller.use { active ->
                active.run(HashcatRequest(executable, handshake, dictionary,
                    deviceMemoryLimitMiB = 1024, runtimeDirectory = runtime, precompile = true)) { event ->
                    when (event) {
                        is HashcatEvent.Output -> log.appendText(event.text)
                        is HashcatEvent.KernelPlan -> {
                            val id = stepId(event.device, event.kind, event.name)
                            val label = stepLabel(event.device, event.kind, event.name)
                            change {
                                if (steps.any { it.id == id }) this
                                else copy(steps = steps + HashcatKernelStep(id, label))
                            }
                        }
                        is HashcatEvent.KernelDetail -> {
                            val id = stepId(event.device, event.kind, event.name)
                            val label = stepLabel(event.device, event.kind, event.name)
                            change {
                                val updated = steps.toMutableList()
                                val index = updated.indexOfFirst { it.id == id }
                                val next = if (index >= 0) updated[index].copy(detail = event.detail)
                                    else HashcatKernelStep(id, label, detail = event.detail)
                                if (index >= 0) updated[index] = next else updated.add(next)
                                copy(stage = "${next.label}：${event.detail}", steps = updated)
                            }
                        }
                        is HashcatEvent.KernelStep -> {
                            val now = System.currentTimeMillis()
                            val id = stepId(event.device, event.kind, event.name)
                            val label = stepLabel(event.device, event.kind, event.name)
                            change {
                                val updated = steps.toMutableList()
                                val index = updated.indexOfFirst { it.id == id }
                                val previous = updated.getOrNull(index) ?: HashcatKernelStep(id, label)
                                val next = previous.copy(
                                    startedAt = previous.startedAt ?: now,
                                    finishedAt = if (event.finished) now else previous.finishedAt,
                                )
                                if (index >= 0) updated[index] = next else updated.add(next)
                                val stageText = next.detail?.let { "${next.label}：$it" } ?: next.label
                                copy(stage = stageText, steps = updated)
                            }
                            if (event.kind == "CACHE" && event.finished) {
                                val cachePath = event.path ?: error("内核缓存路径缺失：${event.name}")
                                val file = File(cachePath).canonicalFile
                                require(file.parentFile == File(cache, "kernels").canonicalFile) { "内核缓存路径无效" }
                                caches.add(file)
                            }
                        }
                        HashcatEvent.KernelReady -> ready = true
                        is HashcatEvent.Phase -> {
                            val phaseLabel = when (event.phase) {
                                HashcatPhase.LOADING_BACKEND -> "加载计算后端"
                                HashcatPhase.LOADING_DEVICES -> "识别计算设备"
                                HashcatPhase.LOADING_BRIDGES -> "加载计算桥接"
                                HashcatPhase.READING_HANDSHAKES -> "准备自检输入"
                                HashcatPhase.BUILDING_KERNELS -> "初始化设备内核"
                                HashcatPhase.SELF_TEST -> "计算设备自检"
                                else -> null
                            }
                            if (phaseLabel != null) change {
                                if (steps.any { it.isRunning }) this else copy(stage = phaseLabel)
                            }
                        }
                        is HashcatEvent.ParseError -> error("内核进度解析失败：${event.message}")
                        else -> Unit
                    }
                }
            }
            check(!synchronized(lock) { cancelRequested }) { "内核编译已停止" }
            check(ready && result.exitCode in 0..1 && caches.size >= 3) {
                "内核编译未完成（退出码 ${result.exitCode}）\n${log.takeIf { it.isFile }?.readText()?.takeLast(8192).orEmpty()}"
            }
            check(synchronized(lock) { current.steps.all { it.isFinished } }) { "存在未完成的内核编译步骤" }
            caches.forEach { file -> check(file.isFile && file.length() > 0) { "编译缓存未保存" } }
            val staged = File(cache, ".libhashcat.so.tmp")
            try {
                executable.inputStream().use { input -> staged.outputStream().use { input.copyTo(it, 64 * 1024) } }
                check(staged.setExecutable(true, false)) { "无法设置 Hashcat 执行权限：$staged" }
                check(staged.renameTo(program)) { "无法保存 Hashcat 程序" }
            } finally {
                runCatching { staged.delete() }
            }
            check(nativeCheck(hash)) { "原生库未确认内核编译完成" }
        } catch (error: Throwable) {
            if (!synchronized(lock) { cancelRequested }) {
                change { copy(state = HashcatKernelState.FAILED, stage = "内核编译失败", error = error.message) }
                onError("编译 Hashcat 内核", error)
            }
        } finally {
            val wasCancelled = synchronized(lock) {
                activeController = null
                cancelRequested
            }
            runCatching { input.close() }
            val cleanup = runCatching {
                if (runtime.exists()) runtime.walkBottomUp().forEach { check(it.delete()) { "无法清理编译临时文件：$it" } }
            }
            if (wasCancelled) {
                runCatching { deleteCacheDirectory() }.onFailure { onError("清理 Hashcat 内核缓存", it) }
                synchronized(lock) {
                    cancelRequested = false
                    programHash = ""
                    current = HashcatKernelSnapshot(revision = current.revision + 1)
                }
                onChanged()
            } else {
                cleanup.onFailure { error ->
                    onError("清理 Hashcat 编译文件", error)
                }
                val becameReady = synchronized(lock) {
                    if (current.state == HashcatKernelState.COMPILING) {
                        current = current.copy(state = HashcatKernelState.READY, stage = "内核编译完成", revision = current.revision + 1)
                        true
                    } else false
                }
                if (becameReady) onChanged()
            }
            synchronized(lock) { completion }.complete(Unit)
        }
    }

    private fun deleteCacheDirectory() {
        val dir = cache
        if (!dir.exists()) return
        dir.walkBottomUp().forEach { file ->
            check(file.delete()) { "无法删除 Hashcat 内核缓存：$file" }
        }
    }

    private fun stepId(device: Int, kind: String, name: String): String = "$device:$kind:$name"

    private fun stepLabel(device: Int, kind: String, name: String): String {
        val prefix = when (kind) {
            "PROGRAM" -> "编译程序"
            "KERNEL" -> "创建内核"
            "CACHE" -> "保存编译缓存"
            else -> "计算设备自检"
        }
        val target = File(name).name
        return if (device > 0) "设备${device}$prefix（$target）" else "$prefix（$target）"
    }

    private fun change(update: HashcatKernelSnapshot.() -> HashcatKernelSnapshot) {
        synchronized(lock) { current = current.update().copy(revision = current.revision + 1) }
        onChanged()
    }

    private fun digest(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) { val count = input.read(buffer); if (count < 0) break; digest.update(buffer, 0, count) }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        // The pinned upstream module's public self-test fixture, independent of user captures.
        private const val SELF_TEST_HASH = "WPA*01*4d4fe7aac3a2cecab195321ceb99a7d0*fc690c158264*f4747f87f9f4*686173686361742d6573736964***"
    }
}
