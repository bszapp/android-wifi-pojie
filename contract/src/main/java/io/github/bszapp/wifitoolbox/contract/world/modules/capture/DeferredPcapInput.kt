package io.github.bszapp.wifitoolbox.contract.world.modules.capture

import java.io.File
import java.io.FileDescriptor
import org.json.JSONObject

/** 输入适配器。原生会话持有回读描述符，按原始顺序调度已选范围并发布状态。 */
class DeferredPcapInput(
    private val parser: NativePcapParser,
    @Suppress("UNUSED_PARAMETER") directory: File,
) : AutoCloseable {
    @Volatile private var closed = false

    private fun stats() = JSONObject(parser.queryJson("""{"op":"inputStats"}"""))
    val pendingBytes get() = stats().getLong("pendingBytes")
    val activeBytes get() = stats().getLong("activeBytes")
    val error get() = stats().optString("inputError").takeIf { it.isNotBlank() }
    val replaying get() = stats().let { it.getLong("activeBytes") > 0L && it.optString("inputError").isEmpty() }

    fun configure(options: CaptureParserOptions, queries: NativePcapQueries) {
        check(!closed)
        queries.configure(options)
    }

    fun accept(
        source: Long, timestamp: Long, link: Int, original: Int, payload: ByteArray,
        file: FileDescriptor?, offset: Long, size: Int = payload.size, enqueue: Boolean = false,
    ): Boolean {
        check(!closed)
        require(size in 0..payload.size)
        val type = CaptureFrameTypes.ids[CaptureFrameTypes.index(payload, size, link)]
        return parser.offer(type, source, timestamp, link, original, payload, size, file, offset, enqueue)
    }

    fun clear(keep: Boolean) = parser.clear(keep)

    override fun close() { closed = true }
}
