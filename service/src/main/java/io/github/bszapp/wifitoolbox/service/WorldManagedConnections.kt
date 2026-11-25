package io.github.bszapp.wifitoolbox.service

import io.github.bszapp.wifitoolbox.contract.task.ConnectWifiStage
import io.github.bszapp.wifitoolbox.contract.task.TaskProgress
import io.github.bszapp.wifitoolbox.contract.task.WpsHandshakeProgress
import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import io.github.bszapp.wifitoolbox.contract.world.WorldNetwork
import io.github.bszapp.wifitoolbox.contract.world.WorldScan
import io.github.bszapp.wifitoolbox.contract.world.toWorldLinkInfo
import io.github.bszapp.wifitoolbox.contract.wifilist.WifiState
import io.github.bszapp.wifitoolbox.contract.wifilist.connection
import io.github.bszapp.wifitoolbox.contract.wifilist.isScanning
import io.github.bszapp.wifitoolbox.contract.wifilist.scanResults
import io.github.bszapp.wifitoolbox.contract.wifilist.wpsDeviceInfo
import io.github.bszapp.wifitoolbox.service.task.old.ConnectionAttemptResult
import io.github.bszapp.wifitoolbox.service.task.old.PskSecurityAuditConnectWorker
import io.github.bszapp.wifitoolbox.service.wifilog.WifiLogAnalyzer
import io.github.bszapp.wifitoolbox.service.wifilog.WifiLogEvent
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.math.min

