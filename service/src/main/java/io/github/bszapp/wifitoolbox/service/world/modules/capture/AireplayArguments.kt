package io.github.bszapp.wifitoolbox.service.world.modules.capture

import io.github.bszapp.wifitoolbox.contract.world.modules.capture.CaptureDeauthMode
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.CaptureDeauthRequest

/**
 * aireplay-ng的参数校验与构造。
 *
 * 解除认证只传目标接入点、可选客户端、次数和原因代码。ESSID仅在界面展示，
 * 不作为解除认证参数；-D跳过会无限等待目标信标的接入点探测，频率已由模块
 * 的监听输入提前设置。注入测试只传-9与网卡名。
 */
internal object AireplayArguments {
    val MAC = Regex("(?:[0-9a-fA-F]{2}:){5}[0-9a-fA-F]{2}")
    val SafeInterface = Regex("[A-Za-z0-9_.-]{1,15}")

    fun validate(request: CaptureDeauthRequest) {
        require(request.monitorInputId.isNotBlank()) { "请选择监听网卡" }
        require(request.frequencyMhz in 2412..2484 || request.frequencyMhz in 5180..5900) {
            "监听频率应在2412至2484兆赫或5180至5900兆赫之间"
        }
        require(request.ssid.toByteArray(Charsets.UTF_8).size <= 32) { "SSID长度不能超过32字节" }
        require(request.ssid.none { it == '\n' || it == '\r' || it == '\u0000' }) { "SSID包含不可用字符" }
        when (request.mode) {
            CaptureDeauthMode.DEAUTH -> {
                val bssid = request.bssid ?: throw IllegalArgumentException("解除认证必须指定接入点BSSID")
                require(isUnicastMac(bssid)) { "接入点BSSID必须为单播MAC地址" }
                request.clientMac?.let { mac ->
                    require(isUnicastMac(mac)) { "客户端MAC地址必须为单播MAC地址" }
                }
                require(request.count == 0 || request.count in 1..100) { "解除认证次数应为0或1至100" }
                require(request.reasonCode in 0..254) { "原因代码应在0至254之间" }
            }
            CaptureDeauthMode.INJECTION_TEST -> {
                require(request.count == 0 && request.reasonCode == 0) { "注入测试不接受解除认证参数" }
            }
        }
    }

    fun build(request: CaptureDeauthRequest, interfaceName: String): List<String> {
        validate(request)
        require(SafeInterface.matches(interfaceName)) { "监听网卡名称无效" }
        val args = mutableListOf<String>()
        when (request.mode) {
            CaptureDeauthMode.DEAUTH -> {
                args += listOf("-0", request.count.toString(), "-D", "-a", request.bssid!!.lowercase())
                request.clientMac?.let { args += listOf("-c", it.lowercase()) }
                args += listOf("--deauth-rc", request.reasonCode.toString())
            }
            CaptureDeauthMode.INJECTION_TEST -> args += "-9"
        }
        args += interfaceName
        return args
    }

    fun isUnicastMac(value: String): Boolean =
        MAC.matches(value) && value != "ff:ff:ff:ff:ff:ff" && value.substringBefore(':').toInt(16) and 1 == 0

    fun confirmsInjection(line: String) = line.contains("Injection is working", ignoreCase = true)
}
