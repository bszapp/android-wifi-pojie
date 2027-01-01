package io.github.bszapp.wifitoolbox.contract.world.modules.capture

/** 与设备帧统计使用相同的标识。未出现过的子类型也可以预先选择。 */
object CaptureFrameTypes {
    private val groups = listOf("management", "control", "data", "other")
    val ids = groups.flatMap { group -> List(16) { "$group.$it" } } +
        listOf("data.eapol", "other.unclassified")
    val all = ids.toSet()
    val management = ids.take(16).toSet()

    /** 尽可能探测SSID与隐藏SSID：信标和探测响应来自路由器广播，关联请求、重新关联请求和探测请求来自设备。 */
    val minimalSsid = setOf("management.0", "management.2", "management.4", "management.5", "management.8")

    /** 保证所有hc22000所需数据完好：四种能绑定到BSSID的SSID管理帧覆盖隐藏SSID与漏信标，EAPOL提供PMKID和握手。 */
    val minimalWpa = setOf("management.0", "management.2", "management.5", "management.8", "data.eapol")

    /** 扫描、关联事件与WPA握手：在最小集上补齐认证关联响应与断开事件。 */
    val scanAssociationWpa = minimalWpa + setOf(
        "management.1", "management.3", "management.10", "management.11", "management.12"
    )

    // 用数字下标查询队列，热路径上不创建标识字符串。
    internal const val SPECIAL_DATA = 64
    internal const val UNCLASSIFIED = 65

    internal fun index(bytes: ByteArray, size: Int, link: Int): Int {
        val start = when (link) {
            105 -> 0
            127 -> {
                if (size < 8 || bytes[0].toInt() != 0) return UNCLASSIFIED
                val length = (bytes[2].toInt() and 255) or ((bytes[3].toInt() and 255) shl 8)
                if (length < 8) return UNCLASSIFIED
                length
            }
            else -> return UNCLASSIFIED
        }
        if (size < start + 2) return UNCLASSIFIED
        val control = bytes[start].toInt() and 255
        val type = (control ushr 2) and 3
        val subtype = control ushr 4
        val minimum = if (type != 1) 24 else if (subtype == 12 || subtype == 13) 10 else 16
        if (size - start < minimum) return UNCLASSIFIED
        val index = type * 16 + subtype
        if (type != 2) return index
        val flags = bytes[start + 1].toInt() and 255
        if (flags and 0x40 != 0) return index
        // 与原生设备详情的派生子类型保持一致，仅读取封装头。
        var header = if (flags and 3 == 3) 30 else 24
        if (subtype and 8 != 0) header += if (flags and 0x80 != 0) 6 else 2
        if (start != 0 && header % 4 != 0 && padded(bytes, start)) header += 2
        val body = start + header
        if (body + 8 <= size && bytes[body] == 0xaa.toByte() && bytes[body + 1] == 0xaa.toByte() &&
            bytes[body + 6] == 0x88.toByte() && bytes[body + 7] == 0x8e.toByte()) return SPECIAL_DATA
        return index
    }

    private fun padded(bytes: ByteArray, length: Int): Boolean {
        val fields = bytes[4].toInt()
        if (fields and 2 == 0) return false
        var offset = 8
        while (bytes[offset - 1].toInt() < 0) {
            offset += 4
            if (offset >= length) return false
        }
        if (fields and 1 != 0) offset = ((offset + 7) and -8) + 8
        return offset < length && bytes[offset].toInt() and 0x20 != 0
    }
}
