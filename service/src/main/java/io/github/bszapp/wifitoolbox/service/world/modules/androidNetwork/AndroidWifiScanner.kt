@file:Suppress("DEPRECATION")

package io.github.bszapp.wifitoolbox.service.world.modules.androidNetwork

import android.net.wifi.SupplicantState
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.SystemClock
import io.github.bszapp.wifitoolbox.contract.wifilist.SystemScanData
import io.github.bszapp.wifitoolbox.contract.wifilist.WifiState
import io.github.bszapp.wifitoolbox.service.AndroidApi
import io.github.bszapp.wifitoolbox.service.WifiScannerClient
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

/** Android网络管理模块私有的系统WiFi扫描作用域。 */
internal class AndroidWifiScanner(
    private val androidApi: () -> AndroidApi,
    private val onState: (WifiState) -> Unit,
    private val onSavedNetworksChanged: () -> Unit,
    private val onError: (String, Throwable) -> Unit,
) : AutoCloseable {
    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var lifecycle: Job? = null
    private var closed = false
    private var ready = false
    private var pending: CompletableFuture<Unit>? = null
    private val events = Channel<Event>(Channel.UNLIMITED, onUndeliveredElement = {
        if (it is Event.Scan) it.confirmation.completeExceptionally(IOException("扫描作用域已结束"))
    })

    fun start() = synchronized(lock) {
        check(!closed) { "系统WiFi扫描器已关闭" }
        if (lifecycle != null) return@synchronized
        lifecycle = scope.launch {
            try {
                runScanner()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                if (isCurrent()) onError("运行系统WiFi扫描器", error)
            } finally {
                synchronized(lock) {
                    ready = false
                    pending?.completeExceptionally(IOException("扫描作用域已结束"))
                    pending = null
                }
            }
        }
    }

    fun startScan(ignoreActive: Boolean = false) {
        val confirmation = CompletableFuture<Unit>()
        synchronized(lock) {
            check(!closed && lifecycle != null && ready) { "系统WiFi扫描器尚未就绪" }
            check(events.trySend(Event.Scan(confirmation, ignoreActive)).isSuccess) { "扫描器已经结束" }
        }
        try {
            confirmation.get(10, TimeUnit.SECONDS)
        } catch (error: ExecutionException) {
            throw (error.cause as? Exception ?: RuntimeException(error.cause))
        } catch (error: Exception) {
            confirmation.completeExceptionally(error)
            if (error is InterruptedException) Thread.currentThread().interrupt()
            throw error
        }
    }

    private suspend fun runScanner() = coroutineScope {
        val api = androidApi()
        val scanner = WifiScannerClient(api.callerPackage)
        var request: WifiScannerClient.ScanRequest? = null
        var requestId = 0L
        var acceptedAt: Long? = null
        var resultsReceived = false
        var snapshot: SystemScanData? = null

        fun publish(next: SystemScanData?) {
            checkCurrent()
            snapshot = next
            onState(WifiState.System(next))
        }

        fun readEnabled(
            scanning: Boolean,
            connection: WifiInfo? = (snapshot as? SystemScanData.Enabled)?.connection,
        ) {
            val results = api.getScanResults().filter { !it.BSSID.isNullOrBlank() }
            publish(SystemScanData.Enabled(results, scanning, connection))
            onSavedNetworksChanged()
        }

        fun finishRequest() {
            val previous = request
            request = null
            acceptedAt = null
            synchronized(lock) { pending = null }
            requestId++
            try {
                previous?.let(scanner::stopScan)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (isCurrent()) onError("停止系统WiFi扫描", error)
            }
        }

        fun refresh() {
            checkCurrent()
            if (!api.isWifiEnabled()) {
                synchronized(lock) { pending }
                    ?.completeExceptionally(IOException("系统WiFi已关闭"))
                finishRequest()
                publish(SystemScanData.Disabled)
                onSavedNetworksChanged()
            } else {
                readEnabled(
                    acceptedAt != null,
                    readConnection((snapshot as? SystemScanData.Enabled)?.connection),
                )
            }
        }

        val ticker = launch {
            while (true) {
                delay(250)
                events.send(Event.Tick)
            }
        }
        var nextSwitchRead = SystemClock.elapsedRealtime() + 1_000
        try {
            try {
                refresh()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                if (isCurrent()) onError("读取系统WiFi数据", error)
            }
            synchronized(lock) { ready = true }
            for (event in events) {
                checkCurrent()
                try {
                    when (event) {
                        is Event.Scan -> {
                            if (event.confirmation.isDone) continue
                            val active = synchronized(lock) { pending }
                            if (request != null || active != null) {
                                if (event.ignoreActive) event.confirmation.complete(Unit)
                                else event.confirmation.completeExceptionally(IOException("已有扫描请求正在运行"))
                                continue
                            }
                            if (snapshot !is SystemScanData.Enabled) {
                                event.confirmation.completeExceptionally(IOException("系统WiFi未开启"))
                                continue
                            }
                            synchronized(lock) { pending = event.confirmation }
                            resultsReceived = false
                            val id = ++requestId
                            try {
                                request = scanner.startScan(Executor { it.run() }, object : WifiScannerClient.ScanListener {
                                    override fun onSuccess() {
                                        events.trySend(Event.Accepted(id))
                                    }

                                    override fun onFailure(reason: Int, description: String) {
                                        events.trySend(Event.Rejected(
                                            id,
                                            IOException("系统扫描被拒绝：$reason $description"),
                                        ))
                                    }

                                    override fun onResults() {
                                        events.trySend(Event.Results(id))
                                    }
                                })
                            } catch (error: Throwable) {
                                synchronized(lock) {
                                    pending?.completeExceptionally(error)
                                }
                                finishRequest()
                            }
                        }
                        is Event.Accepted -> if (event.id == requestId && acceptedAt == null) {
                            val active = synchronized(lock) { pending }
                            if (active?.isDone != false) {
                                finishRequest()
                                continue
                            }
                            acceptedAt = SystemClock.elapsedRealtime()
                            val current = snapshot as? SystemScanData.Enabled
                                ?: error("系统WiFi已关闭")
                            publish(current.copy(isScanning = true))
                            active.complete(Unit)
                        }
                        is Event.Results -> if (event.id == requestId) resultsReceived = true
                        is Event.Rejected -> if (event.id == requestId) {
                            synchronized(lock) { pending }?.completeExceptionally(event.error)
                            finishRequest()
                            (snapshot as? SystemScanData.Enabled)?.let {
                                publish(it.copy(isScanning = false))
                            }
                        }
                        Event.Tick -> {
                            val now = SystemClock.elapsedRealtime()
                            val started = acceptedAt
                            if (started != null) {
                                val elapsed = now - started
                                val complete = (resultsReceived && elapsed >= 3_000) || elapsed >= 10_000
                                try {
                                    readEnabled(!complete)
                                } finally {
                                    // 最后一次读取失败或系统漏发结果时，也要结束本次刷新。
                                    if (complete) {
                                        finishRequest()
                                        (snapshot as? SystemScanData.Enabled)?.takeIf { it.isScanning }?.let {
                                            publish(it.copy(isScanning = false))
                                        }
                                        if (!resultsReceived) onError("等待系统WiFi扫描结果", IOException("扫描结果回调超时"))
                                    }
                                }
                            } else if (synchronized(lock) { pending }?.isCompletedExceptionally == true) {
                                finishRequest()
                            }
                            if (now >= nextSwitchRead) {
                                nextSwitchRead = now + 1_000
                                checkCurrent()
                                val enabled = api.isWifiEnabled()
                                if (snapshot == null || enabled != (snapshot is SystemScanData.Enabled)) {
                                    refresh()
                                } else {
                                    (snapshot as? SystemScanData.Enabled)?.let {
                                        publish(it.copy(connection = readConnection(it.connection)))
                                    }
                                }
                            }
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Throwable) {
                    if (isCurrent()) onError("系统WiFi扫描", error)
                }
            }
        } finally {
            synchronized(lock) { ready = false }
            withContext(NonCancellable) {
                ticker.cancel()
                ticker.join()
                finishRequest()
            }
        }
    }

    private fun readConnection(previous: WifiInfo?): WifiInfo? {
        checkCurrent()
        return try {
            androidApi().getConnectionInfo().takeIf {
                it.networkId >= 0 && it.supplicantState == SupplicantState.COMPLETED &&
                    !it.ssid.isNullOrBlank() && it.ssid != WifiManager.UNKNOWN_SSID &&
                    !it.bssid.isNullOrBlank() && it.bssid != "02:00:00:00:00:00"
            }
        } catch (error: Throwable) {
            if (isCurrent()) onError("读取当前WiFi连接", error)
            previous
        }
    }

    private fun isCurrent(): Boolean = synchronized(lock) { !closed && lifecycle != null }

    private fun checkCurrent() {
        if (!isCurrent()) throw CancellationException("系统WiFi扫描作用域已结束")
    }

    override fun close() {
        val job = synchronized(lock) {
            if (closed) return
            closed = true
            ready = false
            pending?.completeExceptionally(IOException("扫描作用域已结束"))
            pending = null
            lifecycle
        }
        runBlocking {
            job?.cancel()
            job?.join()
        }
        events.close()
        scope.cancel()
    }

    private sealed interface Event {
        data class Scan(val confirmation: CompletableFuture<Unit>, val ignoreActive: Boolean) : Event
        data class Accepted(val id: Long) : Event
        data class Results(val id: Long) : Event
        data class Rejected(val id: Long, val error: Throwable) : Event
        data object Tick : Event
    }
}
