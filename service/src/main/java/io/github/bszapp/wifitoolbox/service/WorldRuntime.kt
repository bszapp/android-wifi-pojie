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
import io.github.bszapp.wifitoolbox.contract.task.ConnectWifiTaskConfig
import io.github.bszapp.wifitoolbox.service.wifilog.*
import android.os.SystemClock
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
    private val cardManagers = WorldSupplicantPool(router, terminals, ::onManagerEvents, ::onManagerLogs)
    private val wpsTasks = WorldWpsTasks(
        terminals = terminals,
        managers = cardManagers,
        androidApi = androidApi,
        reportError = reportError,
        routeValid = { module, route -> runCatching { router.wpsRoute(router.id, module) == route }.getOrDefault(false) },
        onFinished = { module -> runCatching { router.setLock(router.id, module, false) } },
    )
    private val captures = WorldCapturePool(
        router, terminals, { runCatching { androidApi().getSavedWifiList() }.getOrDefault(emptyList()) }, reportError,
    )
    private data class ConnectionRequest(
        val route: ManagedRoute, val action: WorldAction, val ssid: String, val networkId: Int,
        val config: ConnectWifiTaskConfig?, val temporary: AutoCloseable?, val logBoundary: Long,
        var loggedHandshake: Boolean = false, var handshakeAt: Long? = null,
        val startedAt: Long = SystemClock.elapsedRealtime(), var lastState: String? = null,
        var changedAt: Long = startedAt, var handshakes: Int = 0,
    )

    private val connections = java.util.concurrent.ConcurrentHashMap<Long, ConnectionRequest>()
    private val stores = java.util.concurrent.ConcurrentHashMap<Long, WorldModuleTasks>()
    private val lastWpsDiagnostics = java.util.concurrent.ConcurrentHashMap<Long, String>()
    private fun tasks(module: Long) = stores.computeIfAbsent(module) { WorldModuleTasks { task, line -> log(module, task, line) } }

    private fun onManagerEvents(backend: Long, events: List<WorldSupplicant.Event>) {
        val world = router.snapshot()
        for ((module, request) in connections) {
            if (request.route.endpoint != backend || world.modules.none { it.id == module } ||
                router.connectionRoute(world.worldId, module) != request.route) continue
            for (event in events) {
                tasks(module).append(WorldTaskSlot.CONNECTION, event.text, event.time)
            }
        }
    }

    /** 网卡管理脚本及 wpa_supplicant 的原始日志，经独立日志接口写入所属模块任务。 */
    private fun onManagerLogs(backend: Long, lines: List<WorldSupplicant.LogLine>) {
        if (lines.isEmpty()) return
        val world = router.snapshot()
        for ((module, request) in connections) {
            if (request.route.endpoint != backend || world.modules.none { it.id == module } ||
                router.connectionRoute(world.worldId, module) != request.route) continue
            val store = tasks(module)
            for (line in lines) {
                store.append(WorldTaskSlot.CONNECTION, line.text, line.time)
            }
        }
    }

    private val analyzer = WifiLogAnalyzer(systemLogs)
    private val auditTasks = WorldAuditTasks(
        router = router,
        managers = cardManagers,
        terminals = terminals,
        androidApi = androidApi,
        analyzer = analyzer,
        scanResults = { module -> scanState(router.id, module).results },
        log = log,
        reportError = reportError,
    )
    private val logSubscription = analyzer.subscribeAttempt { observation ->
        synchronized(lifecycle) {
            if (!closing) commands.execute { observeAndroidHandshake(observation) }
        }
    }

    private fun observeAndroidHandshake(observation: WifiLogObservation) {
        val event = observation.event
        val (module, request) = connections.entries.firstOrNull { (_, request) ->
            request.route.isSystem && event.ssid == request.ssid && observation.associationStartId > request.logBoundary
        } ?: return
        if (router.connectionRoute(router.id, module) != request.route) return
        val stage = when (event) {
            is WifiLogEvent.Handshake1Of4 -> {
                if (!request.loggedHandshake) {
                    request.handshakes = 0
                    request.loggedHandshake = true
                }
                request.handshakeAt = request.handshakeAt ?: observation.receivedAtElapsed
                "进入阶段：WPA握手1/4"
            }
            is WifiLogEvent.Handshake2Of4 -> {
                request.loggedHandshake = true
                request.handshakes++
                "进入阶段：WPA握手2/4"
            }
            is WifiLogEvent.Handshake3Of4 -> "进入阶段：WPA握手3/4"
            is WifiLogEvent.Handshake4Of4 -> "进入阶段：WPA握手4/4"
            is WifiLogEvent.AssociationStarted -> "开始关联：" + event.ssid
            is WifiLogEvent.RouterAssociated -> "已与路由器建立连接：" + event.bssid
            is WifiLogEvent.KeyNegotiationCompleted -> {
                finishConnection(module, WorldTaskPhase.SUCCEEDED, "连接成功：密钥协商完成")
                return
            }
            is WifiLogEvent.PasswordError -> {
                if (request.config?.failureFlags?.passwordError == true) {
                    finishConnection(module, WorldTaskPhase.FAILED, "连接失败：密码错误", true)
                    return
                }
                "检测到密码错误"
            }
            is WifiLogEvent.HandshakeFailed, is WifiLogEvent.AssociationRejected -> {
                finishConnection(module, WorldTaskPhase.FAILED,
                    if (event is WifiLogEvent.HandshakeFailed) "WPA四次握手失败" else "接入点拒绝关联", true)
                return
            }
            is WifiLogEvent.Disconnected -> "连接已断开"
        }
        tasks(module).update(WorldTaskSlot.CONNECTION, stage)
        if (request.config?.failureFlags?.handshakeAttemptsExceeded?.let { request.handshakes > it.maxHandshakeAttempts } == true) {
            finishConnection(module, WorldTaskPhase.FAILED, "握手次数超过上限", true)
        }
    }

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
        connections.keys.sorted().takeIf { it.isNotEmpty() }?.joinToString("，") { "网络连接（$it）执行中" },
        wpsTasks.activeModules().takeIf { it.isNotEmpty() }?.joinToString("，") { "WPS任务（$it）执行中" },
        auditTasks.activitySummary(),
    ).takeIf { it.isNotEmpty() }?.joinToString("，")

    private fun finishConnection(module: Long, phase: WorldTaskPhase, stage: String, cancelBackend: Boolean = false) {
        val request = connections.remove(module) ?: return
        val world = router.snapshot()
        val exists = world.modules.any { it.id == module }
        val ownsRoute = exists && router.connectionRoute(world.worldId, module) == request.route
        try {
            if (request.temporary != null) request.temporary.close()
            else if (ownsRoute && cancelBackend) {
                if (request.route.isSystem) check(androidApi().disconnectWifi()) { "系统未接受断开请求" }
                else cardManagers.execute(request.route.endpoint) { it.disconnect() }
            }
            stores[module]?.update(WorldTaskSlot.CONNECTION, stage, phase)
        } catch (error: Exception) {
            stores[module]?.update(WorldTaskSlot.CONNECTION, stage + "，收尾失败：" + error.message, WorldTaskPhase.FAILED)
        } finally {
            if (exists) router.setLock(world.worldId, module, false)
        }
    }

    private fun observeConnections() {
        val world = router.snapshot()
        for ((module, request) in connections.toMap()) {
            if (world.modules.none { it.id == module } || router.connectionRoute(world.worldId, module) != request.route) {
                finishConnection(module, WorldTaskPhase.STOPPED, "连接输入已变更")
                continue
            }
            val now = SystemClock.elapsedRealtime()
            val state = if (request.route.isSystem) systemBackendState(includeResults = false) else cardManagers.state(request.route.endpoint)
            val stage = state?.connectionState
            val previous = request.lastState
            if (stage != null && previous != stage) {
                if (!request.loggedHandshake && stage in setOf("FOUR_WAY_HANDSHAKE", "4WAY_HANDSHAKE")) request.handshakes++
                request.lastState = stage
                request.changedAt = now
                tasks(module).update(WorldTaskSlot.CONNECTION, "连接状态：$stage")
            }
            val flags = request.config?.failureFlags
            val success = stage == "COMPLETED" &&
                (if (request.networkId >= 0) state?.connectedId == request.networkId else state?.connectedName?.removeSurrounding("\"") == request.ssid)
            val failure = when {
                success -> null
                state?.wifiEnabled == false || stage == "INTERFACE_DISABLED" -> "网卡已停用"
                state?.failure != null && (state.failure != "密码错误" || flags?.passwordError != false) -> state.failure
                now - request.startedAt >= (request.config?.timeoutMillis ?: 120_000L) -> "任务超时"
                flags?.handshakeAttemptsExceeded?.let { request.handshakes > it.maxHandshakeAttempts } == true -> "握手次数超过上限"
                (request.handshakeAt != null || stage in setOf("FOUR_WAY_HANDSHAKE", "4WAY_HANDSHAKE", "GROUP_HANDSHAKE")) &&
                    flags?.handshakeTimeout?.let { now - (request.handshakeAt ?: request.changedAt) >= it.handshakeStepTimeoutMillis } == true -> "握手阶段超时"
                else -> null
            }
            if (success) finishConnection(module, WorldTaskPhase.SUCCEEDED, "连接成功")
            else if (failure != null) finishConnection(module, WorldTaskPhase.FAILED, failure, cancelBackend = true)
        }
    }

    fun startConnection(world: String, module: Long, input: WorldConnectionStart) = enqueue { beginConnection(world, module, input) }

    fun startWps(world: String, module: Long, input: WorldWpsStart) = enqueue {
        Log.i("WorldWpsDiagnostic", "startRequested world=$world module=$module action=${input.action} ssid=${input.ssid}")
        val current = router.snapshot()
        Log.d("WorldWpsDiagnostic", "startSnapshot currentWorld=${current.worldId} requestedWorld=$world " +
            runCatching { router.wpsRouteDiagnostic(current.worldId, module) }
                .getOrElse { "routeDiagnosticError=${it.javaClass.simpleName}:${it.message}" })
        require(world == current.worldId) { "世界已重新启动" }
        val targetModule = requireNotNull(current.modules.find { it.id == module }) { "网络连接模块已移除" }
        require(targetModule.kind == ModuleKind.CONNECTION) { "WPS只能由网络连接模块启动" }
        val scanRoutes = router.scanRoutes(world, module)
        Log.d("WorldWpsDiagnostic", "startScanRoute module=$module scanRoutes=$scanRoutes")
        require(scanRoutes.isNotEmpty()) { "网络连接模块的SCAN输入为空" }
        require(input.action == WorldAction.WPS_PIN || input.action == WorldAction.WPS_PBC) { "无效的WPS任务类型" }
        require(!tasks(module).active()) { "当前模块已有运行中的任务" }
        val route = requireNotNull(router.wpsRoute(world, module)) { "网络连接模块未进入CONNECT配方" }
        val providerSupported = wpsTasks.supports(route)
        Log.d("WorldWpsDiagnostic", "startManagedRoute module=$module route=$route " +
            "providerSupported=$providerSupported providers=${wpsTasks.diagnostic(route)} " +
            "source=${route.sourceName} capabilities=${route.capabilities.map { it.name }.sorted()}")
        check(providerSupported) { "当前MANAGED控制后端未提供WPS能力" }
        val localMac = input.localMac.trim()
        if (localMac.isNotEmpty()) {
            require(wpsTasks.supportsLocalMac(route)) { "当前WPS控制后端不支持设置本机MAC" }
            require(localMac.matches(Regex("(?:[0-9a-fA-F]{2}:){5}[0-9a-fA-F]{2}")) &&
                localMac != "00:00:00:00:00:00" && localMac.take(2).toInt(16) and 1 == 0) {
                "本机MAC必须为有效的单播地址"
            }
        }
        val normalized = input.copy(localMac = localMac)
        val target = if (input.action == WorldAction.WPS_PIN) {
            require(input.ssid.toByteArray(Charsets.UTF_8).size in 1..32) { "SSID长度应为1到32字节" }
            require(input.pin.matches(Regex("(?:[0-9]{4}|[0-9]{8})"))) { "PIN应为4位或8位数字" }
            scanState(world, module).results.filter {
                it.ssid == input.ssid && (it.wps != null || it.security.contains("WPS"))
            }.maxByOrNull { if (it.level == 0) Int.MIN_VALUE else it.level }?.bssid
                ?: error("当前SCAN输入没有同名且带WPS广播的接入点")
        } else ""
        connections.filterValues { it.route == route }.keys.toList().forEach {
            finishConnection(it, WorldTaskPhase.STOPPED, "由WPS任务接管控制后端")
        }
        router.setLock(world, module, true)
        try {
            check(router.wpsRoute(world, module) == route) { "模块的MANAGED控制输入已变更" }
            wpsTasks.start(module, route, normalized, target, tasks(module))
            router.actionFailure(module, null)
        } catch (error: Exception) {
            router.setLock(world, module, false)
            throw error
        }
    }

    private fun beginConnection(world: String, module: Long, input: WorldConnectionStart) {
        val current = router.snapshot()
        require(world == current.worldId && current.modules.any { it.id == module && it.kind == ModuleKind.CONNECTION }) { "连接模块已移除" }
        val title = when (input.action) {
            WorldAction.CONNECT_SAVED -> "使用已保存配置连接"
            WorldAction.TEST_CONNECTION -> "测试连通性"
            WorldAction.CONNECT, WorldAction.CONNECT_REPLACE -> "连接网络"
            else -> error("无效的任务类型")
        }
        val store = tasks(module)
        val previousId = store.snapshot().tasks.firstOrNull { it.slot == WorldTaskSlot.CONNECTION }?.id
        try {
            launchConnection(world, module, input, title, store)
        } catch (error: Exception) {
            val latest = store.snapshot().tasks.firstOrNull { it.slot == WorldTaskSlot.CONNECTION }
            if (latest?.id == previousId && latest?.phase != WorldTaskPhase.RUNNING) {
                store.begin(WorldTaskSlot.CONNECTION, input.action, title, input.ssid.ifBlank { input.bssid })
                store.update(WorldTaskSlot.CONNECTION, error.message ?: "任务启动失败", WorldTaskPhase.FAILED)
            }
            throw error
        }
    }

    private fun launchConnection(world: String, module: Long, input: WorldConnectionStart, title: String, store: WorldModuleTasks) {
        val route = requireNotNull(router.connectionRoute(world, module)) { "网络连接模块未进入CONNECT配方" }
        val backend = route.endpoint
        val systemBackend = route.isSystem
        val address = input.localMac.trim()
        if (address.isNotEmpty()) {
            require(!systemBackend) { "此线路没有提供本机MAC设置的网卡管理器" }
            require(cardManagers.validAddress(address)) { "本机MAC必须为有效的单播地址" }
        }
        val savedConfig = if (input.action == WorldAction.CONNECT_SAVED) {
            androidApi().getSavedWifiList().firstOrNull { it.networkId == input.networkId } ?: error("系统已移除此配置")
        } else null
        val ssid = savedConfig?.SSID?.removeSurrounding("\"") ?: input.ssid
        require(savedConfig == null || input.ssid.isEmpty() || input.ssid == ssid) { "系统配置已变更" }
        val savedCredential = if (!systemBackend && savedConfig != null) {
            val key = savedConfig.preSharedKey?.removeSurrounding("\"")
            val modes = savedConfig.allowedKeyManagement
            when {
                modes[android.net.wifi.WifiConfiguration.KeyMgmt.WPA_PSK] -> {
                    require(!key.isNullOrEmpty() && key != "*") { "系统未提供此配置的网络密钥" }
                    key
                }
                modes[android.net.wifi.WifiConfiguration.KeyMgmt.NONE] && savedConfig.wepKeys.orEmpty().all { it == null } -> ""
                else -> error("网卡管理器不支持此配置的认证方式")
            }
        } else null
        val target = listOf(ssid, input.bssid).filter { it.isNotBlank() }.joinToString("，")
        val startedAt = SystemClock.elapsedRealtime()
        if (!systemBackend) cardManagers.flushEvents(backend)
        for ((owner, other) in connections.toMap()) {
            if (owner == module || other.route == route) finishConnection(owner, WorldTaskPhase.STOPPED, "由新的连接任务接管")
        }
        store.begin(WorldTaskSlot.CONNECTION, input.action, title, target)
        var temporary: AutoCloseable? = null
        var expectedId = if (systemBackend) input.networkId else -1
        val hadLock = module in router.snapshot().lockedModules
        try {
            router.setLock(world, module, true)
            check(router.connectionRoute(world, module) == route) { "连接输入已变更" }
            if (address.isNotEmpty()) {
                store.update(WorldTaskSlot.CONNECTION, "设置本机MAC：" + address)
                cardManagers.applyAddress(backend, address)
            }
            val argument = when (input.action) {
                WorldAction.CONNECT_SAVED -> input.networkId.toString()
                else -> input.ssid
            }
            val boundary = if (route.isSystem) analyzer.latestId() else -1L
            if (input.action == WorldAction.TEST_CONNECTION) {
                val handle = if (systemBackend) androidApi().requestTemporaryWifiNetwork(input.ssid, input.credential, input.replaceExisting)
                    else cardManagers.testConnection(backend, input.ssid, input.credential)
                expectedId = handle.networkId
                temporary = handle
            } else if (!systemBackend && (input.action == WorldAction.CONNECT || savedCredential != null)) {
                expectedId = cardManagers.execute(backend) { it.connect(ssid, savedCredential ?: input.credential) }
            } else {
                executeAction(world, module, input.action, argument, input.credential)
            }
            val request = ConnectionRequest(route, input.action, ssid, expectedId, input.config, temporary, boundary,
                startedAt = startedAt)
            connections[module] = request
            store.update(WorldTaskSlot.CONNECTION, "等待网卡回传")
            router.actionFailure(module, null)
        } catch (error: Exception) {
            runCatching { temporary?.close() }
            if (!hadLock) router.setLock(world, module, false)
            store.update(WorldTaskSlot.CONNECTION, error.message ?: "任务启动失败", WorldTaskPhase.FAILED)
            throw error
        }
    }

    fun stopTask(world: String, module: Long, id: Long) = enqueue {
        val task = moduleTasks(world, module).tasks.find { it.id == id && it.phase == WorldTaskPhase.RUNNING }
            ?: return@enqueue
        when (task.slot) {
            WorldTaskSlot.CONNECTION -> finishConnection(module, WorldTaskPhase.STOPPED, "手动停止", true)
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
        systemScanner.setEnabled(true)
        cardManagers.start { enqueue(it) }
        captures.start()
        discovery.scheduleWithFixedDelay({ runCatching { enqueue {
            router.advanceRecipes()
            captures.refresh()
            auditTasks.detachInvalid()
            observeTasks()
        } } }, 0, 250, TimeUnit.MILLISECONDS)
        discovery.scheduleWithFixedDelay({ if (connections.isNotEmpty()) runCatching { enqueue(::observeConnections) } }, 1, 1, TimeUnit.SECONDS)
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
            observeConnections()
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
                    finishConnection(first, WorldTaskPhase.STOPPED, "模块已移除")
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
                observeConnections()
            }
        }

    fun scanState(world: String, module: Long): WorldScan {
        val paths = router.scanRoutes(world, module)
        val sources = paths.distinct().mapNotNull(::backendState)
        val moduleState = router.snapshot().modules.firstOrNull { it.id == module }
        val kind = moduleState?.kind
        val connectionRoute = if (kind == ModuleKind.CONNECTION) router.connectionRouteIfPresent(world, module) else null
        val connection = connectionRoute?.let(::backendState)
        val wpsRoute = if (kind == ModuleKind.CONNECTION) router.wpsRoute(world, module) else null
        val auditRoute = if (kind == ModuleKind.AUDIT) router.auditRoute(world, module) else null
        val managedRoute = wpsRoute ?: auditRoute
        val managedControls = connection?.controls.orEmpty()
        val wpsAdvertised = WorldAction.WPS_PIN in managedControls && WorldAction.WPS_PBC in managedControls
        val wpsProviderSupported = wpsRoute != null && wpsTasks.supports(wpsRoute)
        val auditProviderSupported = auditRoute != null && wpsTasks.supports(auditRoute)
        val wpsSupported = wpsAdvertised && wpsProviderSupported
        val auditSupported = auditProviderSupported
        val managedSupported = wpsSupported || auditSupported
        val controls = if (wpsSupported) managedControls else managedControls - setOf(
            WorldAction.WPS_PIN, WorldAction.WPS_PBC, WorldAction.WPS_CANCEL,
        )
        val sourceName = managedRoute?.takeIf { managedSupported }?.sourceName
        val diagnostic = "world=$world,module=$module,kind=$kind,recipe=${moduleState?.recipe},status=${moduleState?.status}," +
            "scanRoutes=$paths,scanStates=${sources.size},scanResults=${sources.sumOf { it.results.size }}," +
            "connectionRoute=$connectionRoute,wpsRoute=$wpsRoute,auditRoute=$auditRoute," +
            "managedControls=${managedControls.map { it.name }.sorted()},wpsAdvertised=$wpsAdvertised," +
            "wpsProviderSupported=$wpsProviderSupported,auditProviderSupported=$auditProviderSupported," +
            "providers=${managedRoute?.let(wpsTasks::diagnostic)},sourceName=$sourceName," +
            "finalControls=${controls.map { it.name }.sorted()}," +
            "route=${runCatching { router.wpsRouteDiagnostic(world, module) }.getOrElse { "error:${it.javaClass.simpleName}:${it.message}" }}"
        if (lastWpsDiagnostics.put(module, diagnostic) != diagnostic) {
            Log.d("WorldWpsDiagnostic", "scanState $diagnostic")
        }
        return WorldScan(
            results = sources.flatMap { it.results }
                .groupBy { it.bssid to it.frequency }.values.map { rows -> rows.maxBy { it.level } },
            scanning = sources.any { it.scanning },
            connectedName = connection?.connectedName,
            connectedId = connection?.connectedId,
            connectionState = connection?.connectionState,
            controls = controls,
            wifiEnabled = connection?.wifiEnabled,
            pairingState = connection?.pairingState,
            failure = connection?.failure,
            ipv4Address = connection?.ipv4Address,
            link = connection?.link,
            wpsSourceName = sourceName,
            localMacSupported = if (wpsRoute != null && wpsSupported) {
                wpsTasks.supportsLocalMac(wpsRoute)
            } else connection?.localMacSupported == true,
        )
    }

    private fun backendState(route: ManagedRoute): WorldScan? =
        if (route.isSystem) systemBackendState(includeResults = true) else cardManagers.state(route.endpoint)

    private fun systemBackendState(includeResults: Boolean): WorldScan {
        val state = systemState.get()
        val link = if (includeResults) state.connection?.toWorldLinkInfo() else null
        return WorldScan(
            results = if (!includeResults) emptyList() else state.scanResults.map { item ->
                WorldNetwork(item.SSID.orEmpty(), item.BSSID.orEmpty(), item.frequency, item.level, item.capabilities.orEmpty(), item.wpsDeviceInfo(),
                    item.channelWidth, item.centerFreq0, item.centerFreq1)
            },
            scanning = state.isScanning,
            controls = setOf(WorldAction.CONNECT, WorldAction.CONNECT_REPLACE, WorldAction.CONNECT_SAVED,
                WorldAction.DISCONNECT, WorldAction.WIFI_ON, WorldAction.WIFI_OFF),
            wifiEnabled = (state as? WifiState.System)?.data?.let { it is io.github.bszapp.wifitoolbox.contract.wifilist.SystemScanData.Enabled },
            connectedName = state.connection?.ssid,
            connectedId = state.connection?.networkId?.takeIf { it >= 0 },
            connectionState = state.connection?.supplicantState?.name,
            ipv4Address = link?.ipv4,
            link = link,
        )
    }

    fun action(world: String, module: Long, action: WorldAction, argument: String, value: String) =
        enqueue {
            val target = router.snapshot().modules.find { it.id == module } ?: error("模块已移除")
            require(router.id == world) { "世界已重新启动" }
            if (action in setOf(WorldAction.CONNECT, WorldAction.CONNECT_SAVED, WorldAction.CONNECT_REPLACE, WorldAction.TEST_CONNECTION)) {
                beginConnection(world, module, WorldConnectionStart(action, ssid = if (action == WorldAction.CONNECT_SAVED) "" else argument, networkId = if (action == WorldAction.CONNECT_SAVED) argument.toInt() else -1,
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
            val slot = when (action) {
                WorldAction.RECORD -> WorldTaskSlot.RECORD
                WorldAction.CLEAR_CAPTURE, WorldAction.CLEAR_NON_HANDSHAKE -> WorldTaskSlot.CLEAR
                else -> null
            }
            if (action == WorldAction.SCAN) {
                router.scanRoutes(world, module).filterNot { it.isSystem }
                    .map(ManagedRoute::endpoint).distinct().forEach(cardManagers::flushEvents)
            }
            if (slot != null && tasks(module).active()) return@enqueue
            if (slot != null) tasks(module).begin(slot, action, operation)
            val actionTaskId = tasks(module).currentId()
            try {
                executeAction(world, module, action, argument, value)
                when (action) {
                    WorldAction.DISCONNECT -> {
                        val route = router.connectionRoute(world, module)
                        connections.filterValues { it.route == route }.keys.toList()
                            .forEach { finishConnection(it, WorldTaskPhase.STOPPED, operation) }
                    }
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
            WorldAction.RECORD -> {
                router.setLock(world, module, true)
                try {
                    captures.setRecording(world, module, true)
                } catch (error: Exception) {
                    if (!captures.scanning(module)) router.setLock(world, module, false)
                    throw error
                }
            }
            WorldAction.STOP_RECORDING -> {
                try {
                    captures.setRecording(world, module, false)
                } finally {
                    if (!captures.scanning(module)) router.setLock(world, module, false)
                }
            }
            WorldAction.LOCK, WorldAction.UNLOCK -> router.setLock(world, module, action == WorldAction.LOCK, argument.toInt())
            WorldAction.FORGET -> error("已保存网络由系统配置接口管理")
            WorldAction.SCAN -> {
                val kind = router.snapshot().modules.find { it.id == module }?.kind
                require(kind == ModuleKind.SCANNER || kind == ModuleKind.CONNECTION || kind == ModuleKind.AUDIT) { "此模块只显示扫描回传" }
                val sources = router.scanRoutes(world, module)
                check(sources.isNotEmpty()) { "没有可用的扫描输入" }
                var failure: Exception? = null
                sources.forEach { route ->
                    try {
                        if (route.isSystem) systemScanner.startScan(ignoreActive = true)
                        else cardManagers.execute(route.endpoint, WorldSupplicant::scan)
                    } catch (error: Exception) {
                        failure?.addSuppressed(error) ?: run { failure = error }
                    }
                }
                failure?.let { throw it }
            }
            else -> {
                val route = requireNotNull(router.connectionRoute(world, module)) { "网络连接模块未进入CONNECT配方" }
                if (!route.isSystem) {
                    cardManagers.execute(route.endpoint) { manager ->
                        when (action) {
                            WorldAction.DISCONNECT -> manager.disconnect()
                            else -> error("该网卡控制流不提供此系统操作")
                        }
                    }
                    return
                }
                val api = androidApi()
                when (action) {
                    WorldAction.WIFI_ON -> api.setWifiEnabled(true)
                    WorldAction.WIFI_OFF -> api.setWifiEnabled(false)
                    WorldAction.CONNECT, WorldAction.CONNECT_REPLACE -> {
                        require(argument.isNotBlank()) { "网络名称为空" }
                        val savedId = api.getSavedWifiList().firstOrNull {
                            it.SSID == argument || it.SSID == "\"$argument\""
                        }?.networkId
                        check(savedId == null || action == WorldAction.CONNECT_REPLACE) { "系统中已有同名配置，请使用已保存网络或确认覆盖" }
                        val id = if (value.isEmpty()) {
                            api.saveOpenWifiNetwork(argument)
                        } else api.saveWifiNetwork(argument, value)
                        check(id >= 0 && api.connectWifiByNetworkId(id)) { "系统未接受连接" }
                    }
                    WorldAction.CONNECT_SAVED ->
                        check(api.connectWifiByNetworkId(argument.toInt())) { "系统未接受连接" }
                    WorldAction.DISCONNECT ->
                        check(argument.toIntOrNull()?.let { api.disconnectCurrentNetwork(it) } ?: api.disconnectWifi()) { "系统未接受断开请求" }
                    else -> error("无效的连接操作")
                }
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
        val route = requireNotNull(router.auditRoute(world, module)) { "漏洞检测模块未进入AUDIT配方" }
        connections.filterValues { it.route == route }.keys.toList().forEach {
            finishConnection(it, WorldTaskPhase.STOPPED, "由漏洞检测任务接管控制后端")
        }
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
                logSubscription.close()
                connections.values.forEach { runCatching { it.temporary?.close() } }
                connections.clear()
                wpsTasks.close()
                auditTasks.close()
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
