package io.github.bszapp.wifitoolbox.ui.world.modules.capture

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async

/** 主进程只共享启动清理，不共享解析器及其文件。 */
object PcapToolSession {
    private const val ROOT = "tmp/pcap-tool"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var startup: Deferred<Unit>

    @Synchronized
    fun start(app: Application) {
        if (::startup.isInitialized) return
        startup = scope.async {
            val root = File(app.cacheDir, ROOT)
            if (root.exists() && !root.deleteRecursively()) {
                Log.e("PcapTool", "清理上次运行的解析缓存失败")
                error("无法清理上次运行的解析缓存")
            }
        }
    }

    internal fun newFolder() = ROOT + "/session-" + UUID.randomUUID()
    internal suspend fun awaitStartup() = startup.await()
}

/** 每个Activity独立持有当前工具页面，进入子页或重建界面时沿用。 */
internal class PcapToolWindow(app: Application) : AndroidViewModel(app), ViewModelStoreOwner {
    override val viewModelStore = ViewModelStore()
    private val provider = ViewModelProvider(this, ViewModelProvider.AndroidViewModelFactory.getInstance(app))
    private var active: PcapToolViewModel? = null

    fun tool(): PcapToolViewModel = active ?: provider[PcapToolViewModel::class.java].also { active = it }

    fun finishPage() {
        active?.freezeFrame()
        active = null
        viewModelStore.clear()
    }

    override fun onCleared() = finishPage()
}
