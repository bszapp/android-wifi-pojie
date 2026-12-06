package io.github.bszapp.wifitoolbox.service.world.modules.securityAudit

import io.github.bszapp.wifitoolbox.contract.world.flow.WpsCapturedNetwork
import io.github.bszapp.wifitoolbox.service.AndroidApi

internal fun saveCapturedWpsNetwork(
    network: WpsCapturedNetwork,
    context: ManagedConnectionSink,
    androidApi: AndroidApi,
    onSavedWifiNetworksChanged: () -> Unit,
    onError: (String, Throwable) -> Unit,
) {
    runCatching { androidApi.saveWifiNetwork(network.ssid, network.password) }
        .onSuccess { networkId ->
            context.log("已保存到Android：networkId=$networkId，自动加入=false")
            onSavedWifiNetworksChanged()
        }
        .onFailure { error ->
            context.log("自动保存失败：${error.message ?: error.javaClass.name}")
            onError("自动保存WPS捕获网络", error)
        }
}
