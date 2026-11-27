package io.github.bszapp.wifitoolbox.service

import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import io.github.bszapp.wifitoolbox.contract.world.WorldNetwork
import io.github.bszapp.wifitoolbox.contract.world.WorldScan
import io.github.bszapp.wifitoolbox.contract.world.WorldSnapshot
import io.github.bszapp.wifitoolbox.contract.wifilist.WifiState
import io.github.bszapp.wifitoolbox.contract.wifilist.connection
import io.github.bszapp.wifitoolbox.contract.wifilist.isScanning
import io.github.bszapp.wifitoolbox.contract.wifilist.scanResults
import io.github.bszapp.wifitoolbox.contract.wifilist.wpsDeviceInfo
import io.github.bszapp.wifitoolbox.contract.world.ModuleKind
import io.github.bszapp.wifitoolbox.contract.world.*
import io.github.bszapp.wifitoolbox.service.wifilog.*
import android.util.Log
import java.net.NetworkInterface
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

internal class WorldRuntime(
    private val androidApi: () -> AndroidApi,
    hybridScanner: HybridWifiScanner,
    systemLogs: LogcatRecorder,
    terminals: TerminalManager,
    reportError: (String, Throwable) -> Unit,
    private val log: (Long, Long, String) -> Unit,
) {
    private val commands = Executors.newSingleThreadExecutor()
    private val discovery = Executors.newSingleThreadScheduledExecutor()
    private val hardwarePoll = Executors.newSingleThreadScheduledExecutor()
    private val observationSequence = java.util.concurrent.atomic.AtomicLong()
    private var lastObservation = 0L
    private val started = AtomicBoolean()
    private val lifecycle = Any()
    private var closing = false
    private val interfaces = WorldInterfaces(terminals)
    private val router = WorldRouter()
    private val flows = WorldFlowManager(router)
    private val cardManagers = WorldSupplicantPool(router, flows, terminals) { androidApi().getDeviceName() }
    private val analyzer = WifiLogAnalyzer(systemLogs)
    private val managedConnections = WorldManagedConnections(
        router = router,
        managers = cardManagers,
        androidApi = androidApi,
        analyzer = analyzer,
        systemState = { systemState.get() },
        startSystemScan = { systemScanner.startScan(ignoreActive = true) },
        dispatch = { work -> synchronized(lifecycle) { if (!closing) commands.execute(work) } },
    )
    private val scanControllers = WorldScanControllers(router, flows)
    private val monitorBackend = WorldMonitorBackend(router, cardManagers)
    init {
        flows.attachManagedBackend(managedConnections)
        flows.attachMonitorBackend(monitorBackend)
        flows.attachScanProvider(scanControllers::flow)
    }
    private val wpsTasks = WorldWpsTasks(
        androidApi = androidApi,
        reportError = reportError,
        connectionValid = { module, connectionUuid ->
            runCatching { flows.managedFlow(router.id, module, connectionUuid) }.isSuccess
        },
        providers = listOf(WorldManagedWpsProvider(flows) { router.id }),
    )
    private val captures = WorldCapturePool(
        router, flows, terminals,
        { runCatching { androidApi().getSavedWifiList() }.getOrDefault(emptyList()) }, reportError,
    )
    private val stores = java.util.concurrent.ConcurrentHashMap<Long, WorldModuleTasks>()
    private val lastWpsDiagnostics = java.util.concurrent.ConcurrentHashMap<Long, String>()
    private fun tasks(module: Long) = stores.computeIfAbsent(module) { WorldModuleTasks { task, line -> log(module, task, line) } }
    private val connectionTasks = WorldConnectionTasks(router, flows, ::tasks)

    private val auditTasks = WorldAuditTasks(
        router = router,
        flows = flows,
        terminals = terminals,
        androidApi = androidApi,
        analyzer = analyzer,
        scanResults = { module -> scanState(router.id, module).results },
        log = log,
        reportError = reportError,
    )
    fun moduleTasks(world: String, module: Long): WorldTaskList {
        val snapshot = router.snapshot()
        require(world == snapshot.worldId && snapshot.modules.any { it.id == module }) { "模块已移除" }
        return stores[module]?.snapshot() ?: WorldTaskList(emptyList())
    }

    fun moduleTask(world: String, module: Long, task: Long): WorldTaskState {
        val snapshot = router.snapshot()
        require(world == snapshot.worldId && snapshot.modules.any { it.id == module }) { "模块已移除" }
        return requireNotNull(stores[module]?.task(task)) { "任务不存在" }
    }

    fun activitySummary(): String? = listOfNotNull(captures.activitySummary(),
        connectionTasks.activitySummary(),
        wpsTasks.activeModules().takeIf { it.isNotEmpty() }?.joinToString("，") { "WPS任务（$it）执行中" },
        auditTasks.activitySummary(),
    ).takeIf { it.isNotEmpty() }?.joinToString("，")
    fun startConnection(world: String, module: Long, input: WorldConnectionStart) = enqueue {
        connectionTasks.start(world, module, input)
    }

    fun startWps(world: String, module: Long, input: WorldWpsStart) = enqueue {
        Log.i("WorldWpsDiagnostic", "startRequested world=$world module=$module action=${input.action} ssid=${input.ssid}")
        val current = router.snapshot()
        Log.d("WorldWpsDiagnostic", "startSnapshot currentWorld=${current.worldId} requestedWorld=$world module=$module")
        require(world == current.worldId) { "世界已重新启动" }
        val targetModule = requireNotNull(current.modules.find { it.id == module }) { "网络连接模块已移除" }
        require(targetModule.kind == ModuleKind.CONNECTION) { "WPS只能由网络连接模块启动" }
        val scanInputs = flows.inputUuids(world, module, FlowType.SCAN)
        Log.d("WorldWpsDiagnostic", "startScanInput module=$module scanInputs=$scanInputs")
        require(scanInputs.isNotEmpty()) { "网络连接模块的SCAN输入为空" }
        require(input.action == WorldAction.WPS_PIN || input.action == WorldAction.WPS_PBC) { "无效的WPS任务类型" }
        require(!tasks(module).active()) { "当前模块已有运行中的任务" }
        val connectionUuid = flows.connectionUuid(world, module, input.managedInputId, FlowType.MANAGED)
        val managed = flows.managedFlow(world, module, connectionUuid)
        check(managed.state.value.supportsWps) { "所选MANAGED输入未提供WPS控制" }
        val providerSupported = wpsTasks.supports(module, connectionUuid)
        Log.d("WorldWpsDiagnostic", "startManagedConnection module=$module connection=$connectionUuid " +
            "providerSupported=$providerSupported providers=${wpsTasks.diagnostic(module, connectionUuid)}")
        check(providerSupported) { "当前MANAGED控制后端未提供WPS能力" }
        wpsTasks.start(
            module,
            connectionUuid,
            input,
            consumerScanState(world, module).results,
            tasks(module),
        )
    }

    fun stopTask(world: String, module: Long, id: Long) = enqueue {
        val task = moduleTasks(world, module).tasks.find { it.id == id && it.phase == WorldTaskPhase.RUNNING }
            ?: return@enqueue
        when (task.slot) {
            WorldTaskSlot.CONNECTION -> connectionTasks.stopTask(module, id)
            WorldTaskSlot.WPS -> wpsTasks.stop(module, id)
            WorldTaskSlot.RECORD -> {
                executeAction(world, module, WorldAction.STOP_RECORDING, "", "")
                tasks(module).update(task.slot, "已停止录制", WorldTaskPhase.STOPPED)
            }
            WorldTaskSlot.CLEAR -> {
                val progress = captures.clearProgress(module)?.takeIf { it.isRunning } ?: return@enqueue
                captures.clear(world, module, WorldAction.INTERRUPT_CLEAR, progress.operationId.toString())
                tasks(module).update(task.slot, "手动中断清理", WorldTaskPhase.STOPPED)
            }
        }
    }

    private fun observeTasks() {
        connectionTasks.observe()
        for ((module, store) in stores) {
            if (store.active(WorldTaskSlot.RECORD) && !captures.recording(module)) {
                val error = captures.recordingError(module)
                store.update(WorldTaskSlot.RECORD, error ?: "录制已结束", if (error == null) WorldTaskPhase.STOPPED else WorldTaskPhase.FAILED)
            }
            if (store.active(WorldTaskSlot.CLEAR) && captures.clearProgress(module)?.isRunning != true) {
                val error = captures.recordingError(module)
                store.update(WorldTaskSlot.CLEAR, error ?: "清理已结束", if (error == null) WorldTaskPhase.SUCCEEDED else WorldTaskPhase.FAILED)
            }
        }
    }

    fun setContainerAvailable(available: Boolean) = enqueue {
        if (!available) {
            wpsTasks.stopAll()
            auditTasks.stopAll()
        }
        captures.setContainerAvailable(available)
        cardManagers.setContainerAvailable(available)
    }

    private val systemState = AtomicReference<WifiState?>(null)
    private val systemScanner = NormalWifiScanner(
        androidApi = androidApi,
        hybridScanner = hybridScanner,
        parseUnderlyingResults = { error("系统网络模块仅提供Android扫描数据") },
        onState = { state, publish -> publish { systemState.set(state) } },
        onSavedNetworksChanged = {},
        onError = reportError,
    )

    fun start() {
        if (!started.compareAndSet(false, true)) return
        router.setAndroidSourceAvailable(true)
        systemScanner.setEnabled(true)
        cardManagers.start { enqueue(it) }
        captures.start()
        discovery.scheduleWithFixedDelay({ runCatching { enqueue {
            router.advanceRecipes()
            flows.refresh()
            scanControllers.refresh()
            captures.refresh()
            auditTasks.detachInvalid()
            observeTasks()
        } } }, 0, 250, TimeUnit.MILLISECONDS)
        hardwarePoll.scheduleWithFixedDelay({
            runCatching { readInterfaces()?.let { result -> enqueue { publishInterfaces(result) } } }
        }, 0, 3, TimeUnit.SECONDS)
    }

    private data class Observation(val sequence: Long, val interfaces: Map<String, WirelessInterfaceNetlink.RadioInterface>,
        val android: Set<String>?)

    private fun readInterfaces(): Observation? {
        val sequence = observationSequence.incrementAndGet()
        val interfaces = runCatching { WirelessInterfaceNetlink.worldInterfaces() }.getOrNull() ?: return null
        val system = runCatching { systemInterfaces() }.getOrNull()
        val connected = runCatching { androidInterface(interfaces.keys) }.getOrNull()
        return Observation(sequence, interfaces, if (connected != null) system.orEmpty() + connected else system)
    }

    private fun publishInterfaces(result: Observation) {
        if (result.sequence <= lastObservation) return
        lastObservation = result.sequence
        val revision = router.snapshot().revision
        router.discoverInterfaces(result.interfaces, result.android)
        if (router.snapshot().revision != revision) {
            cardManagers.detachInvalid()
            captures.refresh()
            auditTasks.detachInvalid()
            connectionTasks.detachInvalid()
        }
    }

    private fun discover() { readInterfaces()?.let(::publishInterfaces) }

    private fun systemInterfaces(): Set<String>? {
        val binder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java)
            .invoke(null, "wificond") as? android.os.IBinder ?: return null
        // wificond在不同Android版本有两种包名。只接受实际返回的接口名。
        val descriptor = binder.interfaceDescriptor ?: return null
        fun asInterface(type: String, handle: android.os.IBinder): Any =
            Class.forName(type + "\$Stub").getMethod("asInterface", android.os.IBinder::class.java).invoke(null, handle)!!
        val service = asInterface(descriptor, binder)
        var queried = false
        val names = buildSet {
            for (getter in listOf("getClientInterfaces", "getApInterfaces")) {
                val handles = runCatching { Class.forName(descriptor).methods.firstOrNull { it.name.equals(getter, ignoreCase = true) && it.parameterCount == 0 }?.invoke(service) as? List<*> }.getOrNull() ?: continue
                queried = true
                for (entry in handles) {
                    val handle = when (entry) {
                        is android.os.IBinder -> entry
                        is android.os.IInterface -> entry.asBinder()
                        else -> continue
                    }
                    runCatching {
                        val type = requireNotNull(handle.interfaceDescriptor)
                        Class.forName(type).methods.firstOrNull { it.name.equals("getInterfaceName", ignoreCase = true) && it.parameterCount == 0 }?.invoke(asInterface(type, handle)) as? String
                    }.getOrNull()?.let(::add)
                }
            }
        }
        return names.takeIf { queried }
    }

    private fun androidInterface(candidates: Set<String>): String? {
        val mac = systemState.get().connection?.macAddress ?: return null
        if (mac.equals("02:00:00:00:00:00", ignoreCase = true) || mac == "00:00:00:00:00:00") return null
        return candidates.singleOrNull { name ->
            val hardware = NetworkInterface.getByName(name)?.hardwareAddress ?: return@singleOrNull false
            val address = hardware.joinToString(":") { "%02x".format(it.toInt() and 255) }
            address.equals(mac, ignoreCase = true)
        }
    }

    fun snapshot(): WorldSnapshot = router.snapshot()

    fun edit(world: String, operation: Int, first: Long, firstPort: Int, second: Long, secondPort: Int) =
        enqueue {
            val current = router.snapshot()
            require(current.worldId == world) { "世界已重新启动" }
            val target = if (operation == 1) current.modules.find { it.id == first } else null
            if (target?.kind?.external == true) {
                try {
                    when (target.kind) {
                        ModuleKind.INTERFACE -> interfaces.change(target.name, WorldAction.DELETE_INTERFACE, "", "")
                        else -> error("Android网络管理服务未提供删除操作")
                    }
                } finally { discover() }
            } else {
                router.edit(world, operation, first, firstPort, second, secondPort)
                if (operation == 1) {
                    connectionTasks.removeModule(first)
                    stores[first]?.snapshot()?.tasks?.firstOrNull { it.slot == WorldTaskSlot.WPS }?.let {
                        wpsTasks.stop(first, it.id)
                    }
                    stores.remove(first)
                    auditTasks.remove(first)
                }
            }
            if (operation != 4) {
                cardManagers.detachInvalid()
                captures.refresh()
                auditTasks.detachInvalid()
                connectionTasks.detachInvalid()
            }
        }

    fun scanState(world: String, module: Long): WorldScan {
        val moduleState = router.snapshot().modules.firstOrNull { it.id == module }
        val kind = moduleState?.kind
        return when (kind) {
            ModuleKind.SCANNER -> scanControllers.state(world, module)
            ModuleKind.CONNECTION, ModuleKind.AUDIT -> consumerScanState(world, module)
            else -> WorldScan(emptyList(), false)
        }
    }

    fun managedInputStates(world: String, module: Long): List<WorldManagedInputState> {
        val moduleState = router.snapshot().modules.firstOrNull { it.id == module }
        val kind = moduleState?.kind
        val managedInputUuids = flows.inputUuids(world, module, FlowType.MANAGED)
        val managedInputs = managedInputUuids.mapIndexed { index, connectionUuid ->
            val state = flows.managedFlow(world, module, connectionUuid).state.value
            WorldManagedInputState(
                inputId = flows.wireId(world, module, connectionUuid),
                inputIndex = index,
                name = "输入${index + 1}",
                available = state.available,
                link = state.link,
                supportsWps = state.supportsWps,
                localMacSupported = state.supportsLocalMac,
            )
        }
        val diagnostic = "world=$world,module=$module,kind=$kind,recipe=${moduleState?.recipe},status=${moduleState?.status}," +
            "scanInputs=${runCatching { flows.inputUuids(world, module, FlowType.SCAN) }.getOrDefault(emptyList())}," +
            "managedInputs=$managedInputUuids," +
            "managedStates=${managedInputs.map { it.inputId to it.name }}," +
            "wpsInputs=${managedInputs.filter { it.supportsWps }.map { it.inputId }}"
        if (lastWpsDiagnostics.put(module, diagnostic) != diagnostic) {
            Log.d("WorldWpsDiagnostic", "managedInputStates $diagnostic")
        }
        return managedInputs
    }

    fun requestScan(world: String, module: Long): String? = enqueue {
        val result = scanModule(world, module)
        result.message.takeUnless { result.success }
    }

    fun action(world: String, module: Long, action: WorldAction, argument: String, value: String) =
        enqueue {
            val target = router.snapshot().modules.find { it.id == module } ?: error("模块已移除")
            require(router.id == world) { "世界已重新启动" }
            if (action in setOf(WorldAction.CONNECT, WorldAction.CONNECT_SAVED, WorldAction.CONNECT_REPLACE, WorldAction.TEST_CONNECTION)) {
                connectionTasks.start(world, module, WorldConnectionStart(action, ssid = if (action == WorldAction.CONNECT_SAVED) "" else argument, networkId = if (action == WorldAction.CONNECT_SAVED) argument.toInt() else -1,
                    bssid = argument, credential = value))
                return@enqueue
            }
            if (action == WorldAction.WPS_PIN || action == WorldAction.WPS_PBC) {
                error("WPS任务需要完整的独立启动参数")
            }
            val name = target.name
            val operation = when (action) {
                WorldAction.SCAN -> "扫描"
                WorldAction.TEST_CONNECTION, WorldAction.CONNECT, WorldAction.CONNECT_REPLACE, WorldAction.CONNECT_SAVED -> "连接网络"
                WorldAction.DISCONNECT -> "断开连接"
                WorldAction.RECORD -> "开始录制"
                WorldAction.STOP_RECORDING -> "停止录制"
                WorldAction.WPS_PBC, WorldAction.WPS_PIN -> "WPS配对"
                WorldAction.WPS_CANCEL -> "取消配对"
                WorldAction.CREATE_INTERFACE -> "请求创建网卡接口"
                WorldAction.DELETE_INTERFACE -> "请求删除网卡接口"
                WorldAction.INTERFACE_MODE -> "请求更改网卡模式"
                WorldAction.MONITOR_CHANNELS -> "读取监听信道"
                WorldAction.MONITOR_SCAN -> "监听扫描"
                WorldAction.MONITOR_HOP -> "设置自动跳频"
                WorldAction.MONITOR_FREQUENCY -> "设置监听频率"
                WorldAction.CLEAR_CAPTURE -> "清空录制"
                WorldAction.CLEAR_NON_HANDSHAKE -> "清空非握手数据"
                WorldAction.INTERRUPT_CLEAR -> "中断清理"
                WorldAction.LOCK -> "请求分流锁"
                WorldAction.UNLOCK -> "释放分流锁"
                WorldAction.FORGET -> "移除系统配置"
                WorldAction.WPS_CAPTURE_CONTINUOUS -> "更新持续捕获"
                WorldAction.WPS_AUTO_SAVE -> "更新自动保存"
                WorldAction.WPS_INCOMPLETE_PROTOCOL -> "更新完整协议设置"
                WorldAction.WPS_IGNORE_REPEATED -> "更新重复设备设置"
            }
            if (action in setOf(WorldAction.WPS_CAPTURE_CONTINUOUS, WorldAction.WPS_AUTO_SAVE,
                    WorldAction.WPS_INCOMPLETE_PROTOCOL, WorldAction.WPS_IGNORE_REPEATED)) {
                val enabled = value.toBooleanStrictOrNull() ?: error("无效的开关值")
                check(wpsTasks.update(module, action, enabled)) { "当前没有运行中的WPS-PBC任务" }
                return@enqueue
            }
            if (action == WorldAction.WPS_CANCEL) {
                val task = moduleTasks(world, module).tasks.firstOrNull {
                    it.slot == WorldTaskSlot.WPS && it.phase == WorldTaskPhase.RUNNING
                } ?: error("当前没有运行中的WPS任务")
                check(wpsTasks.stop(module, task.id)) { "WPS任务已经结束" }
                return@enqueue
            }
            if (action == WorldAction.DISCONNECT) {
                try {
                    connectionTasks.disconnect(world, module, argument, value.toLongOrNull())
                    log(module, tasks(module).currentId(), "$name：$operation")
                } catch (error: Exception) {
                    log(module, tasks(module).currentId(),
                        "$name：$operation 失败：${error.message ?: error.javaClass.simpleName}")
                    throw error
                }
                return@enqueue
            }
            val slot = when (action) {
                WorldAction.RECORD -> WorldTaskSlot.RECORD
                WorldAction.CLEAR_CAPTURE, WorldAction.CLEAR_NON_HANDSHAKE -> WorldTaskSlot.CLEAR
                else -> null
            }
            if (slot != null && tasks(module).active()) return@enqueue
            if (slot != null) tasks(module).begin(slot, action, operation)
            val actionTaskId = tasks(module).currentId()
            try {
                executeAction(world, module, action, argument, value)
                when (action) {
                    WorldAction.STOP_RECORDING -> tasks(module).update(WorldTaskSlot.RECORD, "已停止录制", WorldTaskPhase.STOPPED)
                    WorldAction.INTERRUPT_CLEAR -> tasks(module).update(WorldTaskSlot.CLEAR, "手动中断清理", WorldTaskPhase.STOPPED)
                    WorldAction.RECORD -> tasks(module).update(WorldTaskSlot.RECORD, "录制中")
                    else -> Unit
                }
                if (action != WorldAction.SCAN && action != WorldAction.MONITOR_SCAN) {
                    log(module, actionTaskId, "$name：$operation")
                }
            } catch (error: Exception) {
                if (slot != null) tasks(module).update(slot, error.message ?: "操作失败", WorldTaskPhase.FAILED)
                if (action != WorldAction.SCAN && action != WorldAction.MONITOR_SCAN) {
                    log(module, actionTaskId, "$name：$operation 失败：${error.message ?: error.javaClass.simpleName}")
                }
                throw error
            }
        }

    private fun executeAction(world: String, module: Long, action: WorldAction, argument: String, value: String) {
        when (action) {
            WorldAction.CREATE_INTERFACE, WorldAction.DELETE_INTERFACE, WorldAction.INTERFACE_MODE -> {
                val name = router.interfaceName(world, module)
                try {
                    interfaces.change(name, action, argument, value) { line ->
                        log(module, tasks(module).currentId(), line)
                    }
                } finally {
                    discover()
                }
            }
            WorldAction.MONITOR_CHANNELS -> captures.initializeChannels(world, module, value)
            WorldAction.MONITOR_SCAN -> captures.scan(world, module)
            WorldAction.MONITOR_HOP -> captures.setHopping(world, module, value, argument != "false")
            WorldAction.MONITOR_FREQUENCY -> captures.setFrequency(world, module, value, argument.toInt())
            WorldAction.CLEAR_CAPTURE, WorldAction.CLEAR_NON_HANDSHAKE, WorldAction.INTERRUPT_CLEAR ->
                captures.clear(world, module, action, argument)
            WorldAction.RECORD -> captures.setRecording(world, module, true)
            WorldAction.STOP_RECORDING -> captures.setRecording(world, module, false)
            WorldAction.LOCK, WorldAction.UNLOCK -> error("分流锁控制已移除")
            WorldAction.FORGET -> error("已保存网络由系统配置接口管理")
            WorldAction.SCAN -> {
                val result = scanModule(world, module)
                check(result.success) { result.message ?: "扫描失败" }
            }
            else -> error("此操作必须通过对应模块任务提交：$action")
        }
    }

    fun captureState(world: String, module: Long) = captures.state(world, module)
    fun captureNonHandshakeBytes(world: String, module: Long) = captures.nonHandshakeBytes(world, module)

    private fun scanModule(world: String, module: Long): FlowCommandResult {
        val kind = router.snapshot().modules.find { it.id == module }?.kind
        require(kind == ModuleKind.SCANNER || kind == ModuleKind.CONNECTION || kind == ModuleKind.AUDIT) {
            "此模块只显示扫描回传"
        }
        return if (kind == ModuleKind.SCANNER) scanControllers.scan(world, module)
        else scanConsumer(world, module)
    }

    private fun scanConsumer(world: String, module: Long): FlowCommandResult {
        val inputs = flows.inputUuids(world, module, FlowType.SCAN)
        if (inputs.isEmpty()) return FlowCommandResult(false, "模块的SCAN输入为空")
        val failures = mutableListOf<String>()
        for ((index, connectionUuid) in inputs.withIndex()) {
            val result = kotlinx.coroutines.runBlocking {
                flows.scanFlow(world, module, connectionUuid).scan()
            }
            if (!result.success) failures += "扫描输入${index + 1}:${result.message ?: "扫描失败"}"
        }
        return if (failures.isEmpty()) FlowCommandResult(true, null)
        else FlowCommandResult(false, failures.joinToString("\n"))
    }

    private fun consumerScanState(world: String, module: Long): WorldScan {
        val states = flows.inputUuids(world, module, FlowType.SCAN).map { connectionUuid ->
            flows.scanFlow(world, module, connectionUuid).state.value
        }
        return WorldScan(
            results = states.flatMap { it.results }
                .groupBy { it.bssid to it.frequency }
                .values
                .map { rows -> rows.maxBy { it.level } },
            scanning = states.any { it.scanning },
        )
    }

    fun captureChanges(world: String, id: Long, session: Long, revision: Long) = captures.changes(world, id, session, revision)

    fun captureRecords(world: String, id: Long, session: Long, ranges: LongArray, filter: String) =
        captures.records(world, id, session, ranges, filter)
    fun search(world: String, id: Long, session: Long, keyword: String, after: Long, through: Long) =
        captures.search(world, id, session, keyword, after, through)
    fun updates(world: String, id: Long, after: Long) = captures.updates(world, id, after)

    fun captureDetail(world: String, id: Long, session: Long, bssid: String, mac: String, record: String, cursor: Long, channel: String) =
        captures.detail(world, id, session, bssid, mac, record, cursor, channel)

    fun exportCaptureRecord(world: String, id: Long, bssid: String, device: String, handshake: String, disconnection: String, subtypes: Array<String>) =
        captures.exportRecord(world, id, bssid, device, handshake, disconnection, subtypes)

    fun exportCapture(world: String, module: Long) = captures.export(world, module)

    private fun prepareAuditStart(world: String, module: Long) {
        require(!tasks(module).active()) { "当前模块已有运行中的任务" }
        check(router.auditReady(world, module)) { "漏洞检测模块未进入AUDIT配方" }
    }

    fun runAuditPasswords(world: String, module: Long,
        request: io.github.bszapp.wifitoolbox.contract.task.TaskStartRequest,
        dictionary: android.os.ParcelFileDescriptor, count: Int): Long = enqueue {
        prepareAuditStart(world, module)
        auditTasks.runPasswords(world, module, request, dictionary, count)
    }

    fun joinAuditPasswords(world: String, module: Long,
        request: io.github.bszapp.wifitoolbox.contract.task.TaskStartRequest, count: Int): Long = enqueue {
        prepareAuditStart(world, module)
        auditTasks.joinPasswords(world, module, request, count)
    }

    fun runAuditPins(world: String, module: Long,
        request: io.github.bszapp.wifitoolbox.contract.task.TaskStartRequest): Long = enqueue {
        prepareAuditStart(world, module)
        auditTasks.runPins(world, module, request)
    }

    fun auditCurrent(world: String, module: Long) = auditTasks.current(world, module)
    fun auditTaskIds(world: String, module: Long, offset: Int) = auditTasks.taskIds(world, module, offset)
    fun auditSnapshot(world: String, module: Long, task: Long) = auditTasks.snapshot(world, module, task)
    fun auditRecords(world: String, module: Long, task: Long, from: Int) = auditTasks.records(world, module, task, from)
    fun auditRange(world: String, module: Long, task: Long) = auditTasks.range(world, module, task)
    fun auditLogs(world: String, module: Long, task: Long, from: Long, to: Long) =
        auditTasks.logs(world, module, task, from, to)
    fun stopAudit(world: String, module: Long, task: Long) = auditTasks.stop(world, module, task)
    fun updateAudit(world: String, module: Long, task: Long,
        update: io.github.bszapp.wifitoolbox.contract.task.TaskUpdateRequest) =
        auditTasks.update(world, module, task, update)

    private fun <T> enqueue(work: () -> T): T {
        val pending = synchronized(lifecycle) {
            check(!closing) { "世界已关闭" }
            commands.submit<T> { work() }
        }
        try { return pending.get() } catch (error: ExecutionException) { throw error.cause ?: error }
    }

    fun close() {
        val pending = synchronized(lifecycle) {
            if (closing) return
            closing = true
            discovery.shutdownNow()
            hardwarePoll.shutdownNow()
            commands.submit {
                connectionTasks.close()
                wpsTasks.close()
                auditTasks.close()
                managedConnections.close()
                analyzer.close()
                stores.clear()
                try { captures.close() } finally {
                    try { cardManagers.close() } finally {
                        flows.close()
                        router.close()
                        systemScanner.close()
                    }
                }
            }.also { commands.shutdown() }
        }
        try { pending.get() } catch (error: ExecutionException) { throw error.cause ?: error }
    }
}
