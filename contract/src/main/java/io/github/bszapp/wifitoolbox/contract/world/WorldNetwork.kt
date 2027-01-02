package io.github.bszapp.wifitoolbox.contract.world

import android.os.Parcelable
import io.github.bszapp.wifitoolbox.contract.world.modules.*
import kotlinx.parcelize.Parcelize
import java.net.InetAddress
import java.math.BigInteger
import kotlin.math.abs

/** 只接受数字地址，不触发DNS查询。网关使用网段中最后一个可用地址，首个供给从1开始。 */
class NetworkPrefix(value: String, val bits: Int) {
    private val host = value.substringBefore('/')
    val length = value.substringAfter('/', "").toIntOrNull() ?: error("网段需要前缀长度")
    private val base: BigInteger
    init {
        require(length in 1..(bits - 2) && host.matches(Regex("[0-9a-fA-F:.]+"))) { "网段前缀无效" }
        if (bits == 32) require(host.split('.').size == 4 && host.all { it.isDigit() || it == '.' })
        else require(':' in host)
        val bytes = InetAddress.getByName(host).address
        require(bytes.size * 8 == bits)
        base = BigInteger(1, bytes)
        require(base.shiftRight(bits - length).shiftLeft(bits - length) == base) { "请填写网段起始地址" }
    }
    private val span get() = BigInteger.ONE.shiftLeft(bits - length)
    val capacity get() = (span - BigInteger.valueOf(if (bits == 32) 3L else 2L))
        .min(BigInteger.valueOf(Int.MAX_VALUE.toLong())).toInt()
    fun accepts(ip: InetAddress): Boolean {
        if (ip.address.size * 8 != bits) return false
        val offset = BigInteger(1, ip.address) - base
        return offset.signum() > 0 && offset < span - BigInteger.valueOf(if (bits == 32) 1 else 0)
    }
    fun last(): InetAddress = fromNumber(base + span - BigInteger.valueOf(if (bits == 32) 2 else 1))
    private fun fromNumber(number: BigInteger): InetAddress {
        val data = number.toByteArray()
        val bytes = ByteArray(bits / 8)
        data.copyInto(bytes, maxOf(0, bytes.size - data.size), maxOf(0, data.size - bytes.size))
        return InetAddress.getByAddress(bytes)
    }
    fun address(index: Int): String {
        require(index in 1..capacity)
        return requireNotNull(fromNumber(base + BigInteger.valueOf(index.toLong())).hostAddress)
    }
}

@Parcelize
data class NetworkSegment(val ipv4: String, val ipv6: String, val enabled: Boolean = true) : WorldConfiguration {
    init {
        NetworkPrefix(ipv4, 32)
        NetworkPrefix(ipv6, 128)
    }
}

const val DEFAULT_NETWORK_ACCESS_INTERFACE = "tun1"

fun validateNetworkInterfaceName(name: String): String {
    val trimmed = name.trim()
    require(trimmed.length in 1..15) { "接口名长度应为1至15个字符" }
    require(trimmed != "." && trimmed != "..") { "接口名无效" }
    require(trimmed.matches(Regex("[a-zA-Z0-9._-]+"))) { "接口名仅支持字母、数字、点、下划线和连字符" }
    return trimmed
}

/** 网络接入器配置：默认创建tun1，可自定义接口名并在启动和改名时检查重名。 */
@Parcelize
data class NetworkAccessConfig(
    val interfaceName: String = DEFAULT_NETWORK_ACCESS_INTERFACE,
) : WorldConfiguration {
    init {
        require(validateNetworkInterfaceName(interfaceName) == interfaceName) { "接口名无效" }
    }
}

/** 网络导出器配置：外连套接字先降权到目标UID，使其受该UID的VPN与网络策略管辖。 */
@Parcelize
data class NetworkConverterConfig(
    val ipv4: String,
    val ipv6: String,
    val enabled: Boolean = true,
    val uid: Int = 2000,
) : WorldConfiguration {
    init {
        NetworkPrefix(ipv4, 32)
        NetworkPrefix(ipv6, 128)
        require(uid >= 1000) { "目标UID不能是root或保留UID" }
    }
}

fun numericAddress(text: String): InetAddress {
    require(if (':' in text) text.matches(Regex("[0-9a-fA-F:.]+"))
        else text.split('.').let { parts -> parts.size == 4 && parts.all {
            it.length in 1..3 && it.all { c -> c in '0'..'9' } && it.toInt() <= 255
        } }) { "IP地址无效" }
    return try { InetAddress.getByName(text) } catch (_: Exception) { error("IP地址无效") }
}

@Parcelize
data class PortForward(val protocol: String, val external: Int, val destination: String, val internalPort: Int) : Parcelable {
    init {
        require(protocol == "TCP" || protocol == "UDP") { "转发协议无效" }
        require(external in 1..65535 && internalPort in 1..65535) { "端口范围为1至65535" }
        numericAddress(destination)
    }
}

enum class HotspotBand(val title: String, val channels: List<Int>) {
    BAND_24("2.4GHz", (1..13).toList()),
    BAND_5("5GHz", (36..64 step 4).toList() + (100..144 step 4).toList() + (149..177 step 4).toList())
}

enum class HotspotAuth(val title: String) {
    OPEN("开放式"), WPA("WPA"), WPA2("WPA2"), WPA3("WPA3"),
    WPA_WPA2("WPA/WPA2"), WPA2_WPA3("WPA2/WPA3"), WPA_WPA2_WPA3("WPA/WPA2/WPA3")
}

fun validRouterMac(mac: String) = mac.matches(Regex("(?i)([0-9a-f]{2}:){5}[0-9a-f]{2}")) &&
    mac != "00:00:00:00:00:00" && mac.take(2).toInt(16) and 1 == 0

