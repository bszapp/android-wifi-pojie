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
    private val cardManagers = WorldSupplicantPool(router, terminals) { androidApi().getDeviceName() }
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
    private val scanControllers = WorldScanControllers(router, managedConnections)
    private val monitorConnections = WorldMonitorConnections(router, cardManagers)
    private val wpsTasks = WorldWpsTasks(
        androidApi = androidApi,
        reportError = reportError,
        routeValid = { module, inputId, route ->
            runCatching { router.connectionInput(router.id, module, inputId)?.route == route }.getOrDefault(false)
        },
        providers = listOf(managedConnections.wpsProvider()),
    )
    private val captures = WorldCapturePool(
        router, monitorConnections, terminals,
        { runCatching { androidApi().getSavedWifiList() }.getOrDefault(emptyList()) }, reportError,
    )
    private val stores = java.util.concurrent.ConcurrentHashMap<Long, WorldModuleTasks>()
    private val lastWpsDiagnostics = java.util.concurrent.ConcurrentHashMap<Long, String>()
    private fun tasks(module: Long) = stores.computeIfAbsent(module) { WorldModuleTasks { task, line -> log(module, task, line) } }
    private val connectionTasks = WorldConnectionTasks(router, managedConnections, ::tasks)

    private val auditTasks = WorldAuditTasks(
        router = router,
        managedConnections = managedConnections,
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
        Log.d("WorldWpsDiagnostic", "startSnapshot currentWorld=${current.worldId} requestedWorld=$world " +
            runCatching { router.wpsRouteDiagnostic(current.worldId, module) }
                .getOrElse { "routeDiagnosticError=${it.javaClass.simpleName}:${it.message}" })
        require(world == current.worldId) { "世界已重新启动" }
        val targetModule = requireNotNull(current.modules.find { it.id == module }) { "网络连接模块已移除" }
        require(targetModule.kind == ModuleKind.CONNECTION) { "WPS只能由网络连接模块启动" }
        val scanInputs = router.scanInputs(world, module)
        Log.d("WorldWpsDiagnostic", "startScanInput module=$module scanInputs=$scanInputs")
        require(scanInputs.isNotEmpty()) { "网络连接模块的SCAN输入为空" }
        require(input.action == WorldAction.WPS_PIN || input.action == WorldAction.WPS_PBC) { "无效的WPS任务类型" }
        require(!tasks(module).active()) { "当前模块已有运行中的任务" }
        val managedInput = router.connectionInput(world, module, input.managedInputId)
            ?: error("所选MANAGED输入已移除")
        val route = managedInput.route
        val advertised = backendState(route)?.controls.orEmpty()
        check(WorldAction.WPS_PIN in advertised && WorldAction.WPS_PBC in advertised) {
            "所选MANAGED输入未提供WPS控制"
        }
        val providerSupported = wpsTasks.supports(route)
        Log.d("WorldWpsDiagnostic", "startManagedRoute module=$module route=$route " +
            "providerSupported=$providerSupported providers=${wpsTasks.diagnostic(route)}")
        check(providerSupported) { "当前MANAGED控制后端未提供WPS能力" }
        check(router.connectionInput(world, module, managedInput.wire)?.route == route) {
            "模块的MANAGED控制输入已变更"
        }
        wpsTasks.start(
            module,
            route,
            input.copy(managedInputId = managedInput.wire),
            scanControllers.stateForConsumer(world, module).results,
            tasks(module),
        )
        router.actionFailure(module, null)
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
        val scan = when (kind) {
            ModuleKind.SCANNER -> scanControllers.state(world, module)
            ModuleKind.CONNECTION, ModuleKind.AUDIT -> scanControllers.stateForConsumer(world, module)
            else -> WorldScan(emptyList(), false, null, null)
        }
        val connectionInputs = if (kind == ModuleKind.CONNECTION) router.connectionInputs(world, module) else emptyList()
        val managedInputs = connectionInputs.map { input ->
            val state = backendState(input.route)
            val advertised = state?.controls.orEmpty()
            val wpsAdvertised = WorldAction.WPS_PIN in advertised && WorldAction.WPS_PBC in advertised
            val wpsSupported = wpsAdvertised && wpsTasks.supports(input.route)
            val controls = if (wpsSupported) advertised else advertised - setOf(
                WorldAction.WPS_PIN, WorldAction.WPS_PBC, WorldAction.WPS_CANCEL,
            )
            WorldManagedInputState(
                inputId = input.wire,
                inputIndex = input.index,
                name = input.route.name,
                available = state != null,
                connectedName = state?.connectedName,
                connectedId = state?.connectedId,
                connectionState = state?.connectionState,
                controls = controls,
                wifiEnabled = state?.wifiEnabled,
                pairingState = state?.pairingState,
                failure = state?.failure,
                ipv4Address = state?.ipv4Address,
                link = state?.link,
                supportsWps = wpsSupported,
                localMacSupported = if (wpsSupported) wpsTasks.supportsLocalMac(input.route)
                    else state?.localMacSupported == true,
            )
        }
        val connection = managedInputs.firstOrNull { !it.connectedName.isNullOrBlank() }
            ?: managedInputs.firstOrNull { it.available }
        val auditInputs = if (kind == ModuleKind.AUDIT) router.auditInputs(world, module) else emptyList()
        val auditManagedSources = auditInputs.map { it.route.name }.distinct().sorted()
        val controls = managedInputs.flatMapTo(linkedSetOf()) { it.controls }
        val wpsInput = managedInputs.firstOrNull { it.supportsWps }
        val diagnostic = "world=$world,module=$module,kind=$kind,recipe=${moduleState?.recipe},status=${moduleState?.status}," +
            "scanInputs=${router.scanInputs(world, module)},scanResults=${scan.results.size}," +
            "connectionInputs=$connectionInputs,auditInputs=$auditInputs," +
            "managedStates=${managedInputs.map { it.inputId to it.name }}," +
            "wpsInputs=${managedInputs.filter { it.supportsWps }.map { it.inputId }}," +
            "finalControls=${controls.map { it.name }.sorted()}," +
            "route=${runCatching { router.wpsRouteDiagnostic(world, module) }.getOrElse { "error:${it.javaClass.simpleName}:${it.message}" }}"
        if (lastWpsDiagnostics.put(module, diagnostic) != diagnostic) {
            Log.d("WorldWpsDiagnostic", "scanState $diagnostic")
        }
        return WorldScan(
            results = scan.results,
            scanning = scan.scanning,
            connectedName = connection?.connectedName,
            connectedId = connection?.connectedId,
            connectionState = connection?.connectionState,
            controls = controls,
            wifiEnabled = managedInputs.firstOrNull { it.wifiEnabled != null }?.wifiEnabled,
            pairingState = connection?.pairingState,
            failure = connection?.failure,
            ipv4Address = connection?.ipv4Address,
            link = connection?.link,
            wpsInputName = wpsInput?.name,
            localMacSupported = managedInputs.any { it.localMacSupported },
            managedInputs = managedInputs,
            auditManagedSources = auditManagedSources,
        )
    }

    private fun backendState(route: ManagedRoute): WorldScan? = managedConnections.state(route)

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
                WorldAction.WIFI_ON -> "开启WiFi"
                WorldAction.WIFI_OFF -> "关闭WiFi"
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
                router.actionFailure(module, null)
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
                    router.actionFailure(module, null)
                } catch (error: Exception) {
                    if (target.recipe != null && error !is IllegalArgumentException && !target.kind.external) {
                        router.actionFailure(module, "$operation：${error.message ?: error.javaClass.simpleName}")
                    }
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
                router.actionFailure(module, null)
            } catch (error: Exception) {
                if (slot != null) tasks(module).update(slot, error.message ?: "操作失败", WorldTaskPhase.FAILED)
                if (target.recipe != null && error !is IllegalArgumentException && !target.kind.external) {
                    router.actionFailure(module, "$operation：${error.message ?: error.javaClass.simpleName}")
                }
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
            WorldAction.MONITOR_CHANNELS, WorldAction.MONITOR_SCAN, WorldAction.MONITOR_HOP, WorldAction.MONITOR_FREQUENCY ->
                captures.monitorCommand(world, module, action, argument, value)
            WorldAction.CLEAR_CAPTURE, WorldAction.CLEAR_NON_HANDSHAKE, WorldAction.INTERRUPT_CLEAR ->
                captures.clear(world, module, action, argument)
            WorldAction.RECORD -> captures.setRecording(world, module, true)
            WorldAction.STOP_RECORDING -> captures.setRecording(world, module, false)
            WorldAction.LOCK, WorldAction.UNLOCK -> error("分流锁控制已移除")
            WorldAction.FORGET -> error("已保存网络由系统配置接口管理")
            WorldAction.SCAN -> {
                val kind = router.snapshot().modules.find { it.id == module }?.kind
                require(kind == ModuleKind.SCANNER || kind == ModuleKind.CONNECTION || kind == ModuleKind.AUDIT) { "此模块只显示扫描回传" }
                if (kind == ModuleKind.SCANNER) scanControllers.scan(world, module)
                else scanControllers.scanFromConsumer(world, module)
            }
            else -> {
                val input = router.connectionInputs(world, module).firstOrNull { candidate ->
                    action in backendState(candidate.route)?.controls.orEmpty()
                } ?: error("没有支持此操作的MANAGED输入")
                val request = when (action) {
                    WorldAction.WIFI_ON -> ManagedRequest.WifiPower(true)
                    WorldAction.WIFI_OFF -> ManagedRequest.WifiPower(false)
                    else -> error("此操作必须通过对应模块任务提交：$action")
                }
                managedConnections.execute(input.route, request, object : ManagedEventSink {
                    override fun ensureRunning() = Unit
                    override fun userLog(text: String, time: Long) = log(module, tasks(module).currentId(), text)
                })
            }
        }
    }

    fun captureState(world: String, module: Long) = captures.state(world, module)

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
                        router.close()
                        systemScanner.close()
                    }
                }
            }.also { commands.shutdown() }
        }
        try { pending.get() } catch (error: ExecutionException) { throw error.cause ?: error }
    }
}
