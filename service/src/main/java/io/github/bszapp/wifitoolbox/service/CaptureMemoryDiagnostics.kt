package io.github.bszapp.wifitoolbox.service

import android.os.Debug
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private const val TAG = "CaptureMemory"
private const val SAMPLE_MS = 5_000L
private const val PRESSURE_MS = 1_000L

private fun AtomicLong.recordMax(value: Long) {
    var old = get()
    while (value > old && !compareAndSet(old, value)) old = get()
}

/** pending 只统计正在交付的记录，磁盘上待消费的字节单列。 */
internal class CaptureQueueDiagnostics(
    private val endpoint: Long,
    scope: CoroutineScope,
    private val unreadBytes: () -> Long,
) {
    private val queue = System.identityHashCode(this)
    private val pending = AtomicLong()
    private val pendingBytes = AtomicLong()
    private val peak = AtomicLong()
    private val peakBytes = AtomicLong()
    private val accepted = AtomicLong()
    private val received = AtomicLong()
    private val rejected = AtomicLong()
    private val runtime = Runtime.getRuntime()
    @Volatile private var lastTime = SystemClock.elapsedRealtime()
    private var lastIn = 0L
    private var lastOut = 0L
    private var lastBytes = 0L
    private var lastUsed = 0L
    private val sampler = scope.launch {
        while (isActive) {
            delay(PRESSURE_MS)
            val pressure = runtime.totalMemory() - runtime.freeMemory() >= runtime.maxMemory() * 3 / 4 ||
                pendingBytes.get() >= runtime.maxMemory() / 8
            if (pressure || SystemClock.elapsedRealtime() - lastTime >= SAMPLE_MS) {
                sample(if (pressure) "pressure" else "periodic")
            }
        }
    }

    @Synchronized fun offering(bytes: Long) {
        accepted.incrementAndGet()
        peak.recordMax(pending.incrementAndGet())
        peakBytes.recordMax(pendingBytes.addAndGet(bytes))
    }

    @Synchronized fun completed(bytes: Long, success: Boolean) {
        pending.decrementAndGet()
        pendingBytes.addAndGet(-bytes)
        if (success) received.incrementAndGet() else rejected.incrementAndGet()
    }

    @Synchronized fun sample(reason: String) {
        val now = SystemClock.elapsedRealtime()
        val input = accepted.get()
        val output = received.get()
        val bytes = pendingBytes.get()
        val onDisk = runCatching(unreadBytes).getOrDefault(-1L)
        if (reason == "periodic" && onDisk == 0L && bytes == 0L && input == lastIn && output == lastOut) return
        val allocated = runtime.totalMemory()
        val used = allocated - runtime.freeMemory()
        val limit = runtime.maxMemory()
        val line = "queue=$queue endpoint=$endpoint event=$reason intervalMs=${now - lastTime} " +
            "in=$input out=$output inDelta=${input - lastIn} outDelta=${output - lastOut} rejected=${rejected.get()} " +
            "pending=${pending.get()} pendingBytes=$bytes bytesDelta=${bytes - lastBytes} " +
            "peak=${peak.get()} peakBytes=${peakBytes.get()} unreadDiskBytes=$onDisk " +
            "javaUsed=$used javaDelta=${if (lastUsed == 0L) 0L else used - lastUsed} javaAllocated=$allocated " +
            "javaLimit=$limit javaRemaining=${limit - used} nativeUsed=${Debug.getNativeHeapAllocatedSize()} " +
            "gcCount=${Debug.getRuntimeStat("art.gc.gc-count")} gcMs=${Debug.getRuntimeStat("art.gc.gc-time")} " +
            "blockingGc=${Debug.getRuntimeStat("art.gc.blocking-gc-count")}"
        if (reason == "pressure") Log.w(TAG, line) else Log.i(TAG, line)
        lastTime = now
        lastIn = input
        lastOut = output
        lastBytes = bytes
        lastUsed = used
    }

    fun close() {
        sampler.cancel()
        sample("close")
    }
}

/** 采样协程不取得录制器的锁，锁被长时间占用时仍能看到等待数和持锁时长。 */
internal class CaptureLockDiagnostics {
    class Timing {
        private val waiting = AtomicLong()
        private val count = AtomicLong()
        private val slow = AtomicLong()
        private val maxWait = AtomicLong()
        private val maxHold = AtomicLong()
        @Volatile private var since = 0L

        inline fun <T> measure(lock: Any, block: () -> T): T {
            val start = SystemClock.elapsedRealtime()
            waiting.incrementAndGet()
            synchronized(lock) {
                val acquired = SystemClock.elapsedRealtime()
                waiting.decrementAndGet()
                since = acquired
                val wait = acquired - start
                maxWait.recordMax(wait)
                try {
                    return block()
                } finally {
                    val held = SystemClock.elapsedRealtime() - acquired
                    since = 0L
                    maxHold.recordMax(held)
                    count.incrementAndGet()
                    if (wait >= 100 || held >= 100) slow.incrementAndGet()
                }
            }
        }

        fun busy() = waiting.get() > 0 || since != 0L || count.get() != 0L
        fun delayed(now: Long): Boolean {
            val acquired = since
            return slow.get() > 0 || (acquired != 0L && now - acquired >= 100L)
        }

        fun summary(now: Long): String {
            val acquired = since
            return "calls=${count.getAndSet(0)} waiting=${waiting.get()} heldMs=${if (acquired == 0L) 0 else (now - acquired).coerceAtLeast(0)} " +
                "maxWaitMs=${maxWait.getAndSet(0)} maxHoldMs=${maxHold.getAndSet(0)} slow=${slow.getAndSet(0)}"
        }
    }

    val frame = Timing()
    val pump = Timing()
    val state = Timing()
    val lookup = Timing()

    fun start(module: Long, scope: CoroutineScope) = scope.launch {
        val timings = mapOf("frame" to frame, "pump" to pump, "state" to state, "lookup" to lookup)
        var last = SystemClock.elapsedRealtime()
        while (isActive) {
            delay(PRESSURE_MS)
            val now = SystemClock.elapsedRealtime()
            val slow = timings.values.any { it.delayed(now) }
            if (!slow && now - last < SAMPLE_MS) continue
            val active = frame.busy() || state.busy() || lookup.busy() || slow
            val line = timings.entries.joinToString(" ") { (name, timing) -> "$name[${timing.summary(now)}]" }
            if (active) Log.i(TAG, "module=$module intervalMs=${now - last} $line")
            last = now
        }
    }
}