@Parcelize
data class RouterAccess(
    val whitelist: Boolean = false,
    val allowed: List<String> = emptyList(),
    val blocked: List<String> = emptyList(),
    val names: List<String> = emptyList(),
) : Parcelable {
    init {
        require((allowed + blocked).all(::validRouterMac)) { "请输入有效的单播MAC地址" }
        require(names.all { it.isNotBlank() && it.length <= 255 && it.none(Char::isISOControl) }) { "设备名称无效" }
    }
}

@Parcelize
data class WirelessAccessPoint(
    val input: String,
    val segment: NetworkSegment = NetworkSegment("192.168.50.0/24", "fd50::/64", false),
    val ssid: String = "WiFiToolbox",
    val passphrase: String = "",
    val band: HotspotBand = HotspotBand.BAND_24,
    val channel: Int = 6,
    val auth: HotspotAuth = HotspotAuth.WPA2,
    val mac: String = "",
    val wps: Boolean = false,
    val pin: String = "",
    val wpsLockDisabled: Boolean = false,
    val wpsRandomDefect: Boolean = false,
) : Parcelable {
    init {
        require(mac.isEmpty() || validRouterMac(mac)) { "请输入有效的单播MAC地址" }
        if (wpsLockDisabled || wpsRandomDefect) require(wps) { "WPS模拟选项需要开启WPS配网" }
        if (wps) {
            require(auth.name.split('_').contains("WPA2")) { "WPS需要包含WPA2的认证方式" }
            if (pin.isNotEmpty()) {
                require(pin.matches(Regex("[0-9]{8}")) && pin.indices.sumOf { i ->
                    pin[i].digitToInt() * (if (i % 2 == 0) 3 else 1)
                } % 10 == 0) { "请输入校验正确的8位WPS PIN" }
            }
        }
        require(input.matches(Regex("[A-Za-z0-9_.-]{1,15}"))) { "网卡流名称无效" }
        require(channel in band.channels) { "${input}的信道不属于所选频段" }
        require(ssid.toByteArray().size in 1..32 && ssid.none { it.isISOControl() }) { "热点名称长度应为1至32字节" }
        if (auth != HotspotAuth.OPEN && segment.enabled) {
            require(passphrase.length in 8..63 && passphrase.all { it.code in 32..126 }) {
                "${input}的热点口令需要8至63个可打印ASCII字符"
            }
        }
    }
}

@Parcelize
data class HotspotConfig(
    val outputs: List<NetworkSegment> = List(3) { NetworkSegment("10.10.${it+1}.0/24", "fd10:${it+1}::/64", it == 0) },
    val accessPoints: List<WirelessAccessPoint> = emptyList(),
    val fixed: Boolean = false,
    val requestedV4: String = "",
    val requestedV6: String = "",
    val forwards: List<PortForward> = emptyList(),
    val access: RouterAccess = RouterAccess(),
) : WorldConfiguration {
    init {
        require(outputs.size == 3)
        require(accessPoints.distinctBy { it.input }.size == accessPoints.size) { "网卡流重复" }
        if (fixed) {
            require(requestedV4.isNotEmpty() || requestedV6.isNotEmpty()) { "请填写固定IP" }
            if (requestedV4.isNotEmpty()) require(numericAddress(requestedV4).address.size == 4) { "IPv4地址无效" }
            if (requestedV6.isNotEmpty()) require(numericAddress(requestedV6).address.size == 16) { "IPv6地址无效" }
        }
        require(forwards.distinctBy { Triple(it.protocol, it.external, numericAddress(it.destination).address.size) }.size == forwards.size) { "转发端口重复" }
        for (rule in forwards) {
            val ip = numericAddress(rule.destination)
            require((outputs + accessPoints.map { it.segment }).any { segment ->
                if (ip.address.size == 4) NetworkPrefix(segment.ipv4, 32).accepts(ip)
                else NetworkPrefix(segment.ipv6, 128).accepts(ip)
            }) { "转发目标不在下游网段" }
        }
    }
}

fun validatePipeSpace(modules: List<WorldModuleAddition>, belts: Collection<WorldCell>,
                      pipes: Collection<WorldCell>, core: WorldCorePlacement?) {
    val cells = pipes.toHashSet()
    require(cells.size == pipes.size) { "管线重复" }
    val nodes = modules.filter { it.kind.isPipeNode || it.kind == JunctionModule.kind || it.kind == LogisticsBridgeModule.kind }
    val occupied = mutableSetOf<WorldCell>()
    val beltsAt = belts.toHashSet()
    for (node in nodes) {
        val cell = WorldCell(node.x, node.y)
        require(occupied.add(cell)) { "桥和分汇流器不能重叠" }
        require(if (node.kind.isPipeNode) cell !in cells else cell !in beltsAt) { "桥和分汇流器需替换同层线路" }
    }
    val hubs = nodes.filter { it.kind.isPipeNode }.mapTo(hashSetOf()) { WorldCell(it.x, it.y) }
    val blocked = cells + hubs
    if (core != null) require(blocked.none { abs(it.x.toLong()-core.x) <= 4 && abs(it.y.toLong()-core.y) <= 4 }) { "管线不能穿过协议核心" }
    for (m in modules) {
        if (m.kind.isPipeNode) continue
        val map = worldModuleContract(m.kind).map
        if (map.singleCell) {
            require(WorldCell(m.x, m.y) !in hubs) { "管道节点不能与设备重叠" }
            continue
        }
        val box = map.bounds(m.x, m.y, m.turns)
        for (x in box.left..box.right) for (y in box.top..box.bottom)
            require(WorldCell(x, y) !in blocked) { "管线不能穿过多格设备" }
    }
}
