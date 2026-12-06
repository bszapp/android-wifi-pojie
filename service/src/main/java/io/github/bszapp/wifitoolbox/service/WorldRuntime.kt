package io.github.bszapp.wifitoolbox.service

import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import io.github.bszapp.wifitoolbox.contract.world.flow.WorldNetwork
import io.github.bszapp.wifitoolbox.contract.world.flow.WorldScan
import io.github.bszapp.wifitoolbox.contract.world.flow.WorldManagedInputState
import io.github.bszapp.wifitoolbox.contract.world.WorldSnapshot
import io.github.bszapp.wifitoolbox.contract.wifilist.WifiState
import io.github.bszapp.wifitoolbox.contract.wifilist.connection
import io.github.bszapp.wifitoolbox.contract.wifilist.isScanning
import io.github.bszapp.wifitoolbox.contract.wifilist.scanResults
import io.github.bszapp.wifitoolbox.contract.wifilist.wpsDeviceInfo
import io.github.bszapp.wifitoolbox.contract.world.ModuleKind
import io.github.bszapp.wifitoolbox.contract.world.*
import io.github.bszapp.wifitoolbox.service.wifilog.*
import io.github.bszapp.wifitoolbox.service.world.modules.cardManager.WorldManagedConnections
import io.github.bszapp.wifitoolbox.service.world.modules.cardManager.WorldMonitorBackend
import io.github.bszapp.wifitoolbox.service.world.modules.cardManager.WorldSupplicantPool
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
    private val terminals: TerminalManager,
    private val reportError: (String, Throwable) -> Unit,
    private val taskLogCollector: WorldActivityLog,
) {
    private val commands = Executors.newSingleThreadExecutor()
    private val discovery = Executors.newSingleThreadScheduledExecutor()
    private val hardwarePoll = Executors.newSingleThreadScheduledExecutor()
    private val observationSequence = java.util.concurrent.atomic.AtomicLong()
    private var lastObservation = 0L
    private val started = AtomicBoolean()
    private val lifecycle = Any()
    private var closing = false
    internal val router = WorldRouter()
    internal val flows = WorldFlowManager(router)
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
    private val monitorBackend = WorldMonitorBackend(router, cardManagers)
    init {
        flows.attachManagedBackend(managedConnections)
        flows.attachMonitorBackend(monitorBackend)
    }
    private val lastWpsDiagnostics = java.util.concurrent.ConcurrentHashMap<Long, String>()
    private val moduleServices = io.github.bszapp.wifitoolbox.service.world.modules.worldServiceModules
        .associate { definition -> definition.contract.kind to definition.instance(this) }

    private fun moduleService(kind: ModuleKind) =
        requireNotNull(moduleServices[kind]) { "未注册的模块类型：${kind.id}" }

    internal fun <T : io.github.bszapp.wifitoolbox.service.world.modules.WorldServiceModule> moduleService(
        world: String,
        module: Long,
        type: Class<T>,
    ): T {
        val snapshot = router.snapshot()
        require(snapshot.worldId == world) { "世界已重新启动" }
        val target = requireNotNull(snapshot.modules.find { it.id == module }) { "模块已移除" }
        val service = moduleService(target.kind)
        require(type.isInstance(service)) { "模块服务类型不匹配" }
        return requireNotNull(type.cast(service))
    }

    internal fun terminalManager(): TerminalManager = terminals
    internal fun androidService(): AndroidApi = androidApi()
    internal fun wifiLogAnalyzer(): WifiLogAnalyzer = analyzer
    internal fun savedWifiConfigurations() =
        runCatching { androidApi().getSavedWifiList() }.getOrDefault(emptyList())
    internal fun report(operation: String, error: Throwable) = reportError(operation, error)
    internal fun taskLogs(module: Long): ModuleTaskLogs = taskLogCollector.scope(module)

    fun activitySummary(): String? = (
        moduleServices.values.mapNotNull { it.activitySummary() }
    ).takeIf { it.isNotEmpty() }?.joinToString("，")
    fun request(
        world: String,
        module: Long,
        request: android.os.Parcelable,
        attachment: android.os.ParcelFileDescriptor?,
    ): android.os.ParcelFileDescriptor = enqueue {
        val target = router.snapshot().modules.find { it.id == module } ?: error("模块已移除")
        require(router.id == world) { "世界已重新启动" }
        requireNotNull(moduleService(target.kind)
            .request(this, world, module, request, attachment)) { "当前模块不支持此请求" }
    }

    fun setContainerAvailable(available: Boolean) = enqueue {
        moduleServices.values.forEach { it.setContainerAvailable(available) }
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
        moduleServices.values.forEach { it.start() }
        discovery.scheduleWithFixedDelay({ runCatching { enqueue {
            router.advanceRecipes()
            flows.refresh()
            moduleServices.values.forEach { it.refresh() }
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
            moduleServices.values.forEach { it.detachInvalid() }
        }
    }

    internal fun discover() { readInterfaces()?.let(::publishInterfaces) }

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
                    check(moduleService(target.kind)
                        .deleteExternal(this, target.name)) { "此系统模块未提供删除操作" }
                } finally { discover() }
            } else {
                router.edit(world, operation, first, firstPort, second, secondPort)
                if (operation == 1) {
                    target?.let {
                        moduleServices[it.kind]?.removed(this, first)
                    }
                }
            }
            if (operation != 4) {
                cardManagers.detachInvalid()
                moduleServices.values.forEach { it.detachInvalid() }
            }
        }

    fun scanState(world: String, module: Long): WorldScan {
        val target = router.snapshot().modules.firstOrNull { it.id == module }
            ?: return WorldScan(emptyList(), false)
        return moduleService(target.kind)
            .scanState(this, world, module) ?: WorldScan(emptyList(), false)
    }

    fun managedInputStates(world: String, module: Long): List<WorldManagedInputState> {
        val moduleState = router.snapshot().modules.firstOrNull { it.id == module }
        val kind = moduleState?.kind
        val managedInputUuids = flows.inputUuids(world, module, FlowType.MANAGED)
        val managedInputs = managedInputUuids.mapIndexed { index, connectionUuid ->
            val flow = flows.managedFlow(world, module, connectionUuid)
            val state = flow.state.value
            WorldManagedInputState(
                inputId = flows.wireId(world, module, connectionUuid),
                inputIndex = index,
                name = flow.upstreamName,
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
        val target = router.snapshot().modules.find { it.id == module } ?: error("模块已移除")
        val result = moduleService(target.kind)
            .scan(this, world, module) ?: error("此模块不提供扫描")
        result.message.takeUnless { result.success }
    }

    fun action(world: String, module: Long, action: WorldAction, argument: String, value: String) =
        enqueue {
            val target = router.snapshot().modules.find { it.id == module } ?: error("模块已移除")
            require(router.id == world) { "世界已重新启动" }
            val service = moduleService(target.kind)
            require(action in service.contract.actions) { "当前模块不支持操作：${action.id}" }
            val operation = requireNotNull(service.actionLabel(action)) {
                "当前模块未实现操作：${action.id}"
            }
            try {
                check(service.action(this, world, module, action, argument, value)) {
                    "当前模块未实现操作：${action.id}"
                }
                if (service.logsAction(action)) {
                    taskLogCollector.append(module, 0L, "${target.name}：$operation")
                }
            } catch (error: Exception) {
                if (service.logsAction(action)) {
                    taskLogCollector.append(module, 0L,
                        "${target.name}：$operation 失败：${error.message ?: error.javaClass.simpleName}")
                }
                throw error
            }
        }

    internal fun scanConsumer(world: String, module: Long): FlowCommandResult {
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

    internal fun consumerScanState(world: String, module: Long): WorldScan {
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

    internal fun record(module: Long, task: Long, line: String) =
        taskLogCollector.append(module, task, line)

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
                managedConnections.close()
                analyzer.close()
                moduleServices.values.forEach { it.close() }
                try { cardManagers.close() } finally {
                    flows.close()
                    router.close()
                    systemScanner.close()
                }
            }.also { commands.shutdown() }
        }
        try { pending.get() } catch (error: ExecutionException) { throw error.cause ?: error }
    }
}
