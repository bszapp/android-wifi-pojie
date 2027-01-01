package io.github.bszapp.wifitoolbox.contract.world

import android.os.ParcelFileDescriptor
import android.os.Parcelable
import io.github.bszapp.wifitoolbox.contract.PipeTransport
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.concurrent.Executors
import kotlinx.parcelize.Parcelize

@Parcelize
data object ReadRouterStatus : Parcelable

@Parcelize
data class RetryRouterAp(val input: String) : Parcelable

@Parcelize
data class StartRouterPbc(val input: String) : Parcelable

@Parcelize
data class RouterClient(
    val port: String,
    val name: String,
    val addresses: List<String>,
    val seconds: Long?,
    val mac: String? = null,
    val signal: Int? = null,
    val online: Boolean = true,
) : Parcelable

@Parcelize
data class RouterRadio(
    val input: String,
    val state: String,
    val mac: String,
    val channel: Int?,
    val frequency: Int?,
    val clients: List<RouterClient>,
    val pbc: String = "",
    val stateUpdatedAt: Long = 0,
    val clientsUpdatedAt: Long = 0,
    val stateFailed: Boolean = false,
    val clientsFailed: Boolean = false,
    val error: String? = null,
) : Parcelable {
    fun stateStale(now: Long) = stateFailed || stateUpdatedAt > 0 && now - stateUpdatedAt >= 2000
    fun clientsStale(now: Long) = clientsFailed || clientsUpdatedAt > 0 && now - clientsUpdatedAt >= 3000
}

@Parcelize
data class RouterStatus(
    val ipv4: String?,
    val ipv6: String?,
    val exitV4: String?,
    val exitV6: String?,
    val dns: List<String>,
    val wired: List<RouterClient>,
    val radios: List<RouterRadio>,
    val pending: List<String> = emptyList(),
) : Parcelable

/** 一次轮询对应一份快照。按网卡和设备逐条写入管道，避免将全部关联表塞进一个Parcel。 */
object RouterStatusTransport {
    private val writers = Executors.newCachedThreadPool { task ->
        Thread(task, "router-status-writer").apply { isDaemon = true }
    }

    fun encode(status: RouterStatus): ParcelFileDescriptor =
        PipeTransport.open(writers, "路由器状态") { stream ->
            DataOutputStream(stream.buffered()).use { out ->
                fun strings(values: List<String>) {
                    out.writeInt(values.size)
                    values.forEach(out::writeUTF)
                }
                fun clients(values: List<RouterClient>) {
                    out.writeInt(values.size)
                    for (client in values) {
                        out.writeUTF(client.port)
                        out.writeUTF(client.name)
                        strings(client.addresses)
                        out.writeLong(client.seconds ?: -1L)
                        out.writeUTF(client.mac.orEmpty())
                        out.writeInt(client.signal ?: Int.MIN_VALUE)
                        out.writeBoolean(client.online)
                    }
                }
                out.writeUTF(status.ipv4.orEmpty())
                out.writeUTF(status.ipv6.orEmpty())
                out.writeUTF(status.exitV4.orEmpty())
                out.writeUTF(status.exitV6.orEmpty())
                strings(status.dns)
                clients(status.wired)
                out.writeInt(status.radios.size)
                for (radio in status.radios) {
                    out.writeUTF(radio.input)
                    out.writeUTF(radio.state)
                    out.writeUTF(radio.mac)
                    out.writeInt(radio.channel ?: -1)
                    out.writeInt(radio.frequency ?: -1)
                    clients(radio.clients)
                    out.writeUTF(radio.pbc)
                    out.writeLong(radio.stateUpdatedAt)
                    out.writeLong(radio.clientsUpdatedAt)
                    out.writeBoolean(radio.stateFailed)
                    out.writeBoolean(radio.clientsFailed)
                    out.writeUTF(radio.error.orEmpty().take(8192))
                }
                strings(status.pending)
            }
        }

    fun decode(fd: ParcelFileDescriptor): RouterStatus =
        DataInputStream(ParcelFileDescriptor.AutoCloseInputStream(fd).buffered()).use { input ->
            fun optional() = input.readUTF().ifEmpty { null }
            fun strings() = List(input.readInt()) { input.readUTF() }
            fun clients() = List(input.readInt()) {
                RouterClient(input.readUTF(), input.readUTF(), strings(), input.readLong().takeIf { it >= 0 },
                    optional(), input.readInt().takeUnless { it == Int.MIN_VALUE }, input.readBoolean())
            }
            val status = RouterStatus(optional(), optional(), optional(), optional(), strings(), clients(),
                List(input.readInt()) {
                    RouterRadio(input.readUTF(), input.readUTF(), input.readUTF(),
                        input.readInt().takeIf { it >= 0 }, input.readInt().takeIf { it >= 0 },
                        clients(), input.readUTF(), input.readLong(), input.readLong(),
                        input.readBoolean(), input.readBoolean(), optional())
                }, strings())
            require(input.read() == -1) { "路由器状态包含多余内容" }
            status
        }
}
