package io.github.bszapp.wifitoolbox.ui.world.modules.capture

import io.github.bszapp.wifitoolbox.contract.world.modules.capture.MonitorHandshakeTestOutcome

/**
 * 握手校验请求的纯 UI 状态。
 * 只记录监听模块一次握手校验的界面结果。
 */
data class MonitorHandshakeTestUiState(
    val requestId: String? = null,
    val outcome: MonitorHandshakeTestOutcome? = null,
)
