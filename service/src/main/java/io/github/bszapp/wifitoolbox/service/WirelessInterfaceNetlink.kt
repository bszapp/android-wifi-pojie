package io.github.bszapp.wifitoolbox.service

import android.system.Os
import android.system.OsConstants
import android.system.StructTimeval
import io.github.bszapp.wifitoolbox.contract.wifilist.WifiMode
import io.github.bszapp.wifitoolbox.contract.world.modules.networkInterface.PhysicalInterface
import java.net.NetworkInterface
import java.io.File
import java.net.SocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** 直接请求 nl80211 GET_INTERFACE；不依赖容器、iw 输出或 Android Wi-Fi 开关。 */
internal object WirelessInterfaceNetlink {
    fun readMode(): WifiMode {
        val index = NetworkInterface.getByName("wlan0")?.index ?: error("wlan0 不存在")
        return if (readInterfaceType(index) == 6) WifiMode.MONITOR else WifiMode.NORMAL
    }

    /** P2P 接口即使被厂商驱动标为 managed，也不计作普通连接网卡。 */
    fun managedInterfaceNames(): List<String> =
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().mapNotNull { device ->
            val name = device.name
            if (name.startsWith("p2p") || !File("/sys/class/net/$name/phy80211").exists()) null
            else if (readInterfaceType(device.index) == 2) name else null
        }.sorted()

    data class RadioInterface(
        val phy: String?,
        val mode: Int,
        val directAccess: Boolean = true,
        val index: Int = 0,
        val frequency: Int? = null,
        val mac: String? = null,
    )

    fun radioStatus(name: String) = interfaceIndex(name)?.let { runCatching { readRadio(it) }.getOrNull() }

    fun worldInterfaces(): Map<String, RadioInterface> =
        systemInterfaceNames().mapNotNull { name ->
            val directory = File("/sys/class/net/$name")
            val link = File(directory, "phy80211")
            val wireless = File(directory, "wireless")
            val index = interfaceIndex(name)
            val radio = index?.let { runCatching { readRadio(it) }.getOrNull() }
            if (radio != null) return@mapNotNull name to radio
            if (!link.exists() && !wireless.exists() && !name.startsWith("wlan")) return@mapNotNull null
            val phy = runCatching { link.canonicalFile.name }.getOrNull()?.takeUnless { it == link.name }
            // 保留实际观察到的接口。无法读取模式时，依赖该模式的配方不会匹配。
            name to RadioInterface(phy, 0, directAccess = false, index = index ?: 0)
        }.toMap()

    private fun interfaceIndex(name: String): Int? =
        runCatching { NetworkInterface.getByName(name)?.index }.getOrNull()?.takeIf { it > 0 }
            ?: runCatching { File("/sys/class/net/$name/ifindex").readText().trim().toInt() }.getOrNull()

    fun physicalRadios(): List<String> = File("/sys/class/ieee80211").list().orEmpty()
        .filter { it.matches(Regex("phy[0-9]+")) }.sorted()

    // 没有关联到网络时operstate也可能为down。编辑器的开关只反映管理标志IFF_UP。
    fun interfaceStatus(): List<PhysicalInterface> = worldInterfaces().map { (name, radio) ->
        val flags = runCatching { File("/sys/class/net/$name/flags").readText().trim().removePrefix("0x").toInt(16) }.getOrNull()
        val mode = when (radio.mode) {
            1 -> "IBSS"
            2 -> "managed"
            3 -> "AP"
            4 -> "AP VLAN"
            5 -> "WDS"
            6 -> "monitor"
            7 -> "mesh"
            8 -> "P2P Client"
            9 -> "P2P GO"
            10 -> "P2P Device"
            11 -> "OCB"
            12 -> "NAN"
            else -> "未知"
        }
        PhysicalInterface(name, radio.index, radio.phy, mode, flags?.let { it and 1 != 0 })
    }

