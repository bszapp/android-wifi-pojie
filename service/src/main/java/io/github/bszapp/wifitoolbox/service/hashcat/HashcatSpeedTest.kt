package io.github.bszapp.wifitoolbox.service.hashcat

import io.github.bszapp.wifitoolbox.contract.hashcat.HashcatSpeedTestProtocol
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * 速度测试任务素材：随机的 SpeedTest 网络握手与内置字典。
 * 字典前段为99999个从00000001递增的8位数字候选，末段为唯一正确密码；
 * 按所选协议生成WPA1或WPA2的四次握手EAPOL帧与校验MIC，本机可完整校验并通过。
 */
internal object HashcatSpeedTest {
    /** 密码固定位于第100000行，评估规模固定、首尾可控。 */
    const val DICTIONARY_LINES = 99999L
    private const val PASSWORD_LENGTH = 16
    private const val EAPOL_LENGTH = 99

    data class Fixture(
        val id: String,
        val createdAt: Long,
        val ssid: String,
        val handshake: String,
        val dictionary: String,
    )

    fun generate(protocol: HashcatSpeedTestProtocol): Fixture {
        val random = SecureRandom()
        fun bytes(size: Int) = ByteArray(size).also(random::nextBytes)
        fun ByteArray.hex() = joinToString("") { "%02x".format(it.toInt() and 255) }

        val suffix = bytes(3).hex()
        val ssid = "SpeedTest-$suffix"
        val ap = byteArrayOf(0, 0, 0) + suffix.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val station = byteArrayOf(2, 0, 0) + suffix.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val password = buildString {
            val alphabet = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
            repeat(PASSWORD_LENGTH) { append(alphabet[random.nextInt(alphabet.length)]) }
        }

        val keySpec = PBEKeySpec(password.toCharArray(), ssid.toByteArray(Charsets.US_ASCII), 4096, 256)
        val pmk = try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1").generateSecret(keySpec).encoded
        } finally { keySpec.clearPassword() }

        val keyver = if (protocol == HashcatSpeedTestProtocol.WPA1) 1 else 2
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

        val data = ByteArray(76)
        ap.copyInto(data, 0)
        station.copyInto(data, 6)
        val (firstNonce, secondNonce) = sortUnsigned(anonce, snonce)
        firstNonce.copyInto(data, 12)
        secondNonce.copyInto(data, 44)
        val prfInput = "Pairwise key expansion".toByteArray(Charsets.US_ASCII) + byteArrayOf(0) + data + byteArrayOf(0)
        val kck = hmac("HmacSHA1", pmk, prfInput).copyOfRange(0, 16)
        val mic = if (keyver == 1) hmac("HmacMD5", kck, eapol) else hmac("HmacSHA1", kck, eapol).copyOfRange(0, 16)

        val handshake = listOf(
            "WPA*02*", mic.hex(), "*", ap.hex(), "*", station.hex(), "*",
            ssid.toByteArray(Charsets.US_ASCII).hex(), "*", anonce.hex(), "*", eapol.hex(), "*02\n",
        ).joinToString("")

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

    private fun sortUnsigned(a: ByteArray, b: ByteArray): Pair<ByteArray, ByteArray> {
        for (index in a.indices) {
            val left = a[index].toInt() and 255
            val right = b[index].toInt() and 255
            if (left != right) return if (left < right) a to b else b to a
        }
        return a to b
    }

    private fun hmac(algorithm: String, key: ByteArray, message: ByteArray): ByteArray = Mac.getInstance(algorithm).run {
        init(SecretKeySpec(key, algorithm))
        doFinal(message)
    }
}
