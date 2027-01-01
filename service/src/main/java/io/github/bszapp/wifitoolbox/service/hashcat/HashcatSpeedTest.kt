package io.github.bszapp.wifitoolbox.service.hashcat

import io.github.bszapp.wifitoolbox.contract.hashcat.HashcatSpeedTestCredential
import io.github.bszapp.wifitoolbox.contract.hashcat.HashcatSpeedTestProtocol
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * 速度测试任务素材：随机的 SpeedTest 网络握手与内置字典。
 * 字典前段为99999个从00000001递增的8位数字候选，末段为唯一正确密码；
 * 按所选协议与包类型生成WPA*01 PMKID或WPA*02 EAPOL校验材料，CPU与GPU内核均可命中。
 */
internal object HashcatSpeedTest {
    /** 密码固定位于第100000行，评估规模固定、首尾可控。 */
    const val DICTIONARY_LINES = 99999L
    private const val PASSWORD_LENGTH = 16
    private const val EAPOL_LENGTH = 99
    private const val AES_BLOCK_BYTES = 16

    data class Fixture(
        val id: String,
        val createdAt: Long,
        val ssid: String,
        val handshake: String,
        val dictionary: String,
    )

    fun generate(
        protocol: HashcatSpeedTestProtocol,
        credential: HashcatSpeedTestCredential,
    ): Fixture {
        val random = SecureRandom()
        fun bytes(size: Int) = ByteArray(size).also(random::nextBytes)
        fun ByteArray.hex() = joinToString("") { "%02x".format(it.toInt() and 255) }

        val suffix = bytes(3).hex()
        val ssid = "SpeedTest-$suffix"
        val ssidBytes = ssid.toByteArray(Charsets.US_ASCII)
        val ap = byteArrayOf(0, 0, 0) + suffix.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val station = byteArrayOf(2, 0, 0) + suffix.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val password = buildString {
            val alphabet = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
            repeat(PASSWORD_LENGTH) { append(alphabet[random.nextInt(alphabet.length)]) }
        }

        val keySpec = PBEKeySpec(password.toCharArray(), ssidBytes, 4096, 256)
        val pmk = try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1").generateSecret(keySpec).encoded
        } finally { keySpec.clearPassword() }

        val handshake = if (credential == HashcatSpeedTestCredential.PMKID) {
            val pmkidMessage = "PMK Name".toByteArray(Charsets.US_ASCII) + ap + station
            val pmkid = hmac("HmacSHA1", pmk, pmkidMessage).copyOf(16)
            "WPA*01*${pmkid.hex()}*${ap.hex()}*${station.hex()}*${ssidBytes.hex()}***\n"
        } else {
            val keyver = when (protocol) {
                HashcatSpeedTestProtocol.WPA1 -> 1
                HashcatSpeedTestProtocol.WPA2 -> 2
                HashcatSpeedTestProtocol.WPA2_80211W -> 3
            }
            val anonce = bytes(32)
            val snonce = bytes(32)
            val eapol = ByteArray(EAPOL_LENGTH)
            eapol[0] = 1
            eapol[1] = 3
            eapol[3] = (EAPOL_LENGTH - 4).toByte()
            eapol[4] = if (keyver == 1) 0xfe.toByte() else 0x02
            eapol[5] = 0x01
            eapol[6] = (0x08 or keyver).toByte()
            eapol[8] = 32
            bytes(8).copyInto(eapol, 9)
            snonce.copyInto(eapol, 17)
            bytes(16).copyInto(eapol, 49)

            val data = minBytes(ap, station) + maxBytes(ap, station) +
                minBytes(anonce, snonce) + maxBytes(anonce, snonce)
            val mic = if (keyver == 3) {
                val kckMessage = byteArrayOf(1, 0) +
                    "Pairwise key expansion".toByteArray(Charsets.US_ASCII) +
                    data + byteArrayOf(0x80.toByte(), 1)
                val kck = hmac("HmacSHA256", pmk, kckMessage).copyOf(16)
                aesCmac(kck, eapol)
            } else {
                val prfInput = "Pairwise key expansion".toByteArray(Charsets.US_ASCII) +
                    byteArrayOf(0) + data + byteArrayOf(0)
                val kck = hmac("HmacSHA1", pmk, prfInput).copyOfRange(0, 16)
                if (keyver == 1) hmac("HmacMD5", kck, eapol)
                else hmac("HmacSHA1", kck, eapol).copyOfRange(0, 16)
            }

            "WPA*02*${mic.hex()}*${ap.hex()}*${station.hex()}*" +
                "${ssidBytes.hex()}*${anonce.hex()}*${eapol.hex()}*02\n"
        }

        val dictionary = buildString(capacity = (DICTIONARY_LINES + 1).toInt() * 10) {
            for (index in 1..DICTIONARY_LINES) {
                append("%08d".format(index))
                append('\n')
            }
            append(password)
            append('\n')
        }
        return Fixture(UUID.randomUUID().toString(), System.currentTimeMillis(), ssid, handshake, dictionary)
    }

    private fun hmac(algorithm: String, key: ByteArray, message: ByteArray): ByteArray = Mac.getInstance(algorithm).run {
        init(SecretKeySpec(key, algorithm))
        doFinal(message)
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

    private fun xor(first: ByteArray, second: ByteArray): ByteArray {
        require(first.size == second.size)
        return ByteArray(first.size) { index ->
            (first[index].toInt() xor second[index].toInt()).toByte()
        }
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
}
