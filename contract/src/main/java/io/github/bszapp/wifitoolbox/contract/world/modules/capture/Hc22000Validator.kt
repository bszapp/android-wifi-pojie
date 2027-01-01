package io.github.bszapp.wifitoolbox.contract.world.modules.capture

import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** App 侧使用 HC22000 中的 PMKID 或 EAPOL 材料校验 WPA/WPA2 密码。 */
object Hc22000Validator {
    fun validate(hc22000: String, password: String): Boolean {
        val lines = hc22000.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        require(lines.isNotEmpty()) { "HC22000 格式无效" }
        return lines.any { validateLine(it, password) }
    }

    private fun validateLine(line: String, password: String): Boolean {
        val parts = line.split('*')
        require(parts.size == 9 && parts[0] == "WPA" && (parts[1] == "01" || parts[1] == "02")) {
            "HC22000 格式无效"
        }
        val accessPointMac = parts[3].hexBytes(expectedBytes = 6)
        val deviceMac = parts[4].hexBytes(expectedBytes = 6)
        val essid = parts[5].hexBytes().also {
            require(it.size in 1..32) { "HC22000 网络名称长度无效" }
        }
        val pmk = passwordToPmk(essid, password)
        if (parts[1] == "01") {
            val pmkid = parts[2].hexBytes(expectedBytes = 16)
            val message = "PMK Name".toByteArray(Charsets.US_ASCII) + accessPointMac + deviceMac
            return MessageDigest.isEqual(pmkid, hmac("HmacSHA1", pmk, message).copyOf(16))
        }

        val record = parseEapol(parts, accessPointMac, deviceMac, essid)
        val keyInfo = ((record.eapol[5].toInt() and 0xff) shl 8) or
            (record.eapol[6].toInt() and 0xff)
        val keyVersion = keyInfo and 0x7
        if (keyVersion == 3) {
            val kck = sha256PairwiseKeyExpansion(pmk, record.accessPointMac, record.deviceMac, record.anonce, record.snonce)
            return MessageDigest.isEqual(record.mic, aesCmac(kck, record.eapol))
        }
        val ptk = pairwiseKeyExpansion(
            pmk = pmk,
            accessPointMac = record.accessPointMac,
            deviceMac = record.deviceMac,
            anonce = record.anonce,
            snonce = record.snonce,
        )
        val calculatedMic = when (keyVersion) {
            1 -> hmac("HmacMD5", ptk.copyOfRange(0, 16), record.eapol)
            2 -> hmac("HmacSHA1", ptk.copyOfRange(0, 16), record.eapol).copyOf(16)
            else -> throw IllegalArgumentException("不支持的 EAPOL 密钥描述符版本")
        }
        return MessageDigest.isEqual(calculatedMic, record.mic)
    }

    private fun parseEapol(
        parts: List<String>,
        accessPointMac: ByteArray,
        deviceMac: ByteArray,
        essid: ByteArray,
    ): Hc22000Record {
        val mic = parts[2].hexBytes(expectedBytes = 16)
        val anonce = parts[6].hexBytes(expectedBytes = 32)
        val eapol = parts[7].hexBytes().also {
            require(it.size >= MIC_OFFSET + MIC_LENGTH) { "HC22000 EAPOL 数据不完整" }
        }
        parts[8].hexBytes(expectedBytes = 1)
        val snonce = eapol.copyOfRange(17, 49)
        require(snonce.any { it.toInt() != 0 }) { "HC22000 SNonce 无效" }
        return Hc22000Record(
            mic = mic,
            accessPointMac = accessPointMac,
            deviceMac = deviceMac,
            essid = essid,
            anonce = anonce,
            snonce = snonce,
            eapol = eapol,
        )
    }

    private fun sha256PairwiseKeyExpansion(
        pmk: ByteArray,
        accessPointMac: ByteArray,
        deviceMac: ByteArray,
        anonce: ByteArray,
        snonce: ByteArray,
    ): ByteArray {
        val data = minBytes(accessPointMac, deviceMac) +
            maxBytes(accessPointMac, deviceMac) +
            minBytes(anonce, snonce) +
            maxBytes(anonce, snonce)
        val message = byteArrayOf(1, 0) +
            "Pairwise key expansion".toByteArray(Charsets.US_ASCII) +
            data + byteArrayOf(0x80.toByte(), 1)
        return hmac("HmacSHA256", pmk, message).copyOf(16)
    }

    private fun passwordToPmk(essid: ByteArray, password: String): ByteArray {
        if (password.length == 64) {
            return password.hexBytes(expectedBytes = 32)
        }
        require(password.length in 8..63) { "WPA/WPA2 密码长度无效" }
        return pbkdf2HmacSha1(
            password = password.toByteArray(Charsets.UTF_8),
            salt = essid,
            iterations = 4096,
            outputBytes = 32,
        )
    }

