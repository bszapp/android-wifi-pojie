package io.github.bszapp.wifitoolbox.ui.hashcat

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.bszapp.wifitoolbox.contract.AppControllerProvider
import io.github.bszapp.wifitoolbox.contract.hashcat.HashcatMode
import io.github.bszapp.wifitoolbox.contract.hashcat.HashcatNetwork
import io.github.bszapp.wifitoolbox.contract.hashcat.HashcatSpeedTestCredential
import io.github.bszapp.wifitoolbox.contract.hashcat.HashcatSpeedTestProtocol
import io.github.bszapp.wifitoolbox.contract.hashcat.HashcatTaskState
import io.github.bszapp.wifitoolbox.ui.dictionary.DictionaryResource
import io.github.bszapp.wifitoolbox.ui.dictionary.DictionaryStore
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class HashcatViewModel(application: Application) : AndroidViewModel(application) {
    private val controller = AppControllerProvider.get().hashcat
    val history = controller.history
    val connected = controller.connected
    val kernels = controller.kernels
    private val _sheet = MutableStateFlow(HashcatSheetState())
    val sheet = _sheet.asStateFlow()
    private val _precompile = MutableStateFlow(HashcatPrecompileState())
    val precompile = _precompile.asStateFlow()
    private val _dictionaries = MutableStateFlow<List<DictionaryResource>>(emptyList())
    val dictionaries = _dictionaries.asStateFlow()
    private val _notices = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val notices = _notices.asSharedFlow()
    private var incomingOpened = false

    init {
        // 只有原生库真实报告未编译时才弹出预编译管理，任务流程默认不做任何提前检查。
        viewModelScope.launch {
            controller.kernelMissingEvents.collect { event ->
                openPrecompile(triggerReason = event.reason)
            }
        }
    }

    // ── 任务管理 ──────────────────────────────────────────────────────────────

    fun open(handshake: String = "") {
        _sheet.value = HashcatSheetState(show = true, page = HashcatSheetPage.INPUT, input = handshake)
        loadDictionaries()
    }

    fun openIncoming(handshake: String) {
        if (!incomingOpened) {
            incomingOpened = true
            open(handshake)
        }
    }

    fun inspect(id: String) {
        _sheet.value = HashcatSheetState(show = true, page = HashcatSheetPage.DETAIL, taskId = id)
    }

    fun reselectDictionaries(id: String) {
        if (_sheet.value.busy) return
        val task = history.value.firstOrNull { it.id == id } ?: return
        _sheet.value = HashcatSheetState(
            show = true,
            page = HashcatSheetPage.DICTIONARIES,
            taskId = id,
            mode = task.mode,
        )
        loadDictionaries()
    }

    fun retryTask(id: String) {
        val form = _sheet.value
        if (form.busy || !connected.value) return
        val task = history.value.firstOrNull { it.id == id } ?: return
        if (task.state != HashcatTaskState.FAILED) return
        _sheet.value = HashcatSheetState(
            show = true,
            page = HashcatSheetPage.DETAIL,
            taskId = id,
            mode = task.mode,
            busy = true,
        )
        viewModelScope.launch {
            try {
                controller.retry(id)
                _sheet.value = _sheet.value.copy(busy = false, message = null)
            } catch (error: Throwable) {
                taskError(error)
            }
        }
    }

    fun deleteTask(id: String) {
        if (_sheet.value.busy) return
        val deleting = _sheet.value.copy(busy = true, message = "正在停止并删除任务")
        _sheet.value = deleting
        viewModelScope.launch {
            try {
                controller.delete(id)
                _sheet.compareAndSet(deleting, HashcatSheetState())
            } catch (error: Throwable) {
                _sheet.compareAndSet(deleting, deleting.copy(busy = false, message = error.message ?: error.javaClass.simpleName))
            }
        }
    }

    fun viewHandshake(id: String) {
        val form = _sheet.value
        if (form.busy) return
        _sheet.value = form.copy(
            show = true,
            page = HashcatSheetPage.HANDSHAKE,
            taskId = id,
            handshakeText = null,
            busy = true,
            message = null,
        )
        viewModelScope.launch {
            try {
                val text = controller.readHandshake(id)
                val current = _sheet.value
                if (current.page == HashcatSheetPage.HANDSHAKE && current.taskId == id) {
                    _sheet.compareAndSet(current, current.copy(handshakeText = text, busy = false, message = null))
                }
            } catch (error: Throwable) {
                taskError(error)
            }
        }
    }

    fun exportDictionary(id: String, uri: Uri) {
        val form = _sheet.value
        if (form.busy) return
        _sheet.value = form.copy(busy = true, message = null)
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    getApplication<Application>().contentResolver.openOutputStream(uri)?.use { output ->
                        controller.exportDictionary(id, output)
                    } ?: error("无法打开导出位置")
                }
                _sheet.value = _sheet.value.copy(busy = false)
                _notices.tryEmit("已导出字典文件")
            } catch (error: Throwable) {
                taskError(error)
            }
        }
    }

    fun dismiss() {
        _sheet.value = _sheet.value.copy(show = false, message = null)
    }

    fun input(value: String) {
        _sheet.value = _sheet.value.copy(input = value, message = null)
    }

    fun setMode(mode: HashcatMode) {
        val current = _sheet.value
        if (current.mode == mode) return
        _sheet.value = current.copy(mode = mode, message = null)
    }

    fun readFile(uri: Uri) {
        viewModelScope.launch {
            _sheet.value = _sheet.value.copy(busy = true)
            try {
                val text = withContext(Dispatchers.IO) {
                    getApplication<Application>().contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                        ?: error("无法读取 hc22000 文件")
                }
                _sheet.value = _sheet.value.copy(input = text, busy = false, message = null)
            } catch (error: Throwable) {
                taskError(error)
            }
        }
    }

    fun next() {
        val form = _sheet.value
        val lines = form.input.lineSequence().filter { it.isNotBlank() }.toList()
        if (lines.isEmpty() || lines.any { !HashcatNetwork.isValidHandshake(it) }) {
            _sheet.value = form.copy(message = "请选择有效的握手文本")
            return
        }
        _sheet.value = form.copy(page = HashcatSheetPage.DICTIONARIES, message = null)
    }

    fun previous() {
        val form = _sheet.value
        val page = when {
            form.page == HashcatSheetPage.HANDSHAKE -> HashcatSheetPage.DETAIL
            form.page == HashcatSheetPage.DICTIONARIES && form.taskId != null -> HashcatSheetPage.DETAIL
            else -> HashcatSheetPage.INPUT
        }
        _sheet.value = form.copy(
            page = page,
            message = null,
            speedTestProtocol = null,
            speedTestCredential = null,
            handshakeText = null,
        )
    }

    fun select(id: String) {
        if (_sheet.value.busy) return
        val selected = _sheet.value.selectedDictionaryIds
        _sheet.value = _sheet.value.copy(
            selectedDictionaryIds = if (id in selected) selected - id else selected + id,
            message = null,
        )
    }

    fun run() {
        val form = _sheet.value
        if (form.busy) return
        val selected = _dictionaries.value.filter { it.id in form.selectedDictionaryIds && it.type == 0 }
        if (selected.isEmpty()) {
            _sheet.value = form.copy(message = "请选择至少一个普通字典")
            return
        }
        viewModelScope.launch {
            _sheet.value = form.copy(busy = true, message = "合并字典并去重")
            var combined: File? = null
            try {
                val id = withContext(Dispatchers.IO) {
                    val unique = LinkedHashSet<String>()
                    selected.forEach { resource -> resource.content.lineSequence().forEach { unique.add(it) } }
                    val file = File(getApplication<Application>().cacheDir, "hashcat-dictionary-${UUID.randomUUID()}.txt")
                    combined = file
                    file.bufferedWriter().use { out -> unique.forEach { out.write(it); out.newLine() } }
                    val names = selected.map { it.name ?: it.id }
                    if (form.taskId == null) controller.start(form.input, file, names, form.mode)
                    else controller.rerun(form.taskId, file, names, form.mode)
                }
                _sheet.value = HashcatSheetState(show = true, page = HashcatSheetPage.DETAIL, taskId = id, mode = form.mode)
            } catch (error: Throwable) {
                taskError(error)
            } finally {
                withContext(Dispatchers.IO) {
                    combined?.let { check(it.delete()) { "无法清理组合字典临时文件" } }
                }
            }
        }
    }

    fun toggleTask(id: String) {
        val form = _sheet.value
        if (form.busy || !connected.value) return
        val task = history.value.firstOrNull { it.id == id } ?: return
        if (task.state != HashcatTaskState.RUNNING && task.state != HashcatTaskState.PAUSED) return
        _sheet.value = form.copy(busy = true, message = null)
        viewModelScope.launch {
            try {
                if (task.state == HashcatTaskState.PAUSED) controller.resume(id)
                else controller.pause(id)
                _sheet.value = _sheet.value.copy(busy = false)
            } catch (error: Throwable) {
                taskError(error)
            }
        }
    }

    fun openSpeedTest() {
        val form = _sheet.value
        if (form.busy) return
        _sheet.value = form.copy(
            page = HashcatSheetPage.SPEED_TEST,
            speedTestProtocol = null,
            speedTestCredential = null,
            message = null,
        )
    }

    fun selectSpeedTestProtocol(protocol: HashcatSpeedTestProtocol) {
        if (_sheet.value.busy) return
        _sheet.value = _sheet.value.copy(speedTestProtocol = protocol, message = null)
    }

    fun selectSpeedTestCredential(credential: HashcatSpeedTestCredential) {
        if (_sheet.value.busy) return
        _sheet.value = _sheet.value.copy(speedTestCredential = credential, message = null)
    }

    fun speedTest() {
        val form = _sheet.value
        val protocol = form.speedTestProtocol
        val credential = form.speedTestCredential
        if (form.busy || protocol == null || credential == null) return
        viewModelScope.launch {
            _sheet.value = form.copy(busy = true, message = null)
            try {
                val id = controller.startSpeedTest(form.mode, protocol, credential)
                _sheet.value = HashcatSheetState(show = true, page = HashcatSheetPage.DETAIL, taskId = id, mode = form.mode)
            } catch (error: Throwable) {
                taskError(error)
            }
        }
    }

    private fun loadDictionaries() {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { DictionaryStore.getAll(getApplication()).filter { it.type == 0 } }
                .onSuccess { _dictionaries.value = it }
                .onFailure { taskError(it) }
        }
    }

    private fun taskError(error: Throwable) {
        _sheet.value = _sheet.value.copy(busy = false, message = error.message ?: error.javaClass.simpleName)
    }

    // ── 预编译管理 ────────────────────────────────────────────────────────────

    fun openPrecompile(triggerReason: String? = null) {
        _precompile.value = HashcatPrecompileState(
            show = true,
            triggerReason = triggerReason,
            busy = true,
        )
        viewModelScope.launch(Dispatchers.IO) {
            try {
                if (connected.value) controller.refreshKernels()
                _precompile.value = _precompile.value.copy(busy = false)
            } catch (error: Throwable) {
                precompileError(error)
            }
        }
    }

    fun dismissPrecompile() {
        _precompile.value = _precompile.value.copy(show = false, triggerReason = null, message = null)
    }

    fun compileKernels() {
        if (_precompile.value.busy || !connected.value) return
        viewModelScope.launch {
            _precompile.value = _precompile.value.copy(busy = true, message = null)
            try {
                controller.compileKernels()
                _precompile.value = _precompile.value.copy(busy = false)
            } catch (error: Throwable) {
                precompileError(error)
            }
        }
    }

    fun clearKernels() {
        if (_precompile.value.busy || !connected.value) return
        viewModelScope.launch {
            _precompile.value = _precompile.value.copy(busy = true, message = null)
            try {
                controller.clearKernels()
                _precompile.value = _precompile.value.copy(busy = false)
            } catch (error: Throwable) {
                precompileError(error)
            }
        }
    }

    private fun precompileError(error: Throwable) {
        _precompile.value = _precompile.value.copy(busy = false, message = error.message ?: error.javaClass.simpleName)
    }
}