    private fun systemInterfaceNames(): List<String> = buildSet {
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().forEach { add(it.name) }
        File("/sys/class/net").listFiles().orEmpty().forEach { add(it.name) }
    }.sorted()

    private fun readInterfaceType(index: Int): Int = readRadio(index).mode

    private fun readRadio(index: Int): RadioInterface {
        val fd = Os.socket(16, OsConstants.SOCK_RAW, 16)
        try {
            val addressClass = Class.forName("android.system.NetlinkSocketAddress")
            fun address(port: Int) = addressClass.getConstructor(Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                .newInstance(port, 0) as SocketAddress
            Os.bind(fd, address(0))
            Os.connect(fd, address(0))
            Os.setsockoptTimeval(fd, OsConstants.SOL_SOCKET, OsConstants.SO_RCVTIMEO, StructTimeval.fromMillis(1500))
            fun attribute(type: Int, value: ByteArray): ByteArray = ByteBuffer.allocate((value.size + 7) and -4)
                .order(ByteOrder.nativeOrder()).putShort((value.size + 4).toShort()).putShort(type.toShort()).put(value).array()
            fun request(type: Int, command: Int, seq: Int, attrs: ByteArray): List<Pair<Int, ByteArray>> {
                val data = ByteBuffer.allocate(20 + attrs.size).order(ByteOrder.nativeOrder())
                    .putInt(20 + attrs.size).putShort(type.toShort()).putShort(1).putInt(seq).putInt(0)
                    .put(command.toByte()).put(1).putShort(0).put(attrs).array()
                Os.write(fd, data, 0, data.size)
                val input = ByteArray(65536)
                while (true) {
                    val count = Os.read(fd, input, 0, input.size)
                    val buffer = ByteBuffer.wrap(input, 0, count).order(ByteOrder.nativeOrder())
                    var offset = 0
                    while (offset + 16 <= count) {
                        val length = buffer.getInt(offset)
                        require(length >= 16 && offset + length <= count) { "损坏的 Netlink 消息" }
                        if (buffer.getInt(offset + 8) == seq) {
                            val messageType = buffer.getShort(offset + 4).toInt() and 65535
                            if (messageType == 2) {
                                val errorCode = buffer.getInt(offset + 16)
                                check(errorCode == 0) { "Netlink 错误 $errorCode" }
                            } else if (messageType == type) {
                                val result = mutableListOf<Pair<Int, ByteArray>>()
                                var cursor = offset + 20
                                while (cursor + 4 <= offset + length) {
                                    val size = buffer.getShort(cursor).toInt() and 65535
                                    require(size >= 4 && cursor + size <= offset + length)
                                    result.add((buffer.getShort(cursor + 2).toInt() and 16383) to input.copyOfRange(cursor + 4, cursor + size))
                                    cursor += (size + 3) and -4
                                }
                                return result
                            }
                        }
                        offset += (length + 3) and -4
                    }
                }
            }
            val family = request(16, 3, 1, attribute(2, "nl80211\u0000".toByteArray()))
                .first { it.first == 1 }.second
            val familyId = ByteBuffer.wrap(family).order(ByteOrder.nativeOrder()).short.toInt() and 65535
            val attrs = request(familyId, 5, 2, attribute(3, ByteBuffer.allocate(4).order(ByteOrder.nativeOrder()).putInt(index).array()))
            fun intField(id: Int): Int? = attrs.firstOrNull { it.first == id && it.second.size >= 4 }
                ?.let { ByteBuffer.wrap(it.second).order(ByteOrder.nativeOrder()).int }
            val mac = attrs.firstOrNull { it.first == 6 && it.second.size == 6 }?.second
                ?.joinToString(":") { "%02X".format(it.toInt() and 255) }
            return RadioInterface(intField(1)?.let { "phy$it" }, requireNotNull(intField(5)), index = index,
                frequency = intField(38), mac = mac)
        } finally {
            Os.close(fd)
        }
    }
}
