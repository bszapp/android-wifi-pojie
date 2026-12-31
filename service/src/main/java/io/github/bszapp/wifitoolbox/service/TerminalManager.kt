package io.github.bszapp.wifitoolbox.service

import android.os.Build
import android.os.SystemClock
import android.util.Log
import io.github.bszapp.wifitoolbox.contract.container.isContainerSystemInstalled
import io.github.bszapp.wifitoolbox.service.container.ContainerMountManager
import io.github.bszapp.wifitoolbox.contract.terminal.TerminalLogBatch
import io.github.bszapp.wifitoolbox.contract.terminal.TerminalLogEntry
import io.github.bszapp.wifitoolbox.contract.terminal.TerminalOutputAccumulator
import io.github.bszapp.wifitoolbox.contract.terminal.TerminalOutputUpdate
import java.io.BufferedWriter
import java.io.File
import java.io.IOException
import io.github.bszapp.wifitoolbox.contract.log.sliceLogRange
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit

internal class TerminalManager(
    private val containerMounts: ContainerMountManager,
    private val terminalBinaryOverride: (() -> File)? = null,
    private val trustedUidProvider: () -> Int = { android.os.Process.myUid() },
    private val androidApiProvider: () -> AndroidApi? = { null },
    private val onAliveTerminalsChanged: (AliveTerminalSnapshot) -> Unit,
    private val onTerminalLogRangeChanged: (TerminalLogRangeSnapshot) -> Unit,
) {
    private val lock = Any()
    private val creationLock = Any()
    private val terminals = linkedMapOf<Long, ManagedTerminal>()
    private var nextTerminalId = 1L
    private var aliveGeneration = 0L
    private var closed = false
    @Volatile private var rootfsPath: String? = null
    @Volatile private var runtimePath: String? = null

    /** 在服务容器环境就绪后初始化一次；调用方只提供数据目录，由本类确定容器路径。 */
    fun initialize(appDataPath: String) {
        val dataDirectory = File(appDataPath)
        require(dataDirectory.isAbsolute) { "容器数据目录必须是绝对路径" }
        initializePaths(
            File(dataDirectory, "rootfs").absolutePath,
            File(dataDirectory, "no_backup/rftool-runtime").absolutePath,
        )
    }

    internal fun initializeForTest(rootfsPath: String, runtimePath: String) {
        initializePaths(rootfsPath, runtimePath)
    }

    private fun initializePaths(rootfs: String, runtime: String) {
        synchronized(lock) {
            check(!closed) { "终端管理器已关闭" }
            val currentRootfs = rootfsPath
            val currentRuntime = runtimePath
            if (currentRootfs != null || currentRuntime != null) {
                check(currentRootfs == rootfs && currentRuntime == runtime) {
                    "终端管理器容器环境不能重复更改"
                }
                return
            }
            rootfsPath = rootfs
            runtimePath = runtime
        }
    }

    /** FIFO 和 rootfs 文件校验通过本类取得当前 rootfs。 */
    fun rootfsPathForFifo(): String = requireRootfsPath()

    fun isContainerSystemInstalled(): Boolean =
        isContainerSystemInstalled(File(requireRootfsPath()))

    fun hasRootfsFile(relativePath: String): Boolean = resolveRootfsFile(relativePath).isFile

    /** 容器内文件是否包含某段源码；用于开跑前识别尚未更新的容器系统。 */
    fun rootfsFileContains(relativePath: String, needle: String): Boolean =
        resolveRootfsFile(relativePath).let { file ->
            file.isFile && runCatching { file.readText().contains(needle) }.getOrDefault(false)
        }

    private fun resolveRootfsFile(relativePath: String): File {
        require(relativePath.isNotBlank() && !File(relativePath).isAbsolute) {
            "rootfs 相对路径无效"
        }
        val rootfs = File(requireRootfsPath()).canonicalFile
        val target = File(rootfs, relativePath).canonicalFile
        require(target.path == rootfs.path || target.path.startsWith(rootfs.path + File.separator)) {
            "rootfs 文件路径越界"
        }
        return target
    }

    /** 容器挂载器通过该入口启动挂载进程，不接触库路径或 rootfs 路径。 */
    fun startContainerMountProcess(): Process {
        val terminal = resolveTerminalBinary()
        require(terminal.isFile && terminal.canExecute()) {
            "libterminal.so 不可执行: ${terminal.absolutePath}"
        }
        return ProcessBuilder(
            terminal.absolutePath,
            "container",
            "mount",
            "--rootfs",
            requireRootfsPath(),
            "--host-path",
            HOST_TOOL_PATH,
        ).redirectErrorStream(true).start()
    }

    /** 容器安装管理器在执行目录删除时使用；库路径解析仍由本类执行。 */
    internal fun resolveTerminalBinaryForContainerManager(): File = resolveTerminalBinary()

    internal fun trustedApplication(): android.content.pm.ApplicationInfo {
        val trustedUid = trustedUidProvider()
        val api = requireNotNull(androidApiProvider()) { "AndroidApi 尚未初始化" }
        val application = api.getApplicationInfo(APP_PACKAGE, trustedUid / 100_000)
        require(application.uid == trustedUid) { "系统安装记录的应用 UID 与可信 UID 不一致" }
        return application
    }

    private fun resolveTerminalBinary(): File {
        terminalBinaryOverride?.let { return it() }
        val application = trustedApplication()
        val nativeDirectory = requireNotNull(application.nativeLibraryDir) {
            "系统安装记录缺少原生库目录"
        }
        return File(nativeDirectory, "libterminal.so").absoluteFile.also { terminal ->
            require(terminal.isFile && terminal.canExecute()) {
                "libterminal.so 不可执行: ${terminal.absolutePath}"
            }
        }
    }

    fun createTerminal(
        command: List<String>,
        onOutputLines: (terminalId: Long, lines: List<String>) -> Unit = { _, _ -> },
        onExit: (terminalId: Long, exitCode: Int) -> Unit = { _, _ -> },
        containerMountPid: Int? = null,
    ): Long = synchronized(creationLock) {
        require(command.isNotEmpty()) { "终端启动命令不能为空" }
        synchronized(lock) { check(!closed) { "终端管理器已关闭" } }

        val displayCommand = formatCommand(command)
        val terminalId = synchronized(lock) { nextTerminalId }
        val startup = CompletableFuture<ManagedTerminal>()
        val ownerThread = Thread(
            {
                try {
                    Log.i(
                        TAG,
                        "准备启动终端: id=$terminalId " +
                            "ownerThread=${Thread.currentThread().name} command=$displayCommand",
                    )
                    val process = ProcessBuilder(command)
                        .redirectErrorStream(true)
                        .start()
                    val terminal = ManagedTerminal(
                        id = terminalId,
                        process = process,
                        input = process.outputStream.bufferedWriter(Charsets.UTF_8),
                        displayCommand = displayCommand,
                        ownerThread = Thread.currentThread(),
                        onOutputLines = onOutputLines,
                        onExit = onExit,
                        containerMountPid = containerMountPid,
                    )
                    val aliveSnapshot = synchronized(lock) {
                        if (closed) {
                            null
                        } else {
                            check(nextTerminalId == terminalId) {
                                "终端 ID 分配异常: expected=$terminalId actual=$nextTerminalId"
                            }
                            nextTerminalId++
                            terminals[terminalId] = terminal
                            aliveGeneration++
                            aliveSnapshotLocked()
                        }
                    }
                    if (aliveSnapshot == null) {
                        Log.w(
                            TAG,
                            "终端进程创建后管理器已关闭，立即强制结束: " +
                                "id=$terminalId command=$displayCommand",
                        )
                        process.destroyForciblyCompat()//TODO:Call requires API level 26 (current min is 24): java.lang.Process#destroyForcibly，下一行也是
                        process.waitForCompat(STOP_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
                        throw IllegalStateException("终端管理器已关闭")
                    }

                    Log.i(
                        TAG,
                        "终端启动成功: id=$terminalId " +
                            "ownerThread=${Thread.currentThread().name} command=$displayCommand",
                    )
                    runCatching { onAliveTerminalsChanged(aliveSnapshot) }
                        .onFailure { error ->
                            Log.w(TAG, "发布终端 $terminalId 存活状态失败：${error.message}", error)
                        }
                    startup.complete(terminal)
                    collectOutput(terminal)
                } catch (error: Throwable) {
                    if (!startup.completeExceptionally(error)) {
                        Log.e(TAG, "终端 $terminalId owner thread 异常：${error.message}", error)
                    } else {
                        Log.e(TAG, "终端进程创建失败: id=$terminalId command=$displayCommand", error)
                    }
                }
            },
            "terminal-owner-$terminalId",
        ).apply {
            isDaemon = true
            start()
        }

        val terminal = awaitTerminalStart(startup)
        check(terminal.ownerThread === ownerThread) {
            "终端 $terminalId owner thread 不一致"
        }
        terminal.id
    }

    /** 无线网卡会话复用容器的挂载和退出管理，程序本身来自已安装的服务资源。 */
    internal fun createNetworkEdge(mode: String, id: String, onExit: (Long, Int) -> Unit): Long {
        require(mode == "hotspot" || mode == "station")
        check(isContainerSystemInstalled()) { "容器系统尚未安装" }
        val apk = File(requireNotNull(trustedApplication().sourceDir))
        return withNetworkEdgeBinary(apk) { executable ->
            containerMounts.withMounted { pid ->
                createTerminal(
                    command = listOf(executable, mode, pid.toString(), requireRootfsPath(),
                        "/tmp/wlantool-ipc/$id", HOST_TOOL_PATH),
                    onExit = onExit, containerMountPid = pid,
                )
            }
        }
    }

    fun createChrootTerminal(
        onOutputLines: (terminalId: Long, lines: List<String>) -> Unit = { _, _ -> },
        onExit: (terminalId: Long, exitCode: Int) -> Unit = { _, _ -> },
    ): Long {
        require(android.os.Process.myUid() == 0) { "Chroot 终端要求 Root 工作模式" }
        val rootfs = File(requireRootfsPath())
        val runtime = File(requireRuntimePath())
        val terminal = resolveTerminalBinary()
        require(isContainerSystemInstalled(rootfs)) { "容器系统尚未安装" }
        require(terminal.isFile && terminal.canExecute()) {
            "libterminal.so 不可执行: ${terminal.absolutePath}"
        }
        require(runtime.isDirectory || runtime.mkdirs()) {
            "无法创建终端运行目录: ${runtime.absolutePath}"
        }
        return containerMounts.withMounted { mountPid -> createTerminal(
            command = listOf(
                terminal.absolutePath,
                "session",
                "chroot",
                "--mount-pid",
                mountPid.toString(),
                "--rootfs",
                rootfs.absolutePath,
                "--runtime",
                runtime.absolutePath,
                "--host-path",
                HOST_TOOL_PATH,
            ),
            onOutputLines = onOutputLines,
            onExit = onExit,
            containerMountPid = mountPid,
        ) }
    }

    fun stopChrootTerminals(mountPid: Int) {
        val users = synchronized(lock) { terminals.values.filter { it.containerMountPid == mountPid } }
        users.forEach { terminal ->
            stopTerminal(terminal.id, "容器解除挂载")
            check(runCatching { terminal.process.exitValue() }.isSuccess) {
                "容器终端 ${terminal.id} 尚未退出，不能解除挂载"
            }
        }
    }

    private fun requireRootfsPath(): String =
        checkNotNull(rootfsPath) { "终端管理器尚未初始化容器环境" }

    private fun requireRuntimePath(): String =
        checkNotNull(runtimePath) { "终端管理器尚未初始化容器环境" }

    private fun awaitTerminalStart(startup: CompletableFuture<ManagedTerminal>): ManagedTerminal {
        var interrupted = false
        try {
            while (true) {
                try {
                    return startup.get()
                } catch (_: InterruptedException) {
                    interrupted = true
                } catch (error: ExecutionException) {
                    val cause = error.cause ?: error
                    throw when (cause) {
                        is RuntimeException -> cause
                        is Error -> cause
                        else -> IOException("终端进程创建失败", cause)
                    }
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    fun writeInput(terminalId: Long, text: String) {
        writeInput(terminalId, text, appendNewLine = true)
    }

    fun writeRawInput(terminalId: Long, text: String) {
        writeInput(terminalId, text, appendNewLine = false)
    }

    private fun writeInput(terminalId: Long, text: String, appendNewLine: Boolean) {
        val terminal = requireTerminal(terminalId)
        synchronized(terminal.inputLock) {
            synchronized(terminal.lock) { check(!terminal.stopping) { "终端 $terminalId 正在停止" } }
            terminal.input.write(text)
            if (appendNewLine) terminal.input.newLine()
            terminal.input.flush()
        }
    }

    fun stopTerminal(terminalId: Long, reason: String = "调用方请求停止") {
        val terminal = synchronized(lock) { terminals[terminalId] }
        if (terminal == null) {
            Log.d(TAG, "忽略停止请求，终端已经退出: id=$terminalId reason=$reason")
            return
        }
        synchronized(terminal.lock) {
            if (terminal.stopping) {
                Log.d(
                    TAG,
                    "忽略重复停止请求: id=$terminalId reason=$reason " +
                        "existingReason=${terminal.stopReason}",
                )
                return
            }
            terminal.stopping = true
            terminal.stopReason = reason
        }
        Log.i(
            TAG,
            "请求停止终端: id=$terminalId reason=$reason " +
                "thread=${Thread.currentThread().name}",
        )
        terminal.process.destroy()
        if (!terminal.process.waitForCompat(STOP_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)) {//TODO:Call requires API level 26 (current min is 24): java.lang.Process#destroyForcibly，下面几行也有问题
            synchronized(terminal.lock) { terminal.forcedStop = true }
            Log.w(
                TAG,
                "终端在 ${STOP_TIMEOUT_MILLIS}ms 内未退出，执行强制结束: " +
                    "id=$terminalId reason=$reason",
            )
            terminal.process.destroyForciblyCompat()
            if (!terminal.process.waitForCompat(STOP_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)) {
                Log.e(TAG, "强制结束后终端仍未确认退出: id=$terminalId reason=$reason")
            }
        }
        // 先终止进程解除管道写入，再关闭带缓冲的输入，避免 close 的 flush 卡住停止线程。
        runCatching { terminal.input.close() }
    }

    /** 生命周期拥有者使用的退出屏障；重复停止也必须等待真实退出及输出线程结束。 */
    fun stopTerminalAndAwait(terminalId: Long, reason: String) {
        val terminal = synchronized(lock) { terminals[terminalId] } ?: return
        stopTerminal(terminalId, reason)
        check(terminal.process.waitForCompat(STOP_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)) {
            "终端 $terminalId 尚未退出，不能释放所属扫描作用域"
        }
        if (terminal.ownerThread !== Thread.currentThread()) {
            terminal.ownerThread.join(OWNER_THREAD_JOIN_MILLIS)
            check(!terminal.ownerThread.isAlive) { "终端 $terminalId 输出线程尚未结束" }
        }
    }

    fun aliveSnapshot(): AliveTerminalSnapshot = synchronized(lock) {
        aliveSnapshotLocked()
    }

    fun terminalSnapshots(): List<TerminalLogRangeSnapshot> =
        synchronized(lock) { terminals.values.toList() }
            .map(ManagedTerminal::rangeSnapshot)

    fun getLogCount(terminalId: Long): Int = requireTerminal(terminalId).rangeSnapshot().lineCount

    fun getInputPrompt(terminalId: Long): String? = requireTerminal(terminalId).inputPrompt()

    fun getLogRange(terminalId: Long): TerminalLogRangeSnapshot =
        requireTerminal(terminalId).rangeSnapshot()

    fun getLogs(
        terminalId: Long,
        fromIdInclusive: Long,
        toIdInclusive: Long,
    ): TerminalLogBatch = requireTerminal(terminalId).getLogs(fromIdInclusive, toIdInclusive)

    fun clearLogs(terminalId: Long) {
        val range = requireTerminal(terminalId).clearLogs()
        onTerminalLogRangeChanged(range)
    }

    fun close() {
        val openTerminals = synchronized(lock) {
            if (closed) return
            closed = true
            terminals.values.toList()
        }
        openTerminals.forEach { terminal ->
            stopTerminal(terminal.id, reason = "终端管理器关闭")
        }
        openTerminals.forEach { terminal ->
            if (terminal.ownerThread !== Thread.currentThread()) {
                terminal.ownerThread.join(OWNER_THREAD_JOIN_MILLIS)
                if (terminal.ownerThread.isAlive) {
                    Log.w(TAG, "终端 owner thread 未按时退出: id=${terminal.id}")
                }
            }
        }
    }

    private fun collectOutput(terminal: ManagedTerminal) {
        var exitCode = -1
        try {
            terminal.process.inputStream.reader(Charsets.UTF_8).use { reader ->
                val buffer = CharArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    val count = reader.read(buffer)
                    if (count <= 0) break
                    val update = terminal.outputAccumulator.consume(
                        String(buffer, 0, count),
                    )
                    if (update.completedLines.isNotEmpty()) {
                        runCatching { terminal.onOutputLines(terminal.id, update.completedLines) }
                            .onFailure { error ->
                                Log.w(TAG, "终端 ${terminal.id} 输出回调失败：${error.message}", error)
                            }
                    }
                    terminal.applyOutput(update)?.let { range ->
                        update.completedLines
                            .filter(String::isNotEmpty)
                            .forEach { line -> Log.d(TAG, "终端 ${terminal.id}: $line") }
                        onTerminalLogRangeChanged(range)
                    }
                }
            }
            exitCode = terminal.process.waitFor()
        } catch (error: Throwable) {
            if (error is IOException && terminal.exitState().stopRequested) {
                Log.i(TAG, "终端 ${terminal.id} 主动停止，输出读取已结束：${error.message}")
            } else {
                Log.w(TAG, "读取终端 ${terminal.id} 输出失败：${error.message}", error)
            }
            exitCode = runCatching { terminal.process.waitFor() }.getOrDefault(-1)
        } finally {
            val exitState = terminal.exitState()
            val exitMessage = buildString {
                append("终端退出: id=${terminal.id} exitCode=$exitCode")
                append(" result=${describeExitCode(exitCode)}")
                append(" stopRequested=${exitState.stopRequested}")
                append(" forcedStop=${exitState.forcedStop}")
                append(" stopReason=${exitState.stopReason ?: "<无>"}")
                append(" command=${terminal.displayCommand}")
            }
            when {
                exitState.forcedStop -> Log.w(TAG, exitMessage)
                !exitState.stopRequested && exitCode != 0 -> Log.e(TAG, exitMessage)
                else -> Log.i(TAG, exitMessage)
            }
            val aliveSnapshot = synchronized(lock) {
                if (terminals[terminal.id] !== terminal) return@synchronized null
                terminals.remove(terminal.id)
                aliveGeneration++
                aliveSnapshotLocked()
            }
            runCatching { terminal.input.close() }
            aliveSnapshot?.let(onAliveTerminalsChanged)
            runCatching { terminal.onExit(terminal.id, exitCode) }
                .onFailure { error ->
                    Log.w(TAG, "终端 ${terminal.id} 退出回调失败：${error.message}", error)
                }
        }
    }

    private fun requireTerminal(terminalId: Long): ManagedTerminal =
        synchronized(lock) { terminals[terminalId] }
            ?: throw IOException("终端 $terminalId 不存在或已经退出")

    private fun aliveSnapshotLocked(): AliveTerminalSnapshot = AliveTerminalSnapshot(
        generation = aliveGeneration,
        terminalIds = terminals.keys.sorted().toLongArray(),
    )

    private class ManagedTerminal(
        val id: Long,
        val process: Process,
        val input: BufferedWriter,
        val displayCommand: String,
        val ownerThread: Thread,
        val onOutputLines: (terminalId: Long, lines: List<String>) -> Unit,
        val onExit: (terminalId: Long, exitCode: Int) -> Unit,
        val containerMountPid: Int?,
    ) {
        val lock = Any()
        val inputLock = Any()
        val logs = ArrayList<TerminalLogEntry>()
        val outputAccumulator = TerminalOutputAccumulator()
        var nextLogId = 0L
        var logGeneration = 0L
        var stopping = false
        var forcedStop = false
        var stopReason: String? = null
        var currentInputPrompt: String? = null

        fun exitState(): TerminalExitState = synchronized(lock) {
            TerminalExitState(
                stopRequested = stopping,
                forcedStop = forcedStop,
                stopReason = stopReason,
            )
        }

        fun applyOutput(update: TerminalOutputUpdate): TerminalLogRangeSnapshot? = synchronized(lock) {
            var changed = update.inputPromptChanged
            update.completedLines.forEach { line ->
                if (line.isNotEmpty()) {
                    logs.add(TerminalLogEntry(nextLogId++, line))
                    changed = true
                }
            }
            currentInputPrompt = update.inputPrompt
            if (!changed) return@synchronized null
            logGeneration++
            rangeSnapshotLocked()
        }

        fun inputPrompt(): String? = synchronized(lock) { currentInputPrompt }

        fun clearLogs(): TerminalLogRangeSnapshot = synchronized(lock) {
            logs.clear()
            logGeneration++
            rangeSnapshotLocked()
        }

        fun rangeSnapshot(): TerminalLogRangeSnapshot = synchronized(lock) {
            rangeSnapshotLocked()
        }

        fun getLogs(fromIdInclusive: Long, toIdInclusive: Long): TerminalLogBatch =
            synchronized(lock) {
                val range = rangeSnapshotLocked()
                TerminalLogBatch(
                    terminalId = id,
                    generation = range.generation,
                    oldestAvailableId = range.oldestAvailableId,
                    latestId = range.latestId,
                    lineCount = range.lineCount,
                    entries = logs.sliceLogRange(range.oldestAvailableId, fromIdInclusive, toIdInclusive, 500),
                )
            }

        private fun rangeSnapshotLocked(): TerminalLogRangeSnapshot = TerminalLogRangeSnapshot(
            terminalId = id,
            generation = logGeneration,
            oldestAvailableId = logs.firstOrNull()?.id ?: nextLogId,
            latestId = logs.lastOrNull()?.id ?: nextLogId - 1L,
            lineCount = logs.size,
        )
    }

    companion object {
        private const val APP_PACKAGE = "io.github.bszapp.wifitoolbox"
        private const val TAG = "TerminalManager"
        private const val STOP_TIMEOUT_MILLIS = 1_500L
        private const val OWNER_THREAD_JOIN_MILLIS = 1_500L
        private const val HOST_TOOL_PATH =
            "/system/bin:/system/xbin:/system_ext/bin:/product/bin:/vendor/bin:/odm/bin:/apex/com.android.runtime/bin"

        private fun formatCommand(command: List<String>): String = command.joinToString(" ") { value ->
            if (value.all { it.isLetterOrDigit() || it in "/._:-" }) {
                value
            } else {
                "'${value.replace("'", "'\\''")}'"
            }
        }

        private fun describeExitCode(exitCode: Int): String = when {
            exitCode == 0 -> "正常退出"
            exitCode == 137 -> "SIGKILL(9)"
            exitCode == 143 -> "SIGTERM(15)"
            exitCode == 130 -> "SIGINT(2)"
            exitCode in 129..255 -> "signal=${exitCode - 128}"
            exitCode < 0 -> "未取得有效退出码"
            else -> "进程返回非零状态"
        }
    }
}

internal fun Process.waitForCompat(timeout: Long, unit: TimeUnit): Boolean {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        return waitFor(timeout, unit)
    }

    val deadline = SystemClock.elapsedRealtime() + unit.toMillis(timeout)
    while (true) {
        try {
            exitValue()
            return true
        } catch (_: IllegalThreadStateException) {
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0L) return false
            Thread.sleep(minOf(remaining, PROCESS_WAIT_POLL_INTERVAL_MILLIS))
        }
    }
}

internal fun Process.destroyForciblyCompat() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        destroyForcibly()
    } else {
        destroy()
    }
}

private const val PROCESS_WAIT_POLL_INTERVAL_MILLIS = 50L

private data class TerminalExitState(
    val stopRequested: Boolean,
    val forcedStop: Boolean,
    val stopReason: String?,
)

internal data class AliveTerminalSnapshot(
    val generation: Long,
    val terminalIds: LongArray,
)

internal data class TerminalLogRangeSnapshot(
    val terminalId: Long,
    val generation: Long,
    val oldestAvailableId: Long,
    val latestId: Long,
    val lineCount: Int,
)
