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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 主进程只共享启动清理和手动输入的网络密码，不共享解析器及其文件。 */
object PcapToolSession {
    private const val ROOT = "tmp/pcap-tool"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var startup: Deferred<Unit>
    private val networks = MutableStateFlow<Map<String, String>>(emptyMap())
    internal val passwords = networks.asStateFlow()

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

    internal fun savePasswords(original: Map<String, String>, text: String): String? {
        val document = text.replace("\r\n", "\n").replace('\r', '\n').removeSuffix("\n")
        val lines = if (document.isEmpty()) emptyList() else document.split('\n')
        val next = linkedMapOf<String, String>()
        for (index in lines.indices step 2) {
            val ssid = lines[index]
            val number = index + 1
            if (ssid.toByteArray().size !in 1..32 || '\u0000' in ssid) return "第" + number + "行的SSID应为1至32个字节"
            if (ssid in next) return "第" + number + "行的SSID重复，每个网络只填写一个密码"
            val password = lines.getOrNull(number) ?: return "第" + number + "行的SSID缺少下一行密码"
            val raw = password.length == 64 && password.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
            if ('\u0000' in password || (!raw && password.toByteArray().size !in 8..63)) {
                return "第" + (number + 1) + "行应为8至63个字节的密码或64位十六进制密钥"
            }
            next[ssid] = password
        }
        if (!networks.compareAndSet(original, next) && networks.value != next) {
            return "其他窗口已更新密码，请重新打开密码管理后编辑"
        }
        return null
    }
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
