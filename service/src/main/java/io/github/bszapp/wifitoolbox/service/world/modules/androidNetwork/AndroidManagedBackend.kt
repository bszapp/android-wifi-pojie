@file:Suppress("DEPRECATION")

package io.github.bszapp.wifitoolbox.service.world.modules.androidNetwork

import io.github.bszapp.wifitoolbox.contract.world.flow.ManagedConnectionStage
import io.github.bszapp.wifitoolbox.contract.world.flow.WorldNetwork
import io.github.bszapp.wifitoolbox.contract.world.flow.toWorldLinkInfo
import io.github.bszapp.wifitoolbox.contract.wifilist.WifiState
import io.github.bszapp.wifitoolbox.contract.wifilist.connection
import io.github.bszapp.wifitoolbox.contract.wifilist.isScanning
import io.github.bszapp.wifitoolbox.contract.wifilist.scanResults
import io.github.bszapp.wifitoolbox.contract.wifilist.wpsDeviceInfo
import io.github.bszapp.wifitoolbox.service.AndroidApi
import io.github.bszapp.wifitoolbox.service.ManagedFlowBackend
import io.github.bszapp.wifitoolbox.service.TemporaryWifiNetworkRequest
import io.github.bszapp.wifitoolbox.service.wifilog.WifiLogAnalyzer
import io.github.bszapp.wifitoolbox.service.wifilog.WifiLogEvent
import io.github.bszapp.wifitoolbox.service.wifilog.WifiIpLog
import io.github.bszapp.wifitoolbox.service.world.flow.managed.*
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.math.min

