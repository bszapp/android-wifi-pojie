package io.github.bszapp.wifitoolbox.service.world.modules.securityAudit

import android.os.SystemClock
import android.util.Log
import io.github.bszapp.wifitoolbox.contract.task.*
import io.github.bszapp.wifitoolbox.contract.world.flow.ManagedConnectionStage as ConnectWifiStage
import io.github.bszapp.wifitoolbox.contract.world.modules.securityAudit.*
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * 安全测试顶层任务的共享窗口调度器，同时受理字典和PIN记录。
 *
 * 调度线程只负责领号、开窗与收尾，[entries] 的读写也只发生在它身上；真正阻塞在连接上的
 * 工作交给工作线程，结果经 [outcomes] 回流。这样两种模式共用同一套状态机：
 *
 * - 每条MANAGED输入线都是一个独立窗口，空闲窗口按最久未尝试
 *   优先领一个排队记录；一条输入线一次只跑一个密码，做完一次尝试（成功/错误/异常）就回到
 *   队尾重新排号，窗口随即交还给下一个任务。
 *
 * 共享字典池按领取法运转：成员手头空了就向池子申领一个互不相同的候选并占住它，
 * 得到确定结果才交还，重试冷却期间保持归属。
 */
internal class SecurityAuditDispatcher(
    initialConfig: PskSecurityAuditConfig,
    private val managed: ManagedAuditController,
    initialPinConfig: WpsSecurityAuditConfig = WpsSecurityAuditConfig(),
    private val createPinAttempt: (WpsSecurityAuditTarget, WpsSecurityAuditConfig, TaskContext, () -> Unit) -> WpsSecurityAuditAttempt,
) {
    @Volatile private var config = initialConfig
    @Volatile private var pinConfig = initialPinConfig.withSharedAuditBehavior(initialConfig)
    private val updates = LinkedBlockingQueue<Command>()
    private val entries = mutableListOf<Entry>()
    private val pins = mutableListOf<WpsSecurityAuditAttempt>()
    /** 工作线程写、调度线程读；进度只搬数据，不直接改记录。 */
    private val stages = LinkedBlockingQueue<StageUpdate>()
    private val outcomes = LinkedBlockingQueue<Outcome>()
    /** 统计键由 SSID 和候选池 ID 组成；未共享时以记录 ID 作池 ID。 */
    private val groupStats = mutableMapOf<Pair<String, String>, AuditAttemptStats>()
    private val cooldownLog = AuditCooldownLog()
    /** recordId -> 正占用某张网卡的尝试。 */
    private val running = mutableMapOf<String, Job>()
    private var historyRevision = 0L
    private var historyUpdatedAt = 0L
    @Volatile private var accepting = true

    fun isAccepting(): Boolean = synchronized(updates) { accepting }

    fun currentConfig(): PskSecurityAuditConfig = config
    fun currentPinConfig(): WpsSecurityAuditConfig = pinConfig

    fun submitPins(targets: List<WpsSecurityAuditTarget>, context: TaskContext): Boolean = synchronized(updates) {
        if (!accepting) return false
        updates.offer(Command.AddPins(targets, context))
        true
    }

    fun configurePins(value: WpsSecurityAuditConfig): Boolean = synchronized(updates) {
        if (!accepting) return false
        updates.offer(Command.ConfigurePins(value.withSharedAuditBehavior(config)))
        true
    }

    fun submitGroup(input: PskSecurityAuditNetworkInput, passwords: List<String>,
        count: Int, context: TaskContext): Boolean =
        synchronized(updates) {
            if (!accepting) return false
            require(count > 0)
            updates.offer(Command.AddGroup(input, passwords, count, context))
            return true
        }

    fun joinGroup(input: PskSecurityAuditNetworkInput, count: Int, context: TaskContext): Boolean =
        synchronized(updates) {
            if (!accepting) return false
            require(count > 0)
            updates.offer(Command.JoinGroup(input, count, context))
            true
        }

    fun stopRecord(recordId: String): Boolean = synchronized(updates) {
        if (!accepting) return false
        updates.offer(Command.StopRecord(recordId))
        true
    }

    fun stopNetwork(ssid: String): Boolean = synchronized(updates) {
        if (!accepting) return false
        updates.offer(Command.StopNetwork(ssid))
        true
    }

    fun stopGroup(ssid: String, groupId: String): Boolean = synchronized(updates) {
        if (!accepting) return false
        updates.offer(Command.StopGroup(ssid, groupId))
        true
    }

    fun stopAll(): Boolean = synchronized(updates) {
        if (!accepting) return false
        accepting = false
        updates.offer(Command.StopAll)
        true
    }

    fun configure(value: PskSecurityAuditConfig): Boolean = synchronized(updates) {
        if (!accepting) return false
        updates.offer(Command.Configure(value))
        true
    }

    fun run() {
        try {
            while (true) {
                try {
                    drainUpdates()
                    drainStages()
                    reap()
                    closeUnusedNetworkCardSessions()
                    retireExhaustedPools()
                    refreshSchedulingStates()
                    dispatch()
                    retireExhaustedPools()
                    val active: List<PskSecurityAuditQueueEntry> = entries.filter { it.record.active } + pins.filter { it.active }
                    if (active.isEmpty() && running.isEmpty()) {
                        synchronized(updates) {
                            if (updates.isNotEmpty()) return@synchronized
                            accepting = false
                        }
                        if (accepting) continue
                        return
                    }
                    cooldownLog.update(active, running.isEmpty() &&
                        active.all { it.readyAt > SystemClock.elapsedRealtime() }) { text ->
                        auditContext()?.logAuditResult(text)
                    }
                    // 各个改状态的地方都自带 publish，这里不再重复广播。
                    if (running.isNotEmpty()) {
                        // 有窗口在跑就短等，保证停止/配置变更与进度能及时被处理。
                        outcomes.poll(POLL_WITH_RUNNING_MS, TimeUnit.MILLISECONDS)?.let(::finish)
                    } else {
                        // 共享池被占满的成员此刻领不到候选，拿它算等待会算成 0 并空转；
                        // 只把“手里有候选”或“池子还能发号”的成员纳入等待计算。
                        val schedulable: List<PskSecurityAuditQueueEntry> = entries.filter { it.active }.filter { entry ->
                            val pool = entry.pool
                            pool == null || entry.heldIndex != null || pool.claimable()
                        } + pins.filter { it.active }
                        val wait = if (schedulable.isEmpty() || freeWindows().isEmpty()) IDLE_POLL_MS
                        else PskSecurityAuditQueue.waitMillis(schedulable).coerceIn(1L, 2000L)
                        updates.poll(wait, TimeUnit.MILLISECONDS)?.let(::applyUpdate)
                    }
                } catch (stop: InterruptedException) {
                    throw stop
                } catch (error: Exception) {
                    Thread.sleep(100)
                }
            }
        } finally {
            synchronized(updates) { accepting = false }
            entries.forEach { it.attemptToken++ }
            pins.forEach { it.requestStop() }
            drainRunning()
            auditContext()?.let { context -> runCatching { managed.closeUnused(emptySet(), context) }
                .onFailure { context.log("关闭MANAGED连接会话失败：${it.message ?: it.javaClass.name}") } }
            entries.filter { it.record.active }.forEach {
                it.record = it.record.copy(state = PskSecurityAuditNetworkState.STOPPED,
                    stage = null, nextAttemptAt = null, updatedAt = System.currentTimeMillis(),
                    window = null, attemptPassword = null, message = "已停止")
            }
            entries.filter { it.record.state != PskSecurityAuditNetworkState.SUCCEEDED }.forEach {
                forgetNetwork(it, it.context)
            }
            pins.filter { it.active }.forEach { it.finishStopped() }
            publish()
        }
    }

    // ------------------------------------------------------------------ 调度

    /** 每条接入模块的MANAGED线路都是独立窗口，不按来源名称或后端合并。 */
    private fun availableInputs(): List<ManagedAuditInput> = managed.inputs()

    private fun dictionaryInputs(): List<ManagedAuditInput> = availableInputs().filter {
        it.available && it.source !in config.managedSourceBlacklist
    }

    private fun wpsInputs(): List<ManagedAuditInput> = availableInputs().filter {
        it.available && it.supportsWps && it.source !in config.managedSourceBlacklist
    }

    private fun allInputs(): List<ManagedAuditInput> =
        (dictionaryInputs() + wpsInputs()).distinctBy(ManagedAuditInput::id)

    private fun freeWindows(): List<ManagedAuditInput> {
        val used = running.values.mapTo(mutableSetOf()) { it.input.id }
        return allInputs().filterNot { it.id in used }
    }

    /** 把空闲窗口交给排队记录：最久未尝试的先上，领不到候选的（共享池被占满）跳过。 */
    private fun dispatch() {
        val free = freeWindows()
        if (free.isEmpty()) return
        val waiting = (entries.filter { it.active }.map { it.lastAttemptAt to it.record.id } +
            pins.filter { it.active }.map { it.lastAttemptAt to it.record.id }).sortedBy { it.first }
        val dictionaryIds = dictionaryInputs().mapTo(hashSetOf(), ManagedAuditInput::id)
        val wpsIds = wpsInputs().mapTo(hashSetOf(), ManagedAuditInput::id)
        val orderedWindows = free.sortedBy { input ->
            waiting.firstOrNull { (_, id) ->
                if (id in running) false
                else entries.firstOrNull { it.record.id == id }?.let {
                    it.readyAt <= SystemClock.elapsedRealtime() &&
                        input.id in dictionaryIds &&
                        (it.pool == null || it.heldIndex != null || it.pool?.claimable() == true)
                } ?: pins.firstOrNull { it.record.id == id }?.let {
                    input.id in wpsIds && it.readyAt <= SystemClock.elapsedRealtime()
                } ?: false
            }?.first ?: Long.MAX_VALUE
        }
        for (input in orderedWindows) {
            for ((_, id) in waiting) {
                if (running.containsKey(id)) continue
                val dictionary = entries.firstOrNull { it.record.id == id }
                val pin = pins.firstOrNull { it.record.id == id }
                if (dictionary != null && dictionary.active &&
                    input.id in dictionaryIds &&
                    dictionary.readyAt <= SystemClock.elapsedRealtime() && start(dictionary, input)) break
                if (pin != null && pin.active && input.id in wpsIds &&
                    pin.readyAt <= SystemClock.elapsedRealtime()) {
                    startPin(pin, input)
                    break
                }
            }
        }
    }

    private fun auditContext(): TaskContext? = entries.firstOrNull()?.context ?: pins.firstOrNull()?.context

    private fun startPin(pin: WpsSecurityAuditAttempt, input: ManagedAuditInput) {
        val child = pin.context.forAttempt(pin.record.ssid, {}, {
            pin.ensureRunning()
            if (!managed.contains(input.id)) throw AttemptChanged("MANAGED输入已移除")
        }, { config }, AuditRecordKind.WPS)
        val job = Job(pin.record.id, input, pin.record.ssid, "", null, config,
            child, SystemClock.elapsedRealtime(), 0, pin)
        running[pin.record.id] = job
        pin.lastAttemptAt = job.startedAt
        try {
            Thread({
                try {
                    pin.runAttempt(input, managed, child)
                    outcomes.offer(Outcome.PinFinished(job.recordId, input.id))
                } catch (error: Throwable) {
                    outcomes.offer(Outcome.PinFinished(job.recordId, input.id))
                }
            }, "security-audit-pin-${input.id}").apply { isDaemon = true; start() }
        } catch (error: Throwable) {
            running.remove(pin.record.id)
            throw error
        }
    }

    /** 取消选择后先等本轮清理完毕，再关闭持久会话。 */
    private fun closeUnusedNetworkCardSessions() {
        val context = auditContext() ?: return
        val keep = allInputs().mapTo(mutableSetOf(), ManagedAuditInput::id)
        running.values.forEach { keep.add(it.input.id) }
        managed.closeUnused(keep, context)
    }

    /**
     * 让一个记录占用 [window] 跑一次密码尝试；返回 false 表示这次没跑起来（共享池领不到
     * 候选或字典已尽），调用方应把窗口让给下一个候选。
     */
    private fun start(entry: Entry, input: ManagedAuditInput): Boolean {
        if (running.containsKey(entry.record.id)) return false
        val pool = entry.pool
        val position = if (pool == null) entry.record.completed
        else entry.heldIndex ?: pool.claim(entry.record.id) ?: return false
        entry.heldIndex = if (pool == null) null else position
        val password = entry.passwords.getOrNull(position)
        if (password == null) {
            exhaust(entry)
            publish()
            return false
        }
        val token = ++entry.attemptToken
        val selectedConfig = config
        entry.lastAttemptAt = SystemClock.elapsedRealtime()
        val started = entry.lastAttemptAt
        // 网卡方式的随机策略在本轮连接前决定并保持；返回 null 即使用设备原 MAC。
        val mac = selectMac(entry, selectedConfig)
        val child = entry.context.forAttempt(entry.record.input.ssid, { stage ->
            // 工作线程只投递数据，记录改写统一回到调度线程，避免并发写同一条记录。
            stages.offer(StageUpdate(entry.record.id, token, stage))
        }, {
            if (token != entry.attemptToken) throw AttemptChanged()
            if (!managed.contains(input.id)) throw AttemptChanged("MANAGED输入已移除")
        }, { config })
        val job = Job(entry.record.id, input, entry.record.input.ssid, password, mac,
            selectedConfig, child, started, position)
        running[entry.record.id] = job
        val previousAttemptIndex = entry.record.lastAttemptIndex
        try {
            entry.record = entry.record.copy(state = PskSecurityAuditNetworkState.CONNECTING, config = selectedConfig,
                attempts = entry.record.attempts + 1, nextAttemptAt = null,
                updatedAt = System.currentTimeMillis(),
                window = input.displayName, attemptPassword = password, lastAttemptIndex = position,
                message = if (mac != null) "正在尝试：$password\nMAC：$mac" else "正在尝试：$password",
                stage = ConnectWifiStage.ROUTER_COMMUNICATION)
            entry.context.log("[${entry.record.input.ssid}] 尝试字典第 ${position + 1}/${entry.passwords.size} 位" +
                " 窗口=${input.displayName}" + (mac?.let { " mac=$it" } ?: ""))
            publish()
            if (Log.isLoggable("WorldAuditPerfTest", Log.DEBUG)) {
                Log.d(
                    "WorldAuditPerfTest",
                    "dispatch.start record=${entry.record.id} input=${input.id} position=$position " +
                        "setupMs=${SystemClock.elapsedRealtime() - started}",
                )
            }
            Thread({ runJob(job) }, "psk-security-audit-${input.id}").apply {
                isDaemon = true
                start()
            }
        } catch (error: Throwable) {
            // 开窗失败必须原样交还候选与窗口，否则共享池会永远少一个候选。
            running.remove(entry.record.id)
            entry.heldIndex?.let { pool?.release(it) }
            entry.heldIndex = null
            entry.record = entry.record.copy(state = PskSecurityAuditNetworkState.QUEUED,
                stage = null, window = null, attemptPassword = null,
                attempts = entry.record.attempts - 1, lastAttemptIndex = previousAttemptIndex, message = "排队中",
                updatedAt = System.currentTimeMillis())
            throw error
        }
        return true
    }

    /** 工作线程：只跑阻塞的连接与清理，全程不改写 [entries] 里的记录字段。 */
    private fun runJob(job: Job) {
        val workerStartedAt = SystemClock.elapsedRealtime()
        if (Log.isLoggable("WorldAuditPerfTest", Log.DEBUG)) {
            Log.d(
                "WorldAuditPerfTest",
                "dispatch.worker.begin record=${job.recordId} input=${job.input.id} position=${job.position} " +
                    "threadQueueMs=${workerStartedAt - job.startedAt}",
            )
        }
        var duration = 0L
        try {
            val attempt = managed.runPsk(
                job.input.id, job.ssid, job.password, job.mac, job.config, job.child,
            )
            duration = attempt.durationMillis
            if (Log.isLoggable("WorldAuditPerfTest", Log.DEBUG)) {
                Log.d(
                    "WorldAuditPerfTest",
                    "dispatch.worker.result record=${job.recordId} input=${job.input.id} result=${attempt.result} " +
                        "reportedMs=${attempt.durationMillis} workerMs=${SystemClock.elapsedRealtime() - workerStartedAt}",
                )
            }
            outcomes.offer(Outcome.Finished(job.recordId, job.input.id, attempt.result, duration,
                rejectionDescription = attempt.rejectionDescription,
                configurationPrepared = attempt.configurationPrepared))
        } catch (error: AttemptChanged) {
            Thread.interrupted()
            logWorkerFailure(job, workerStartedAt, "AttemptChanged", null)
            outcomes.offer(Outcome.Aborted(job.recordId, job.input.id, error.retryableError))
        } catch (_: InterruptedException) {
            // 任务停止：交还窗口，收尾由调度线程统一处理。
            logWorkerFailure(job, workerStartedAt, "InterruptedException", null)
            outcomes.offer(Outcome.Aborted(job.recordId, job.input.id))
        } catch (error: ConnectionCleanupException) {
            logWorkerFailure(job, workerStartedAt, error.javaClass.simpleName, error.message)
            outcomes.offer(Outcome.CleanupFailed(job.recordId, job.input.id, error))
        } catch (error: Exception) {
            logWorkerFailure(job, workerStartedAt, error.javaClass.simpleName, error.message)
            outcomes.offer(Outcome.Finished(job.recordId, job.input.id, ConnectionAttemptResult.ERROR, duration,
                error.message ?: error.javaClass.name))
        }
    }

    private fun logWorkerFailure(job: Job, startedAt: Long, type: String, message: String?) {
        if (!Log.isLoggable("WorldAuditPerfTest", Log.DEBUG)) return
        Log.d(
            "WorldAuditPerfTest",
            "dispatch.worker.failure record=${job.recordId} input=${job.input.id} type=$type " +
                "workerMs=${SystemClock.elapsedRealtime() - startedAt} " +
                "message=${message.orEmpty().replace('\n', ' ')}",
        )
    }

    private fun reap() {
        while (true) finish(outcomes.poll() ?: break)
    }

    private fun drainStages() {
        var changed = false
        while (true) {
            val update = stages.poll() ?: break
            entries.firstOrNull { it.record.id == update.recordId }?.let { entry ->
                if (entry.attemptToken == update.token && running.containsKey(update.recordId) &&
                    entry.record.state == PskSecurityAuditNetworkState.CONNECTING) {
                    entry.record = entry.record.copy(stage = update.stage, updatedAt = System.currentTimeMillis())
                    changed = true
                }
            }
        }
        if (changed) publish()
    }

    /** 共享池再没有可领取的候选时，把仍然排队的成员整体收尾。 */
    private fun retireExhaustedPools() {
        var retired = false
        while (true) {
            val victim = entries.firstOrNull { it.record.active && it.pool?.exhausted() == true } ?: break
            exhaust(victim)
            retired = true
        }
        if (retired) publish()
    }

    // ------------------------------------------------------------------ 收尾

    private fun finish(outcome: Outcome) {
        val job = running.remove(outcome.recordId) ?: return
        if (Log.isLoggable("WorldAuditPerfTest", Log.DEBUG)) {
            Log.d(
                "WorldAuditPerfTest",
                "dispatch.finish record=${job.recordId} input=${job.input.id} outcome=${outcome.javaClass.simpleName} " +
                    "elapsedMs=${SystemClock.elapsedRealtime() - job.startedAt}",
            )
        }
        if (job.pin != null) {
            publish()
            return
        }
        val entry = entries.firstOrNull { it.record.id == outcome.recordId } ?: return
        val context = entry.context
        logAttemptOutcome(job, outcome, context)
        // 窗口已经交还：受理者与候选密码一并撤下，避免界面/通知继续显示上一轮的现场。
        if (entry.record.window != null || entry.record.attemptPassword != null) {
            entry.record = entry.record.copy(window = null, attemptPassword = null,
                updatedAt = System.currentTimeMillis())
        }
        if (outcome is Outcome.CleanupFailed) {
            scheduleRetry(entry, outcome.cause.cause?.message ?: outcome.cause.message ?: "连接清理异常")
            publish()
            return
        }
        if (!entry.record.active) {
            // 记录已被停止或被共享池的成功结论收走：本轮结果作废，只交还候选与窗口。
            entry.heldIndex?.let { entry.pool?.release(it) }
            entry.heldIndex = null
            forgetNetwork(entry, context)
            publish()
            return
        }
        when (outcome) {
            is Outcome.Aborted -> {
                if (outcome.errorMessage != null) {
                    scheduleRetry(entry, outcome.errorMessage)
                } else {
                    // 共享关系变化，本轮作废但候选与位置都保留，稍后重新排号。
                    entry.record = entry.record.copy(state = PskSecurityAuditNetworkState.QUEUED, stage = null,
                        nextAttemptAt = null, message = "排队中", attempts = entry.record.attempts - 1)
                }
                publish()
            }
            is Outcome.Finished -> finishAttempt(entry, job, outcome, context)
            is Outcome.CleanupFailed -> Unit
            is Outcome.PinFinished -> Unit
        }
    }

    /** 仅在占用窗口的一次尝试已结束并回收窗口后输出一条精简记录。 */
    private fun logAttemptOutcome(job: Job, outcome: Outcome, context: TaskContext) {
        val errorText = when (outcome) {
            is Outcome.Aborted -> outcome.errorMessage ?: return
            is Outcome.CleanupFailed -> outcome.cause.cause?.message ?: outcome.cause.message ?: "连接清理异常"
            is Outcome.Finished -> if (outcome.result == ConnectionAttemptResult.ERROR)
                outcome.errorMessage ?: job.child.attemptError ?: "连接执行异常，未返回错误详情"
                else null
            is Outcome.PinFinished -> return
        }
        val ssid = job.ssid.replace("\r", "\\r").replace("\n", "\\n")
        val source = job.input.logSource
        val password = job.password.replace("\r", "\\r").replace("\n", "\\n")
        val result = if (errorText != null) {
            "异常(${errorText.replace('\r', ' ').replace('\n', ' ')})"
        } else {
            val finished = outcome as Outcome.Finished
            when (finished.result) {
                ConnectionAttemptResult.SUCCESS -> "成功"
                ConnectionAttemptResult.FAILED -> "失败(${finished.duration}ms)"
                ConnectionAttemptResult.TIMEOUT -> "超时"
                ConnectionAttemptResult.REJECTED -> "路由器拒绝接入"
                ConnectionAttemptResult.ERROR -> error("异常结果应输出异常日志")
            }
        }
        context.logAuditResult("$source:PSK($ssid,$password):$result")
    }

    private fun finishAttempt(entry: Entry, job: Job, outcome: Outcome.Finished, context: TaskContext) {
        if (outcome.configurationPrepared) {
            entry.configurationInputId = job.input.id
            entry.configurationCleanupAttempted = false
        }
        val result = outcome.result
        val duration = outcome.duration
        val position = job.position
        val stats = groupStats.getOrPut(groupKey(entry)) { AuditAttemptStats() }
        // 旧版语义：只有明确的密码错误结论成为新耗时样本；瞬态轮并入上一样本。
        when (result) {
            ConnectionAttemptResult.FAILED -> stats.recordConclusive(duration)
            ConnectionAttemptResult.TIMEOUT, ConnectionAttemptResult.REJECTED,
            ConnectionAttemptResult.ERROR,
            -> stats.recordTransient(duration)
            ConnectionAttemptResult.SUCCESS -> Unit
        }
        entry.record = entry.record.copy(stage = null, updatedAt = System.currentTimeMillis(),
            groupElapsedMillis = stats.elapsedMillis,
            groupAverageAttemptMillis = stats.averageAttemptMillis)
        context.log("[${entry.record.input.ssid}] 本次结果=$result，耗时=${duration}ms")
        when (result) {
            ConnectionAttemptResult.SUCCESS -> {
                entry.record = entry.record.copy(state = PskSecurityAuditNetworkState.SUCCEEDED,
                    password = job.password, dictionaryPosition = position + 1,
                    completed = position + 1, message = "发现弱密码，建议立即更换")
                entry.heldIndex = null
                entry.pool?.let { pool ->
                    pool.resolved(position + 1)
                    entries.filter { it.pool === pool }.forEach { member ->
                        member.record = member.record.copy(completed = pool.completed,
                            poolCompleted = pool.completed, updatedAt = System.currentTimeMillis())
                        if (member !== entry && member.record.active) {
                            // 多线程下同组成员可能正占着别的网卡在跑，一并撤销。
                            member.attemptToken++
                            member.record = member.record.copy(state = PskSecurityAuditNetworkState.STOPPED,
                                stage = null, nextAttemptAt = null, message = "共享候选池已找到密码")
                            forgetNetwork(member, member.context)
                        }
                    }
                }
                context.log("[${entry.record.input.ssid}] 已在字典第 ${entry.record.dictionaryPosition} 位发现弱密码")
            }
            ConnectionAttemptResult.FAILED -> advance(entry)
            ConnectionAttemptResult.TIMEOUT, ConnectionAttemptResult.REJECTED -> {
                scheduleRetry(entry,
                    if (result == ConnectionAttemptResult.TIMEOUT) "超时"
                    else outcome.rejectionDescription ?: "路由器拒绝接入")
            }
            ConnectionAttemptResult.ERROR -> {
                scheduleRetry(entry, outcome.errorMessage ?: job.child.attemptError ?: "连接执行异常")
            }
        }
        if (!entry.record.active && entry.record.state != PskSecurityAuditNetworkState.SUCCEEDED) {
            forgetNetwork(entry, context)
        }
        entry.pool?.let { pool ->
            entries.filter { it.pool === pool && !it.record.active && it.record.state != PskSecurityAuditNetworkState.SUCCEEDED }
                .forEach { forgetNetwork(it, it.context) }
        }
        // 一次尝试完成后，公共候选池的每个 SSID 都收到相同的历史事件。
        historyRevision++
        historyUpdatedAt = maxOf(System.currentTimeMillis(), historyUpdatedAt + 1)
        (entry.pool?.let { pool -> entries.filter { it.pool === pool } } ?: listOf(entry)).forEach { member ->
            member.record = member.record.copy(historyRevision = historyRevision,
                historyUpdatedAt = historyUpdatedAt)
        }
        publish()
    }

    /** 任务结束前等所有窗口交还；停止指令会让工作线程在一次轮询内主动退出。 */
    private fun drainRunning() {
        val interrupted = Thread.interrupted()
        val deadline = SystemClock.elapsedRealtime() + SHUTDOWN_DEADLINE_MS
        try {
            while (running.isNotEmpty() && SystemClock.elapsedRealtime() < deadline) {
                val outcome = try { outcomes.poll(WINDOW_DRAIN_POLL_MS, TimeUnit.MILLISECONDS) }
                catch (_: InterruptedException) { null }
                if (outcome != null) {
                    try { finish(outcome) }
                    catch (error: Exception) {
                        entries.firstOrNull { it.record.id == outcome.recordId }?.context
                            ?.log("收尾窗口未确认断开：${error.message ?: error.javaClass.name}")
                    }
                }
            }
            if (running.isNotEmpty()) {
                running.keys.forEach { id -> entries.firstOrNull { it.record.id == id }?.context
                    ?.log("等待窗口交还超时，直接关闭脚本会话") }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    // ------------------------------------------------------------------ 状态

    private fun advance(entry: Entry) {
        val pool = entry.pool
        if (pool == null) {
            val completed = entry.record.completed + 1
            entry.readyAt = 0
            entry.record = entry.record.copy(completed = completed, retryCount = 0, nextAttemptAt = null,
                state = if (completed >= entry.passwords.size) PskSecurityAuditNetworkState.EXHAUSTED
                else PskSecurityAuditNetworkState.QUEUED,
                message = if (completed >= entry.passwords.size) "给定字典未发现密码" else "排队中")
            return
        }
        // 共享池：交还手头这个候选，公共进度前进一位，其他成员可以接着领。
        entry.heldIndex?.let(pool::consume)
        entry.heldIndex = null
        val completed = pool.completed
        val now = System.currentTimeMillis()
        entries.filter { it.pool === pool }.forEach { member ->
            if (member === entry) {
                member.readyAt = 0
                member.record = member.record.copy(completed = completed, poolCompleted = completed,
                    retryCount = 0, nextAttemptAt = null, state = PskSecurityAuditNetworkState.QUEUED,
                    updatedAt = now, message = "排队中")
            } else {
                // 公共游标前进不影响其他任务手中候选、重试次数或冷却时间。
                member.record = member.record.copy(completed = completed, poolCompleted = completed,
                    updatedAt = now)
            }
        }
    }

    private fun exhaust(entry: Entry) {
        val members = entry.pool?.let { pool -> entries.filter { it.pool === pool } } ?: listOf(entry)
        members.filter { it.record.active }.forEach { member ->
            member.heldIndex = null
            member.record = member.record.copy(state = PskSecurityAuditNetworkState.EXHAUSTED,
                stage = null, message = "给定字典未发现密码")
            forgetNetwork(member, member.context)
        }
    }

    private fun drainUpdates() {
        while (true) applyUpdate(updates.poll() ?: break)
    }

    private fun applyUpdate(update: Command) {
        when (update) {
            is Command.AddPins -> update.targets.forEach { target ->
                pins += createPinAttempt(target, pinConfig, update.context) { updates.offer(Command.PinChanged) }
            }
            is Command.ConfigurePins -> {
                pinConfig = update.config.withSharedAuditBehavior(config)
                pins.filter { it.active }.forEach { it.configure(pinConfig) }
            }
            Command.PinChanged -> Unit
            is Command.AddGroup -> {
                val source = add(update.network, update.passwords, update.context)
                source.context.log("[${source.record.input.ssid}] 已加入候号队列，候选字典固定")
                repeat(update.count - 1) {
                    val joined = sharePool(source, update.network, update.context)
                    joined.context.log("[${joined.record.input.ssid}] 已加入共享候选池 ${joined.pool?.id}")
                }
            }
            is Command.JoinGroup -> {
                val source = entries.firstOrNull { it.record.id == update.network.sharedWithRecordId && it.record.active }
                if (source == null) {
                    update.context.log("[${update.network.ssid}] 共享来源测试记录不存在，加入失败")
                } else {
                    repeat(update.count) {
                        val joined = sharePool(source, update.network, update.context)
                        joined.context.log("[${joined.record.input.ssid}] 已加入共享候选池 ${joined.pool?.id}")
                    }
                }
            }
            is Command.StopRecord -> {
                val entry = entries.firstOrNull { it.record.id == update.recordId && it.record.active }
                if (entry != null) stopEntry(entry, "用户停止此测试")
                pins.firstOrNull { it.record.id == update.recordId && it.active }?.let { pin ->
                    pin.requestStop()
                    if (pin.record.id !in running) pin.finishStopped()
                }
            }
            is Command.StopNetwork -> entries.filter { it.record.active && it.record.ssid == update.ssid }
                .forEach { stopEntry(it, "用户停止此网络的测试") }
            is Command.StopGroup -> entries.filter {
                it.record.active && it.record.ssid == update.ssid &&
                    (it.record.groupId ?: it.record.id) == update.groupId
            }.forEach { stopEntry(it, "用户停止此候选池的测试") }
            Command.StopAll -> {
                entries.filter { it.record.active }.forEach { stopEntry(it, "用户停止安全测试") }
                pins.filter { it.active }.forEach { pin ->
                    pin.requestStop()
                    if (pin.record.id !in running) pin.finishStopped()
                }
            }
            is Command.Configure -> {
                config = update.config
                pinConfig = pinConfig.withSharedAuditBehavior(config)
                pins.filter { it.active }.forEach { it.configure(pinConfig) }
                entries.filter { it.record.active }.forEach {
                    it.record = it.record.copy(config = config)
                    if (it.record.retryCount > 0 && !running.containsKey(it.record.id)) {
                        it.readyAt = PskSecurityAuditQueue.readyAt(it.lastAttemptAt, cooldownMillis(it.record.retryCount))
                        it.record = it.record.copy(nextAttemptAt = PskSecurityAuditQueue.displayTime(it.readyAt),
                            state = if (it.readyAt > SystemClock.elapsedRealtime()) PskSecurityAuditNetworkState.COOLDOWN else PskSecurityAuditNetworkState.QUEUED)
                    }
                    it.context.log("弱密码检测运行配置已更新")
                }
            }
        }
        publish()
    }

    private fun stopEntry(entry: Entry, reason: String) {
        if (running.containsKey(entry.record.id)) entry.attemptToken++
        else {
            entry.heldIndex?.let { entry.pool?.release(it) }
            entry.heldIndex = null
        }
        entry.record = entry.record.copy(state = PskSecurityAuditNetworkState.STOPPED,
            stage = null, nextAttemptAt = null, updatedAt = System.currentTimeMillis(),
            window = null, attemptPassword = null, message = reason)
        if (!running.containsKey(entry.record.id)) forgetNetwork(entry, entry.context)
        entry.context.log("[${entry.record.ssid}] $reason")
    }

    private fun add(input: PskSecurityAuditNetworkInput, passwords: List<String>, context: TaskContext): Entry {
        val now = System.currentTimeMillis()
        val source = Entry(context, AuditRecord.Dictionary(UUID.randomUUID().toString(), input, config,
            now, now, PskSecurityAuditNetworkState.QUEUED, passwords.size,
            completed = input.startIndex.coerceIn(0, passwords.size)), passwords)
        entries += source
        return source
    }

    /**
     * 把一条新记录接进 [source] 的候选池；首次调用会把来源记录升级为共享池模式。
     * 正在跑的来源本轮作废，保证它仍占着的候选能被正确搬进新池。
     */
    private fun sharePool(source: Entry, network: PskSecurityAuditNetworkInput, context: TaskContext): Entry {
        if (running.containsKey(source.record.id)) source.attemptToken++
        val held = running[source.record.id]?.position ?: source.heldIndex
        val pool = source.pool ?: Pool(source.record.id, source.passwords,
            startCursor = maxOf(source.record.completed, (held ?: -1) + 1),
            initialCompleted = source.record.completed).also {
                source.pool = it
                source.heldIndex = held
                source.record = source.record.copy(groupId = it.id, poolCompleted = it.completed)
                if (held != null) it.owners[held] = source.record.id
            }
        val now = System.currentTimeMillis()
        val joined = Entry(context, AuditRecord.Dictionary(UUID.randomUUID().toString(), network, config, now, now,
            if (source.record.active) PskSecurityAuditNetworkState.QUEUED else PskSecurityAuditNetworkState.STOPPED,
            pool.passwords.size, completed = pool.completed,
            message = if (source.record.active) "排队中" else "共享来源记录已结束",
            groupId = pool.id, poolCompleted = pool.completed), pool.passwords, pool = pool)
        entries += joined
        return joined
    }

    private fun publish() {
        entries.forEach { entry ->
            if (!entry.record.active) return@forEach
            val stats = groupStats[groupKey(entry)] ?: return@forEach
            if (entry.record.groupElapsedMillis != stats.elapsedMillis ||
                entry.record.groupAverageAttemptMillis != stats.averageAttemptMillis) {
                entry.record = entry.record.copy(groupElapsedMillis = stats.elapsedMillis,
                    groupAverageAttemptMillis = stats.averageAttemptMillis,
                    updatedAt = System.currentTimeMillis())
            }
        }
        // 所有内部测试记录归属同一个顶层任务；窗口清单是该调度器的资源视图。
        val visibleWindows = allInputs().map(ManagedAuditInput::displayName)
        auditContext()?.publishAuditNetworks(config, entries.map { it.record } + pins.map { it.record }, visibleWindows, pinConfig)
    }

    private fun refreshSchedulingStates() {
        val now = SystemClock.elapsedRealtime()
        val dictionaryAvailable = dictionaryInputs().isNotEmpty()
        val wpsAvailable = wpsInputs().isNotEmpty()
        var changed = false
        entries.filter { it.record.active && it.record.id !in running }.forEach { entry ->
            val state = when {
                entry.readyAt > now -> PskSecurityAuditNetworkState.COOLDOWN
                dictionaryAvailable -> PskSecurityAuditNetworkState.QUEUED
                else -> PskSecurityAuditNetworkState.UNSCHEDULED
            }
            if (entry.record.state != state) {
                entry.record = entry.record.copy(
                    state = state,
                    message = if (state == PskSecurityAuditNetworkState.UNSCHEDULED) "无调度" else entry.record.message,
                    updatedAt = System.currentTimeMillis(),
                )
                changed = true
            }
        }
        pins.filter { it.active && it.record.id !in running }.forEach { pin ->
            if (pin.refreshSchedulingState(wpsAvailable, now)) changed = true
        }
        if (changed) publish()
    }

    private fun scheduleRetry(entry: Entry, reason: String) {
        val count = entry.record.retryCount + 1
        val delay = cooldownMillis(count)
        entry.readyAt = PskSecurityAuditQueue.readyAt(entry.lastAttemptAt, delay)
        entry.record = entry.record.copy(
            retryCount = count,
            state = if (delay > 0) PskSecurityAuditNetworkState.COOLDOWN else PskSecurityAuditNetworkState.QUEUED,
            stage = null,
            message = "$reason，第${count}次重试",
            nextAttemptAt = PskSecurityAuditQueue.displayTime(entry.readyAt),
            updatedAt = System.currentTimeMillis(),
        )
    }

    private fun forgetNetwork(entry: Entry, context: TaskContext) {
        val inputId = entry.configurationInputId ?: return
        if (entry.configurationCleanupAttempted) return
        entry.configurationCleanupAttempted = true
        try {
            val successful = entries.lastOrNull {
                it.record.input.ssid == entry.record.input.ssid &&
                    it.record.state == PskSecurityAuditNetworkState.SUCCEEDED
            }
            if (successful != null) {
                val password = successful.record.password
                if (password.isNullOrEmpty()) {
                    context.log("[${entry.record.input.ssid}] 已有成功记录但无可恢复的密码，保留网络配置")
                } else {
                    managed.restoreOrForget(inputId, entry.record.input.ssid, password, context)
                }
            } else managed.restoreOrForget(inputId, entry.record.input.ssid, null, context)
        } catch (error: Exception) {
            context.log("[${entry.record.input.ssid}] 遗忘网络失败：${error.message ?: error.javaClass.name}")
        }
    }

    /**
     * 决定本次连接使用的 MAC；null 表示使用设备原 MAC。
     *
     * 异常时更换/每次更换在首次尝试就使用随机地址，并在该网络的后续尝试中一直保持，
     * 不再回退到设备地址；同一密码连续重试次数达到阈值时即换成新的随机地址。
     * 每次更换等价于阈值 0，即每次尝试都换新。
     */
    private fun selectMac(entry: Entry, config: PskSecurityAuditConfig): String? {
        return when (config.macMode) {
            PskSecurityAuditMacMode.DEVICE -> { entry.mac = null; null }
            PskSecurityAuditMacMode.EVERY_ATTEMPT -> randomMacAddress().also { entry.mac = it }
            PskSecurityAuditMacMode.ON_FAILURE ->
                if (entry.mac == null || entry.record.retryCount >= config.macChangeThreshold) {
                    randomMacAddress().also { entry.mac = it }
                } else entry.mac
        }
    }

    /** 本地管理的单播随机 MAC，避开多播位。 */
    private fun randomMacAddress(): String =
        (1..6).joinToString(":") { "%02x".format(SECURE_RANDOM.nextInt(256) and 0xfc or 0x02) }

    private fun cooldownMillis(retries: Int): Long =
        PskSecurityAuditQueue.cooldownMillis(config.cooldownBaseMillis, retries)

    private class AttemptChanged(val retryableError: String? = null) : InterruptedException(retryableError)

    private fun groupKey(entry: Entry): Pair<String, String> =
        entry.record.input.ssid to (entry.record.groupId ?: entry.record.id)

    /** 一次占用某张网卡的尝试；只有调度线程会创建和销毁它。 */
    private class Job(val recordId: String, val input: ManagedAuditInput, val ssid: String, val password: String,
        val mac: String?, val config: PskSecurityAuditConfig, val child: TaskContext,
        val startedAt: Long, val position: Int, val pin: WpsSecurityAuditAttempt? = null)

    private sealed interface Outcome {
        val recordId: String
        val inputId: String
        data class PinFinished(override val recordId: String, override val inputId: String) : Outcome
        data class Finished(override val recordId: String, override val inputId: String,
            val result: ConnectionAttemptResult, val duration: Long, val errorMessage: String? = null,
            val rejectionDescription: String? = null, val configurationPrepared: Boolean = false) : Outcome
        data class Aborted(override val recordId: String, override val inputId: String,
            val errorMessage: String? = null) : Outcome
        data class CleanupFailed(override val recordId: String, override val inputId: String,
            val cause: ConnectionCleanupException) : Outcome
    }

    private class StageUpdate(val recordId: String, val token: Long, val stage: ConnectWifiStage)

    /**
     * 共享字典池：同组成员共用一份候选，按领取法各占一个互不相同的下标。
     *
     * [claim] 优先发回被成员放回（停止/异常）的下标，其次才是从未领取过的新下标；
     * [consume] 表示该下标已判定为错误并丢弃；[release] 表示结果未知、交还给别人重试。
     * 正被占领的下标在重试冷却期间保持归属，别的成员领不走。
     */
    private class Pool(val id: String, val passwords: List<String>, startCursor: Int = 0,
        initialCompleted: Int = 0) {
        /** 已判定为错误的候选数量，即公共进度。 */
        var completed = initialCompleted
            private set
        private var cursor = startCursor.coerceIn(0, passwords.size)
        val owners = mutableMapOf<Int, String>()
        val released = sortedSetOf<Int>()

        fun claimable(): Boolean = cursor < passwords.size || released.isNotEmpty()
        fun exhausted(): Boolean = !claimable() && owners.isEmpty()

        fun claim(memberId: String): Int? {
            if (!claimable()) return null
            val index = released.firstOrNull()?.also { released.remove(it) } ?: cursor++
            owners[index] = memberId
            return index
        }

        fun consume(index: Int) { if (owners.remove(index) != null) completed++ }

        fun release(index: Int) { if (owners.remove(index) != null) released += index }

        /** 某成员发现密码，整池收束：进度取已确定的那一项，之后不再发号。 */
        fun resolved(foundAt: Int) {
            completed = maxOf(completed, foundAt)
            owners.clear()
            released.clear()
            cursor = passwords.size
        }
    }

    private data class Entry(val context: TaskContext,
        var record: AuditRecord.Dictionary, val passwords: List<String>,
        override var lastAttemptAt: Long = 0, override var readyAt: Long = 0,
        var pool: Pool? = null,
        /** 随机 MAC 策略下该网络当前保持的地址；null 表示使用设备原 MAC。 */
        var mac: String? = null,
        // 排队中的记录尚未提交系统配置；停止它不能清理同 SSID 其他记录正在使用的配置。
        // 工作线程回写、调度线程读取，因此需要 volatile。
        @field:Volatile var configurationInputId: String? = null,
        @field:Volatile var configurationCleanupAttempted: Boolean = false,
        /** 共享池中当前占领的候选；重试冷却期间保持，独立记录恒为 null。 */
        var heldIndex: Int? = null,
        /** 递增即撤销该记录进行中的尝试；调度线程写、工作线程读。 */
        @field:Volatile var attemptToken: Long = 0,
    ) : PskSecurityAuditQueueEntry {
        override val active get() = record.active
    }

    private sealed interface Command {
        data class AddPins(val targets: List<WpsSecurityAuditTarget>, val context: TaskContext) : Command
        data class ConfigurePins(val config: WpsSecurityAuditConfig) : Command
        data object PinChanged : Command
        data class AddGroup(val network: PskSecurityAuditNetworkInput, val passwords: List<String>,
            val count: Int, val context: TaskContext) : Command
        data class JoinGroup(val network: PskSecurityAuditNetworkInput,
            val count: Int, val context: TaskContext) : Command
        data class StopRecord(val recordId: String) : Command
        data class StopNetwork(val ssid: String) : Command
        data class StopGroup(val ssid: String, val groupId: String) : Command
        data object StopAll : Command
        data class Configure(val config: PskSecurityAuditConfig) : Command
    }

    private companion object {
        val SECURE_RANDOM = java.security.SecureRandom()
        const val POLL_WITH_RUNNING_MS = 200L
        const val IDLE_POLL_MS = 200L
        const val WINDOW_DRAIN_POLL_MS = 200L
        const val SHUTDOWN_DEADLINE_MS = 20_000L
    }
}