/** MANAGED线路的统一运行时；调用模块只能提交通用请求并接收通用事件。 */
internal class WorldManagedConnections(
    private val router: WorldRouter,
    private val managers: WorldSupplicantPool,
    private val androidApi: () -> AndroidApi,
    private val analyzer: WifiLogAnalyzer,
    private val systemState: () -> WifiState?,
    private val startSystemScan: () -> Unit,
    dispatch: (() -> Unit) -> Unit,
) : AutoCloseable {
    private val systemPermit = Semaphore(1, true)
    private val systemWorker by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        PskSecurityAuditConnectWorker(androidApi(), analyzer)
    }

    fun capabilities(route: ManagedRoute): ManagedCapabilities {
        check(router.validManagedRoute(route)) { "MANAGED输入已移除" }
        return if (router.systemManagedEndpoint(route.endpoint)) {
            ManagedCapabilities(false, false, true, true)
        } else {
            ManagedCapabilities(route.supportsWps, true, false, false)
        }
    }

    fun state(route: ManagedRoute, includeResults: Boolean = true): WorldScan? {
        check(router.validManagedRoute(route)) { "MANAGED输入已移除" }
        return if (router.systemManagedEndpoint(route.endpoint)) systemBackendState(includeResults)
        else managers.state(route.endpoint)
    }

    fun scan(route: ManagedRoute) {
        execute(route, ManagedRequest.Scan, silentSink)
    }

    fun validLocalMac(address: String): Boolean = managers.validAddress(address)

    fun execute(route: ManagedRoute, request: ManagedRequest, sink: ManagedEventSink): ManagedResult {
        check(router.validManagedRoute(route)) { "MANAGED输入已移除" }
        return if (router.systemManagedEndpoint(route.endpoint)) executeSystem(request, sink)
        else managers.execute(route.endpoint, request, sink)
    }

    fun wpsProvider(): WorldWpsProvider = object : WorldWpsProvider {
        override fun supports(route: ManagedRoute) = runCatching { capabilities(route).supportsWps }.getOrDefault(false)

        override fun supportsLocalMac(route: ManagedRoute) =
            runCatching { capabilities(route).supportsLocalMac }.getOrDefault(false)

        override fun open(
            route: ManagedRoute,
            sink: WorldWpsSink,
            onProgress: (WpsHandshakeProgress) -> Unit,
        ): WorldWpsSession = object : WorldWpsSession {
            override fun start() = Unit

            override fun run(request: WorldWpsRequest, restartRequested: () -> Boolean): WorldWpsResult {
                val result = execute(route, ManagedRequest.Wps(ManagedWpsRequest(
                    mode = if (request.mode == WorldWpsMode.PIN) ManagedWpsMode.PIN else ManagedWpsMode.PBC,
                    targetMac = request.targetMac,
                    pin = request.pin,
                    localMac = request.localMac,
                    completeProtocol = request.completeProtocol,
                    excludeMacs = request.excludeMacs,
                )), object : ManagedEventSink {
                    override fun ensureRunning() {
                        sink.ensureRunning()
                        if (restartRequested()) throw WpsSettingsChangedException()
                    }
                    override fun userLog(text: String, time: Long) = sink.log(text)
                    override fun wpsProgress(value: WpsHandshakeProgress) = onProgress(value)
                }) as ManagedResult.Wps
                return WorldWpsResult(
                    result.network, result.success, result.firstHalfValid, result.maxMMessage,
                    result.failure?.let { WorldWpsFailure(it.code, it.detail, it.maxMMessage) },
                    result.handshake, result.status, result.timedOut,
                )
            }

            override fun cancel(): Boolean = managers.cancelWps(route.endpoint)

            override fun close() = Unit
        }
    }

    private fun executeSystem(request: ManagedRequest, sink: ManagedEventSink): ManagedResult {
        systemPermit.acquire()
        try {
            sink.ensureRunning()
            return when (request) {
                ManagedRequest.ReadState -> ManagedResult.State(systemBackendState(true))
                ManagedRequest.Scan -> {
                    startSystemScan()
                    ManagedResult.State(systemBackendState(true))
                }
                is ManagedRequest.WifiPower -> {
                    androidApi().setWifiEnabled(request.enabled)
                    ManagedResult.Accepted
                }
                is ManagedRequest.Disconnect -> {
                    val accepted = request.connectionId?.let(androidApi()::disconnectCurrentNetwork)
                        ?: androidApi().disconnectWifi()
                    check(accepted) { "系统未接受断开请求" }
                    ManagedResult.Accepted
                }
                is ManagedRequest.StoreCredential -> {
                    if (request.credential.isEmpty()) androidApi().saveOpenWifiNetwork(request.ssid)
                    else androidApi().saveWifiNetwork(request.ssid, request.credential)
                    ManagedResult.Accepted
                }
                is ManagedRequest.Forget -> {
                    androidApi().forgetPskSecurityAuditNetwork(request.ssid)
                    ManagedResult.Accepted
                }
                is ManagedRequest.Wps -> error("当前MANAGED输入不支持WPS")
                is ManagedRequest.Connect -> if (request.value.handshakeOnly) {
                    executeSystemAuditConnect(request.value, sink)
                } else {
                    executeSystemConnection(request.value, sink)
                }
            }
        } finally {
            systemPermit.release()
        }
    }

    private fun executeSystemAuditConnect(request: ManagedConnectRequest, sink: ManagedEventSink): ManagedResult.Connection {
        var prepared = false
        val adapter = object : ManagedCardSessionSink {
            override val connectionConfig = null
            override fun ensureRunning() = sink.ensureRunning()
            override fun userLog(text: String) = sink.userLog(text)
            override fun protocolLog(text: String) = sink.userLog(text)
            override fun attemptError(text: String) = sink.userLog(text)
            override fun progress(value: TaskProgress) {
                val stage = (value as? TaskProgress.ConnectWifi)?.stage ?: return
                sink.connectionState(stageState(stage))
            }
        }
        val result = try {
            systemWorker.performTaskLogic(
                request.ssid, request.credential,
                io.github.bszapp.wifitoolbox.contract.task.ConnectWifiTaskConfig(
                    timeoutMillis = request.timeoutMillis,
                    failureFlags = io.github.bszapp.wifitoolbox.contract.task.ConnectWifiFailureFlags(
                        passwordError = request.passwordError,
                        handshakeTimeout = request.handshakeTimeoutMillis?.let {
                            io.github.bszapp.wifitoolbox.contract.task.HandshakeTimeoutFlag(it)
                        },
                        handshakeAttemptsExceeded = request.maxHandshakeAttempts?.let {
                            io.github.bszapp.wifitoolbox.contract.task.HandshakeAttemptsExceededFlag(it)
                        },
                    ),
                ),
                adapter,
            ) { prepared = true }
        } finally {
            if (request.retainConnection) systemWorker.retainConnection()
            else runCatching { systemWorker.cleanConnection(adapter) }
        }
        return ManagedResult.Connection(
            outcome = result.toManagedOutcome(),
            ssid = request.ssid,
            configurationPrepared = prepared,
            rejectionDescription = systemWorker.rejectionDescription,
        )
    }

    private fun executeSystemConnection(
        request: ManagedConnectRequest,
        sink: ManagedEventSink,
    ): ManagedResult.Connection {
        val signals = LinkedBlockingQueue<Pair<WifiLogEvent, Long>>()
        val subscription = analyzer.subscribe { event ->
            signals.offer(event to android.os.SystemClock.elapsedRealtime())
        }
        var temporary: TemporaryWifiNetworkRequest? = null
        var networkId = request.savedNetworkId
        var configurationPrepared = request.mode == ManagedConnectionMode.SAVED
        try {
            sink.connectionState(stageState(ConnectWifiStage.ROUTER_COMMUNICATION))
            sink.userLog("进入阶段：与路由器建立通信")
            sink.ensureRunning()
            when (request.mode) {
                ManagedConnectionMode.SAVED -> {
                    check(networkId >= 0) { "已保存网络缺少networkId" }
                    sink.userLog("开始使用 Android networkId=${networkId} 连接 Wi-Fi：${request.ssid}")
                    check(androidApi().connectWifiByNetworkId(networkId)) { "系统未接受已保存网络连接请求" }
                }
                ManagedConnectionMode.NEW -> if (request.retainConfiguration) {
                    networkId = if (request.credential.isEmpty()) androidApi().saveOpenWifiNetwork(request.ssid)
                    else androidApi().saveWifiNetwork(request.ssid, request.credential)
                    configurationPrepared = true
                    sink.userLog("已保存网络配置：networkId=$networkId，开始连接")
                    check(androidApi().connectWifiByNetworkId(networkId)) { "系统未接受网络连接请求" }
                } else {
                    temporary = androidApi().requestTemporaryWifiNetwork(
                        request.ssid,
                        request.credential,
                        allowRemoveExisting = request.replaceExisting,
                    ).also { handle ->
                        networkId = handle.networkId
                        configurationPrepared = true
                        sink.userLog(if (handle.removedExistingConfiguration) {
                            "已删除原 Wi-Fi 配置并新建测试配置，networkId=${handle.networkId}"
                        } else {
                            "未找到原 Wi-Fi 配置，已新建测试配置，networkId=${handle.networkId}"
                        })
                    }
                }
            }
            val started = android.os.SystemClock.elapsedRealtime()
            val deadline = started + request.timeoutMillis
            var handshakeStarted: Long? = null
            var handshakeCount = 0
            while (true) {
                sink.ensureRunning()
                val handshakeDeadline = handshakeStarted?.let { start ->
                    request.handshakeTimeoutMillis?.let { start + it }
                }
                val nextDeadline = min(deadline, handshakeDeadline ?: deadline)
                val now = android.os.SystemClock.elapsedRealtime()
                if (now >= nextDeadline) {
                    return ManagedResult.Connection(
                        outcome = if (handshakeDeadline != null && handshakeDeadline <= deadline) {
                            sink.userLog("连接失败：WPA 握手超时 ${request.handshakeTimeoutMillis}ms")
                            ManagedConnectionOutcome.FAILED
                        } else {
                            sink.userLog("连接失败：任务总超时 ${request.timeoutMillis}ms")
                            ManagedConnectionOutcome.TIMEOUT
                        },
                        ssid = request.ssid,
                        connectionId = networkId,
                        configurationPrepared = configurationPrepared,
                    )
                }
                val signal = signals.poll((nextDeadline - now).coerceIn(1L, 100L), TimeUnit.MILLISECONDS)
                    ?: continue
                val event = signal.first
                if (event.ssid != request.ssid) {
                    if (temporary != null) continue
                    sink.userLog("WPA 原文：${event.rawLine}")
                    sink.userLog("连接失败：收到其他 Wi-Fi 的分析事件，目标=${request.ssid}，实际=${event.ssid}")
                    return ManagedResult.Connection(
                        ManagedConnectionOutcome.ERROR, request.ssid, networkId, configurationPrepared,
                    )
                }
                sink.userLog("WPA 原文：${event.rawLine}")
                when (event) {
                    is WifiLogEvent.AssociationStarted -> Unit
                    is WifiLogEvent.RouterAssociated -> sink.userLog("已与路由器建立连接，MAC=${event.bssid}")
                    is WifiLogEvent.Handshake1Of4 -> {
                        if (handshakeStarted == null) handshakeStarted = signal.second
                        sink.connectionState(stageState(ConnectWifiStage.WPA_HANDSHAKE_1_OF_4))
                        sink.userLog("进入阶段：WPA 握手 1/4")
                    }
                    is WifiLogEvent.Handshake2Of4 -> {
                        handshakeCount++
                        sink.connectionState(stageState(ConnectWifiStage.WPA_HANDSHAKE_2_OF_4))
                        sink.userLog("进入阶段：WPA 握手 2/4")
                        sink.userLog("握手次数：$handshakeCount/${request.maxHandshakeAttempts ?: "null"}")
                        if (request.maxHandshakeAttempts?.let { handshakeCount > it } == true) {
                            sink.userLog("连接失败：WPA 握手次数超过最大次数 ${request.maxHandshakeAttempts}")
                            return ManagedResult.Connection(
                                ManagedConnectionOutcome.FAILED, request.ssid, networkId, configurationPrepared,
                            )
                        }
                    }
                    is WifiLogEvent.Handshake3Of4 -> {
                        sink.connectionState(stageState(ConnectWifiStage.WPA_HANDSHAKE_3_OF_4))
                        sink.userLog("进入阶段：WPA 握手 3/4")
                    }
                    is WifiLogEvent.Handshake4Of4 -> {
                        sink.connectionState(stageState(ConnectWifiStage.WPA_HANDSHAKE_4_OF_4))
                        sink.userLog("进入阶段：WPA 握手 4/4")
                    }
                    is WifiLogEvent.KeyNegotiationCompleted -> {
                        sink.connectionState(ManagedConnectionState(
                            ManagedConnectionStateType.SUCCEEDED,
                            ConnectWifiStage.WPA_HANDSHAKE_4_OF_4,
                            4,
                            event.bssid,
                            receivedAtElapsed = android.os.SystemClock.elapsedRealtime(),
                        ))
                        sink.userLog("连接成功：密钥协商完成，MAC=${event.bssid}，SSID=${request.ssid}")
                        if (!request.retainConnection) sink.userLog("测试连通性成功，立即断开临时网络")
                        return ManagedResult.Connection(
                            ManagedConnectionOutcome.SUCCESS, request.ssid, networkId, configurationPrepared,
                        )
                    }
                    is WifiLogEvent.PasswordError -> if (request.passwordError) {
                        sink.userLog("连接失败：密码错误")
                        return ManagedResult.Connection(
                            ManagedConnectionOutcome.FAILED, request.ssid, networkId, configurationPrepared,
                        )
                    } else sink.userLog("检测到密码错误，当前配置未将其设为终止条件")
                    is WifiLogEvent.HandshakeFailed -> {
                        sink.userLog("连接失败：WPA 四次握手失败")
                        return ManagedResult.Connection(
                            ManagedConnectionOutcome.FAILED, request.ssid, networkId, configurationPrepared,
                        )
                    }
                    is WifiLogEvent.AssociationRejected -> {
                        val reason = event.reason?.let { "，原因=$it" }.orEmpty()
                        sink.userLog("连接失败：路由器拒绝接入$reason")
                        return ManagedResult.Connection(
                            ManagedConnectionOutcome.REJECTED,
                            request.ssid,
                            networkId,
                            configurationPrepared,
                            event.reason,
                        )
                    }
                    is WifiLogEvent.Disconnected -> sink.userLog(
                        "连接过程中发生断开" +
                            event.bssid?.let { "，MAC=$it" }.orEmpty() +
                            event.reason?.let { "，原因=$it" }.orEmpty(),
                    )
                }
            }
        } finally {
            subscription.close()
            temporary?.let { handle ->
                try {
                    handle.close()
                    sink.userLog("已断开测试连接并删除测试配置")
                } catch (error: Throwable) {
                    sink.userLog("清理测试连接配置失败：${error.message ?: error.javaClass.name}")
                    throw error
                }
            }
        }
    }

    private fun stageState(stage: ConnectWifiStage): ManagedConnectionState {
        val step = when (stage) {
            ConnectWifiStage.WPA_HANDSHAKE_1_OF_4 -> 1
            ConnectWifiStage.WPA_HANDSHAKE_2_OF_4 -> 2
            ConnectWifiStage.WPA_HANDSHAKE_3_OF_4 -> 3
            ConnectWifiStage.WPA_HANDSHAKE_4_OF_4 -> 4
            else -> null
        }
        return ManagedConnectionState(
            if (step == null) ManagedConnectionStateType.ASSOCIATION_STARTED else ManagedConnectionStateType.HANDSHAKE,
            stage, step, receivedAtElapsed = android.os.SystemClock.elapsedRealtime(),
        )
    }

    private fun systemBackendState(includeResults: Boolean): WorldScan {
        val state = systemState()
        val link = if (includeResults) state?.connection?.toWorldLinkInfo() else null
        return WorldScan(
            results = if (!includeResults) emptyList() else state?.scanResults.orEmpty().map { item ->
                WorldNetwork(
                    item.SSID.orEmpty(), item.BSSID.orEmpty(), item.frequency, item.level,
                    item.capabilities.orEmpty(), item.wpsDeviceInfo(), item.channelWidth, item.centerFreq0, item.centerFreq1,
                )
            },
            scanning = state?.isScanning == true,
            controls = setOf(
                WorldAction.CONNECT, WorldAction.CONNECT_REPLACE, WorldAction.CONNECT_SAVED,
                WorldAction.DISCONNECT, WorldAction.WIFI_ON, WorldAction.WIFI_OFF,
            ),
            wifiEnabled = (state as? WifiState.System)?.data?.let {
                it is io.github.bszapp.wifitoolbox.contract.wifilist.SystemScanData.Enabled
            },
            connectedName = state?.connection?.ssid,
            connectedId = state?.connection?.networkId?.takeIf { it >= 0 },
            connectionState = state?.connection?.supplicantState?.name,
            ipv4Address = link?.ipv4,
            link = link,
        )
    }

    private val silentSink = object : ManagedEventSink {
        override fun ensureRunning() = Unit
        override fun userLog(text: String, time: Long) = Unit
    }

    override fun close() = Unit
}

private fun ConnectionAttemptResult.toManagedOutcome() = when (this) {
    ConnectionAttemptResult.SUCCESS -> ManagedConnectionOutcome.SUCCESS
    ConnectionAttemptResult.FAILED -> ManagedConnectionOutcome.FAILED
    ConnectionAttemptResult.TIMEOUT -> ManagedConnectionOutcome.TIMEOUT
    ConnectionAttemptResult.REJECTED -> ManagedConnectionOutcome.REJECTED
    ConnectionAttemptResult.ERROR -> ManagedConnectionOutcome.ERROR
}