/** 单个Android网络管理模块提供的标准MANAGED后端。 */
internal class AndroidManagedBackend(
    private val module: Long,
    private val androidApi: () -> AndroidApi,
    private val analyzer: () -> WifiLogAnalyzer,
    private val systemState: () -> WifiState?,
    private val startSystemScan: () -> Unit,
) : ManagedFlowBackend {
    private val permit = Semaphore(1, true)
    private val worker by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        AndroidManagedConnectionWorker(androidApi(), analyzer())
    }

    override fun accepts(endpoint: Long): Boolean = endpoint == module

    override fun state(endpoint: Long): ManagedState {
        check(accepts(endpoint)) { "MANAGED输入已移除" }
        return systemBackendState(true)
    }

    override fun execute(
        endpoint: Long,
        request: ManagedRequest,
        sink: ManagedEventSink,
    ): ManagedResult {
        check(accepts(endpoint)) { "MANAGED输入已移除" }
        permit.acquire()
        try {
            sink.ensureRunning()
            return when (request) {
                ManagedRequest.ReadState -> ManagedResult.State(systemBackendState(true))
                ManagedRequest.Scan -> {
                    startSystemScan()
                    ManagedResult.State(systemBackendState(true))
                }
                is ManagedRequest.Disconnect -> {
                    val accepted = try {
                        request.connectionId?.let(androidApi()::disconnectCurrentNetwork)
                            ?: androidApi().disconnectWifi()
                    } finally {
                        androidApi().close()
                    }
                    check(accepted) { "系统未接受断开请求" }
                    ManagedResult.Accepted
                }
                is ManagedRequest.Wps -> error("当前MANAGED输入不支持WPS")
                is ManagedRequest.Connect -> if (request.value.handshakeOnly) {
                    executeAuditConnect(request.value, sink)
                } else {
                    executeConnection(request.value, sink)
                }
            }
        } finally {
            permit.release()
        }
    }

    override fun cancelWps(endpoint: Long): Boolean = false

    private fun executeAuditConnect(
        request: ManagedConnectRequest,
        sink: ManagedEventSink,
    ): ManagedResult.Connection {
        var prepared = false
        val result = try {
            worker.performTaskLogic(
                request.ssid,
                request.credential,
                request,
                sink,
            ) { prepared = true }
        } finally {
            if (request.retainConnection) worker.retainConnection()
            else runCatching { worker.cleanConnection(sink) }
        }
        return ManagedResult.Connection(
            outcome = result,
            ssid = request.ssid,
            configurationPrepared = prepared,
            rejectionDescription = worker.rejectionDescription,
        )
    }

    private data class Signal(
        val receivedAt: Long,
        val logId: Long,
        val event: WifiLogEvent? = null,
        val ip: WifiIpLog? = null,
        val rawLine: String = "",
    )

    private fun executeConnection(
        request: ManagedConnectRequest,
        sink: ManagedEventSink,
    ): ManagedResult.Connection {
        val waitForIp = request.mode == ManagedConnectionMode.NEW &&
            request.retainConfiguration && request.retainConnection
        val logs = analyzer()
        val signals = LinkedBlockingQueue<Signal>()
        var submittedAfter = Long.MIN_VALUE
        val subscription = logs.subscribeAttempt { observed ->
            signals.offer(Signal(observed.receivedAtElapsed, observed.associationStartId, observed.event))
        }
        val ipSubscription = if (waitForIp) logs.subscribeIp { ip, record ->
            signals.offer(Signal(record.receivedAtElapsed, record.entry.id, ip = ip, rawLine = record.entry.rawLine))
        } else null
        var temporary: TemporaryWifiNetworkRequest? = null
        var retainTemporary = false
        var networkId = request.savedNetworkId
        var configurationPrepared = request.mode == ManagedConnectionMode.SAVED
        try {
            sink.connectionState(stageState(ManagedConnectionStage.ROUTER_COMMUNICATION))
            sink.userLog("进入阶段：与路由器建立通信")
            sink.ensureRunning()
            when (request.mode) {
                ManagedConnectionMode.SAVED -> {
                    check(networkId >= 0) { "已保存网络缺少networkId" }
                    sink.userLog("开始使用 Android networkId=$networkId 连接 Wi-Fi：${request.ssid}")
                    check(androidApi().connectWifiByNetworkId(networkId)) { "系统未接受已保存网络连接请求" }
                }
                ManagedConnectionMode.NEW -> if (request.retainConfiguration) {
                    networkId = if (request.credential.isEmpty()) {
                        androidApi().saveOpenWifiNetwork(request.ssid)
                    } else {
                        androidApi().saveWifiNetwork(request.ssid, request.credential)
                    }
                    configurationPrepared = true
                    sink.userLog("已保存网络配置：networkId=$networkId，开始连接")
                    if (waitForIp) submittedAfter = logs.latestId()
                    check(androidApi().connectWifiByNetworkId(networkId)) { "系统未接受网络连接请求" }
                } else {
                    temporary = androidApi().requestTemporaryWifiNetwork(
                        request.ssid,
                        request.credential,
                        allowRemoveExisting = false,
                    ).also { handle ->
                        networkId = handle.networkId
                        configurationPrepared = true
                        sink.userLog("已新建临时测试配置，networkId=${handle.networkId}")
                    }
                }
            }
            val deadline = android.os.SystemClock.elapsedRealtime() + request.timeoutMillis
            var handshakeStarted: Long? = null
            var handshakeCount = 0
            var associatedBssid: String? = null
            var systemNetwork: Int? = null
            var connected = false
            var nextCheck = 0L

            fun resetIp() {
                associatedBssid = null
                systemNetwork = null
                connected = false
                nextCheck = 0L
            }

            fun beginIp(bssid: String) {
                handshakeStarted = null
                if (associatedBssid.equals(bssid, ignoreCase = true)) return
                resetIp()
                associatedBssid = bssid
                sink.connectionState(stageState(ManagedConnectionStage.IP_NEGOTIATION))
                sink.userLog("进入阶段：获取IP地址，MAC=$bssid")
            }

            while (true) {
                sink.ensureRunning()
                val handshakeDeadline = handshakeStarted?.let { start ->
                    request.handshakeTimeoutMillis?.let { start + it }
                }
                val nextDeadline = min(deadline, handshakeDeadline ?: deadline)
                val now = android.os.SystemClock.elapsedRealtime()
                if (now >= nextDeadline) {
                    if (associatedBssid != null) {
                        sink.userLog("连接失败：获取IP地址超时")
                        return ManagedResult.Connection(
                            ManagedConnectionOutcome.TIMEOUT, request.ssid, networkId, configurationPrepared,
                            failureType = ManagedConnectionFailureType.DHCP_TIMEOUT,
                            failureReason = "获取IP地址超时",
                        )
                    }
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
                // 系统日志可能先于WifiInfo更新，收到本轮已连接日志后才回读并核对目标。
                if (connected && signals.isEmpty() && now >= nextCheck) {
                    nextCheck = now + 250L
                    val info = androidApi().getConnectionInfo()
                    if (info.networkId == networkId && info.bssid.equals(associatedBssid, ignoreCase = true) &&
                        info.supplicantState == android.net.wifi.SupplicantState.COMPLETED && info.ipAddress != 0
                    ) {
                        sink.connectionState(ManagedConnectionState(
                            ManagedConnectionStateType.SUCCEEDED, ManagedConnectionStage.IP_NEGOTIATION,
                            bssid = associatedBssid, receivedAtElapsed = now,
                        ))
                        sink.userLog("连接成功：SSID=${request.ssid}，IP=${info.toWorldLinkInfo().ipv4}")
                        return ManagedResult.Connection(
                            ManagedConnectionOutcome.SUCCESS, request.ssid, networkId, configurationPrepared,
                        )
                    }
                }
                val signal = signals.poll((nextDeadline - now).coerceIn(1L, 100L), TimeUnit.MILLISECONDS)
                    ?: continue
                if (signal.logId <= submittedAfter) continue
                val ip = signal.ip
                if (ip != null) {
                    if (associatedBssid == null) continue
                    // DHCP日志没有接口编号，只作为协商记录，不能单独证明连接成功。
                    if (ip.network != null) {
                        if (systemNetwork != null && systemNetwork != ip.network) continue
                        systemNetwork = ip.network
                        connected = ip.connected
                    }
                    sink.userLog("IP协商日志：${signal.rawLine}")
                    continue
                }
                val event = signal.event ?: continue
                if (event.ssid != request.ssid) {
                    if (waitForIp) continue
                    if (temporary != null) continue
                    sink.userLog("WPA 原文：${event.rawLine}")
                    sink.userLog("连接失败：收到其他 Wi-Fi 的分析事件，目标=${request.ssid}，实际=${event.ssid}")
                    return ManagedResult.Connection(
                        ManagedConnectionOutcome.ERROR,
                        request.ssid,
                        networkId,
                        configurationPrepared,
                    )
                }
                sink.userLog("WPA 原文：${event.rawLine}")
                when (event) {
                    is WifiLogEvent.AssociationStarted -> if (waitForIp) {
                        resetIp()
                        handshakeStarted = null
                        sink.connectionState(stageState(ManagedConnectionStage.ROUTER_COMMUNICATION))
                    }
                    is WifiLogEvent.RouterAssociated -> {
                        sink.userLog("已与路由器建立连接，MAC=${event.bssid}")
                        if (waitForIp && request.credential.isEmpty()) beginIp(event.bssid)
                    }
                    is WifiLogEvent.Handshake1Of4 -> {
                        if (handshakeStarted == null) handshakeStarted = signal.receivedAt
                        sink.connectionState(stageState(ManagedConnectionStage.WPA_HANDSHAKE_1_OF_4))
                        sink.userLog("进入阶段：WPA 握手 1/4")
                    }
                    is WifiLogEvent.Handshake2Of4 -> {
                        handshakeCount++
                        sink.connectionState(stageState(ManagedConnectionStage.WPA_HANDSHAKE_2_OF_4))
                        sink.userLog("进入阶段：WPA 握手 2/4")
                        sink.userLog("握手次数：$handshakeCount/${request.maxHandshakeAttempts ?: "null"}")
                        if (request.maxHandshakeAttempts?.let { handshakeCount > it } == true) {
                            sink.userLog("连接失败：WPA 握手次数超过最大次数 ${request.maxHandshakeAttempts}")
                            return ManagedResult.Connection(
                                ManagedConnectionOutcome.FAILED,
                                request.ssid,
                                networkId,
                                configurationPrepared,
                            )
                        }
                    }
                    is WifiLogEvent.Handshake3Of4 -> {
                        sink.connectionState(stageState(ManagedConnectionStage.WPA_HANDSHAKE_3_OF_4))
                        sink.userLog("进入阶段：WPA 握手 3/4")
                    }
                    is WifiLogEvent.Handshake4Of4 -> {
                        sink.connectionState(stageState(ManagedConnectionStage.WPA_HANDSHAKE_4_OF_4))
                        sink.userLog("进入阶段：WPA 握手 4/4")
                    }
                    is WifiLogEvent.KeyNegotiationCompleted -> {
                        if (waitForIp) {
                            beginIp(event.bssid)
                            continue
                        }
                        sink.connectionState(ManagedConnectionState(
                            ManagedConnectionStateType.SUCCEEDED,
                            ManagedConnectionStage.WPA_HANDSHAKE_4_OF_4,
                            4,
                            event.bssid,
                            receivedAtElapsed = android.os.SystemClock.elapsedRealtime(),
                        ))
                        sink.userLog("连接成功：密钥协商完成，MAC=${event.bssid}，SSID=${request.ssid}")
                        if (!request.retainConnection) sink.userLog("测试连通性成功，立即断开临时网络")
                        if (temporary != null && request.retainConnection) {
                            sink.userLog("连接成功：保留当前临时连接，不保存为长期系统配置")
                            retainTemporary = true
                        }
                        return ManagedResult.Connection(
                            ManagedConnectionOutcome.SUCCESS,
                            request.ssid,
                            networkId,
                            configurationPrepared,
                        )
                    }
                    is WifiLogEvent.PasswordError -> if (request.passwordError) {
                        sink.userLog("连接失败：密码错误")
                        return ManagedResult.Connection(
                            ManagedConnectionOutcome.FAILED,
                            request.ssid,
                            networkId,
                            configurationPrepared,
                        )
                    } else sink.userLog("检测到密码错误，当前配置未将其设为终止条件")
                    is WifiLogEvent.HandshakeFailed -> {
                        sink.userLog("连接失败：WPA 四次握手失败")
                        return ManagedResult.Connection(
                            ManagedConnectionOutcome.FAILED,
                            request.ssid,
                            networkId,
                            configurationPrepared,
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
                    is WifiLogEvent.Disconnected -> {
                        if (waitForIp) resetIp()
                        sink.userLog(
                            "连接过程中发生断开" +
                                event.bssid?.let { "，MAC=$it" }.orEmpty() +
                                event.reason?.let { "，原因=$it" }.orEmpty(),
                        )
                    }
                }
            }
        } finally {
            ipSubscription?.close()
            subscription.close()
            temporary?.takeUnless { retainTemporary }?.let { handle ->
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

    private fun stageState(stage: ManagedConnectionStage): ManagedConnectionState {
        val step = when (stage) {
            ManagedConnectionStage.WPA_HANDSHAKE_1_OF_4 -> 1
            ManagedConnectionStage.WPA_HANDSHAKE_2_OF_4 -> 2
            ManagedConnectionStage.WPA_HANDSHAKE_3_OF_4 -> 3
            ManagedConnectionStage.WPA_HANDSHAKE_4_OF_4 -> 4
            else -> null
        }
        return ManagedConnectionState(
            if (stage == ManagedConnectionStage.ROUTER_COMMUNICATION) ManagedConnectionStateType.ASSOCIATION_STARTED
            else ManagedConnectionStateType.HANDSHAKE,
            stage,
            step,
            receivedAtElapsed = android.os.SystemClock.elapsedRealtime(),
        )
    }

    private fun systemBackendState(includeResults: Boolean): ManagedState {
        val state = systemState() as? WifiState.System
        val available = state?.data is
            io.github.bszapp.wifitoolbox.contract.wifilist.SystemScanData.Enabled
        return ManagedState(
            available = available,
            scanResults = if (!available || !includeResults) emptyList() else {
                state.scanResults.map { item ->
                    WorldNetwork(
                        item.SSID.orEmpty(),
                        item.BSSID.orEmpty(),
                        item.frequency,
                        item.level,
                        item.capabilities.orEmpty(),
                        item.wpsDeviceInfo(),
                        item.channelWidth,
                        item.centerFreq0,
                        item.centerFreq1,
                    )
                }
            },
            scanning = available && state.isScanning,
            link = if (available && includeResults) state.connection?.toWorldLinkInfo() else null,
            supportsWps = false,
            supportsLocalMac = false,
        )
    }
}
