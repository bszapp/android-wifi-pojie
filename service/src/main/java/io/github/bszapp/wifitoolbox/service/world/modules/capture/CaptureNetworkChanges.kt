package io.github.bszapp.wifitoolbox.service.world.modules.capture

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper

/** app_process has no Application. Ignore broadcast payloads and read the service's own snapshot. */
internal fun observeSavedNetworks(
    changed: () -> Unit,
    report: (String, Throwable) -> Unit,
): AutoCloseable? = try {
    val activity = Class.forName("android.app.ActivityThread")
    val context = (activity.getMethod("currentApplication").invoke(null) as? Context)
        ?: activity.getMethod("getSystemContext").invoke(
            activity.getMethod("currentActivityThread").invoke(null)
        ) as Context
    val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            changed()
        }
    }
    val filter = IntentFilter("android.net.wifi.CONFIGURED_NETWORKS_CHANGE").apply {
        addAction("android.net.wifi.STATE_CHANGE")
        addAction("android.net.wifi.WIFI_STATE_CHANGED")
    }
    val handler = Handler(Looper.getMainLooper())
    if (Build.VERSION.SDK_INT >= 33) {
        context.registerReceiver(receiver, filter, null, handler, Context.RECEIVER_EXPORTED)
    } else {
        context.registerReceiver(receiver, filter, null, handler)
    }
    AutoCloseable { runCatching { context.unregisterReceiver(receiver) }; Unit }
} catch (error: Exception) {
    report("订阅已保存网络变更", error)
    null
}