    private fun pbkdf2HmacSha1(
        password: ByteArray,
        salt: ByteArray,
        iterations: Int,
        outputBytes: Int,
    ): ByteArray {
        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(password, "HmacSHA1"))
        val result = ByteArray(outputBytes)
        var outputOffset = 0
        var blockIndex = 1
        while (outputOffset < outputBytes) {
            val blockSalt = salt + byteArrayOf(
                (blockIndex ushr 24).toByte(),
                (blockIndex ushr 16).toByte(),
                (blockIndex ushr 8).toByte(),
                blockIndex.toByte(),
            )
            var current = mac.doFinal(blockSalt)
            val accumulated = current.copyOf()
            repeat(iterations - 1) {
                current = mac.doFinal(current)
                for (index in accumulated.indices) {
                    accumulated[index] = (accumulated[index].toInt() xor current[index].toInt())
                        .toByte()
                }
            }
            val copyLength = minOf(accumulated.size, outputBytes - outputOffset)
            accumulated.copyInto(result, outputOffset, 0, copyLength)
            outputOffset += copyLength
            blockIndex += 1
        }
        return result
    }

    private fun pairwiseKeyExpansion(
        pmk: ByteArray,
        accessPointMac: ByteArray,
        deviceMac: ByteArray,
        anonce: ByteArray,
        snonce: ByteArray,
    ): ByteArray {
        val data = minBytes(accessPointMac, deviceMac) +
            maxBytes(accessPointMac, deviceMac) +
            minBytes(anonce, snonce) +
            maxBytes(anonce, snonce)
        val prefix = "Pairwise key expansion".toByteArray(Charsets.US_ASCII) + byteArrayOf(0) + data
        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(pmk, "HmacSHA1"))
        val output = ArrayList<Byte>(80)
        var counter = 0
        while (output.size < 64) {
            mac.doFinal(prefix + counter.toByte()).forEach { output.add(it) }
            counter += 1
        }
        return ByteArray(64) { output[it] }
    }

    private fun aesCmac(key: ByteArray, message: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
        val firstSubkey = cmacSubkey(cipher.doFinal(ByteArray(AES_BLOCK_BYTES)))
        val secondSubkey = cmacSubkey(firstSubkey)
        val blockCount = maxOf(1, (message.size + AES_BLOCK_BYTES - 1) / AES_BLOCK_BYTES)
        val completeLastBlock = message.isNotEmpty() && message.size % AES_BLOCK_BYTES == 0
        val lastBlock = if (completeLastBlock) {
            xor(
                message.copyOfRange(
                    (blockCount - 1) * AES_BLOCK_BYTES,
                    blockCount * AES_BLOCK_BYTES,
                ),
                firstSubkey,
            )
        } else {
            val remainderStart = (blockCount - 1) * AES_BLOCK_BYTES
            val padded = ByteArray(AES_BLOCK_BYTES)
            message.copyOfRange(remainderStart, message.size).copyInto(padded)
            padded[message.size - remainderStart] = 0x80.toByte()
            xor(padded, secondSubkey)
        }
        var state = ByteArray(AES_BLOCK_BYTES)
        for (blockIndex in 0 until blockCount - 1) {
            val block = message.copyOfRange(
                blockIndex * AES_BLOCK_BYTES,
                (blockIndex + 1) * AES_BLOCK_BYTES,
            )
            state = cipher.doFinal(xor(state, block))
        }
        return cipher.doFinal(xor(state, lastBlock))
    }

    private fun cmacSubkey(value: ByteArray): ByteArray {
        val carry = value[0].toInt() and 0x80 != 0
        val shifted = ByteArray(value.size)
        for (index in value.indices) {
            val next = if (index + 1 < value.size) value[index + 1].toInt() and 0xff else 0
            shifted[index] = (((value[index].toInt() and 0xff) shl 1) or (next ushr 7)).toByte()
        }
        if (carry) shifted[shifted.lastIndex] = (shifted.last().toInt() xor 0x87).toByte()
        return shifted
    }

    private fun hmac(algorithm: String, key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance(algorithm).run {
            init(SecretKeySpec(key, algorithm))
            doFinal(data)
        }

    private fun minBytes(first: ByteArray, second: ByteArray): ByteArray =
        if (compareBytes(first, second) <= 0) first else second

    private fun maxBytes(first: ByteArray, second: ByteArray): ByteArray =
        if (compareBytes(first, second) >= 0) first else second

    private fun compareBytes(first: ByteArray, second: ByteArray): Int {
        for (index in 0 until minOf(first.size, second.size)) {
            val comparison = (first[index].toInt() and 0xff) - (second[index].toInt() and 0xff)
            if (comparison != 0) return comparison
        }
        return first.size - second.size
    }

    private fun xor(first: ByteArray, second: ByteArray): ByteArray {
        require(first.size == second.size)
        return ByteArray(first.size) { index ->
            (first[index].toInt() xor second[index].toInt()).toByte()
        }
    }

    private fun String.hexBytes(expectedBytes: Int? = null): ByteArray {
        require(length % 2 == 0) { "十六进制数据长度无效" }
        val bytes = ByteArray(length / 2)
        for (index in bytes.indices) {
            val high = Character.digit(this[index * 2], 16)
            val low = Character.digit(this[index * 2 + 1], 16)
            require(high >= 0 && low >= 0) { "十六进制数据包含非法字符" }
            bytes[index] = ((high shl 4) or low).toByte()
        }
        if (expectedBytes != null) {
            require(bytes.size == expectedBytes) { "十六进制数据长度无效" }
        }
        return bytes
    }

    private data class Hc22000Record(
        val mic: ByteArray,
        val accessPointMac: ByteArray,
        val deviceMac: ByteArray,
        val essid: ByteArray,
        val anonce: ByteArray,
        val snonce: ByteArray,
        val eapol: ByteArray,
    )

    private const val MIC_OFFSET = 81
    private const val MIC_LENGTH = 16
    private const val AES_BLOCK_BYTES = 16
}
