package qa

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import top.yukonga.miuix.kmp.basic.SnackbarHostState
import androidx.compose.ui.Modifier
import io.github.bszapp.wifitoolbox.contract.wifilist.WifiModeState
import io.github.bszapp.wifitoolbox.contract.wifilist.WifiState
import io.github.bszapp.wifitoolbox.ui.component.PreviewSheetHost
import io.github.bszapp.wifitoolbox.ui.model.NormalWifiSubmode
import io.github.bszapp.wifitoolbox.ui.widget.wifilist.ConnectWifiTaskSheetConfigPreview
import io.github.bszapp.wifitoolbox.ui.widget.wifilist.ConnectWifiTaskSheetTaskPreview
import io.github.bszapp.wifitoolbox.ui.widget.wifilist.MonitorCaptureClearSheetPreview
import io.github.bszapp.wifitoolbox.ui.widget.wifilist.MonitorCaptureSheetPreview
import io.github.bszapp.wifitoolbox.ui.widget.wifilist.MonitorDeviceDetailSheetHandshakeTestPreview
import io.github.bszapp.wifitoolbox.ui.widget.wifilist.MonitorDeviceDetailSheetPreview
import io.github.bszapp.wifitoolbox.ui.widget.wifilist.MonitorModeSheetPreview
import io.github.bszapp.wifitoolbox.ui.world.modules.securityAudit.PskSecurityAuditHistoryContent
import io.github.bszapp.wifitoolbox.ui.world.modules.securityAudit.PskSecurityAuditTaskSheet
import io.github.bszapp.wifitoolbox.ui.world.modules.securityAudit.WpsSecurityAuditTaskSheet
import io.github.bszapp.wifitoolbox.ui.hashcat.HashcatPrecompileState
import io.github.bszapp.wifitoolbox.ui.hashcat.HashcatScreenActions
import io.github.bszapp.wifitoolbox.ui.hashcat.HashcatScreenContent
import io.github.bszapp.wifitoolbox.ui.hashcat.HashcatSheetPage
import io.github.bszapp.wifitoolbox.contract.hashcat.HashcatKernelSnapshot
import io.github.bszapp.wifitoolbox.contract.hashcat.HashcatTaskSnapshot
import io.github.bszapp.wifitoolbox.contract.hashcat.HashcatTaskState
import io.github.bszapp.wifitoolbox.ui.widget.wifilist.WifiDetailSheet
import io.github.bszapp.wifitoolbox.ui.widget.wifilist.WifiListContent
import io.github.bszapp.wifitoolbox.ui.widget.wifilist.WifiModeSwitchSheetPreview
import io.github.bszapp.wifitoolbox.ui.widget.wifilist.WpsPbcTaskSheetPreview
import io.github.bszapp.wifitoolbox.ui.widget.wifilist.WpsPinInputSheetPreview
import io.github.bszapp.wifitoolbox.ui.widget.wifilist.WpsPinTaskSheetPreview
import io.github.bszapp.wifitoolbox.contract.task.TaskExecutionState
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton

private val qaScenes = listOf(
    HOME_SCENE,
    // 整页：列表页（WifiListContent 内容侧走假数据插槽）
    "list-scan",
    "list-connected",
    "list-empty",
    "list-disabled",
    "list-underlying",
    "list-monitor-idle",
    "list-monitor-capturing",
    // 整页：弱密码检测子模式（任务 FAB 与行内进度形态）
    "list-audit-dict-running",
    "list-audit-wps-running",
    "list-audit-nomode",
    "list-audit-task-finished",
    // 弹层：复用现有 @Preview 真身
    "sheet-mode-switch",
    "sheet-capture-clear",
    "sheet-monitor-mode",
    "sheet-capture",
    "sheet-connect-config",
    "sheet-connect-task",
    "sheet-wps-pbc",
    "sheet-wps-pin-input",
    "sheet-wps-pin-task",
    "sheet-device-detail",
    "sheet-device-handshake-test",
    "sheet-wifi-detail",
    "sheet-audit-task",
    "sheet-wps-audit-task",
    // 补充：弱密码检测历史页
    "page-history",
    // 补充：WPA Hashcat 页面与全部子弹层状态
    "page-hashcat",
    "page-hashcat-empty",
    "sheet-hashcat-preparation-compiling",
    "sheet-hashcat-preparation-failed",
    "sheet-hashcat-input",
    "sheet-hashcat-dictionaries",
    "sheet-hashcat-detail-running",
    "sheet-hashcat-detail-paused",
    "sheet-hashcat-detail-succeeded",
    "sheet-hashcat-detail-exhausted",
    "sheet-hashcat-handshake",
)

@Composable
private fun QaListPage(
    wifiState: WifiState,
    modeState: WifiModeState?,
    submode: NormalWifiSubmode = NormalWifiSubmode.SCAN,
    auditTasks: List<io.github.bszapp.wifitoolbox.contract.task.TrackedTaskState> = emptyList(),
    auditBatch: io.github.bszapp.wifitoolbox.contract.task.TrackedTaskState? = null,
    currentTask: io.github.bszapp.wifitoolbox.contract.task.TaskSnapshot? = null,
) {
    WifiListContent(
        state = qaWifiListPageState(
            wifiState, modeState, submode,
            auditTasks = auditTasks,
            auditBatch = auditBatch,
            currentTask = currentTask,
        ),
        actions = QaWifiListPageActions(),
        modifier = Modifier.fillMaxSize(),
    )
}

@Composable
private fun qaSceneContent(name: String) {
    when (name) {
        HOME_SCENE -> QaHomePage()
        "skeleton" -> Box(modifier = Modifier.fillMaxSize()) {
            Text(text = "渲染环境就绪 · $name")
            TextButton(text = "UI 校验", onClick = {})
        }
        "list-scan" -> QaListPage(qaWifiStateScan(), qaNormalModeState())
        "list-connected" -> QaListPage(qaWifiStateConnected(), qaNormalModeState())
        "list-empty" -> QaListPage(qaWifiStateEmpty(), qaNormalModeState())
        "list-disabled" -> QaListPage(qaWifiStateDisabled(), qaNormalModeState())
        "list-underlying" -> QaListPage(qaWifiStateUnderlying(), qaNormalModeState())
        "list-monitor-idle" -> QaListPage(
            qaWifiStateMonitor(),
            qaMonitorModeState(capturing = false),
        )
        "list-monitor-capturing" -> QaListPage(
            qaWifiStateMonitor(capturing = true),
            qaMonitorModeState(capturing = true),
        )
        "list-audit-dict-running" -> QaListPage(
            qaWifiStateScan(),
            qaNormalModeState(),
            submode = NormalWifiSubmode.PSK_SECURITY_AUDIT,
            auditTasks = listOf(qaPskSecurityAuditTracked()),
        )
        "list-audit-wps-running" -> QaListPage(
            qaWifiStateScan(),
            qaNormalModeState(),
            submode = NormalWifiSubmode.WPS_SECURITY_AUDIT,
            auditBatch = qaWpsAuditTracked(),
            currentTask = qaWpsAuditTracked().snapshot,
        )
        // 生产边界态：服务未就绪（modeState=null）时打开弱密码检测子模式，
        // 与屏幕层判定一致，卡片应显示运行/停止而不是连接。
        "list-audit-nomode" -> QaListPage(
            qaWifiStateScan(),
            null,
            submode = NormalWifiSubmode.PSK_SECURITY_AUDIT,
        )
        // 任务 FAB 空闲态：无任务时也可点击，打开空日志详情；这里展示已结束任务仍可打开。
        "list-audit-task-finished" -> QaListPage(
            qaWifiStateScan(),
            qaNormalModeState(),
            submode = NormalWifiSubmode.PSK_SECURITY_AUDIT,
            auditTasks = listOf(
                qaPskSecurityAuditTracked().let { task ->
                    task.copy(snapshot = task.snapshot.copy(state = TaskExecutionState.FINISHED))
                }
            ),
        )
        "sheet-mode-switch" -> WifiModeSwitchSheetPreview()
        "sheet-capture-clear" -> MonitorCaptureClearSheetPreview()
        "sheet-monitor-mode" -> MonitorModeSheetPreview()
        "sheet-capture" -> MonitorCaptureSheetPreview()
        "sheet-connect-config" -> ConnectWifiTaskSheetConfigPreview()
        "sheet-connect-task" -> ConnectWifiTaskSheetTaskPreview()
        "sheet-wps-pbc" -> WpsPbcTaskSheetPreview()
        "sheet-wps-pin-input" -> WpsPinInputSheetPreview()
        "sheet-wps-pin-task" -> WpsPinTaskSheetPreview()
        "sheet-device-detail" -> MonitorDeviceDetailSheetPreview()
        "sheet-device-handshake-test" -> MonitorDeviceDetailSheetHandshakeTestPreview()
        "sheet-wifi-detail" -> PreviewSheetHost {
            WifiDetailSheet(
                show = true,
                group = qaConnectedGroup(),
                onDismiss = {},
                onDismissFinished = {},
            )
        }
        "sheet-audit-task" -> PreviewSheetHost {
            PskSecurityAuditTaskSheet(
                task = qaPskSecurityAuditTracked(),
                onStop = {},
                onDismiss = {},
            )
        }
        "sheet-wps-audit-task" -> PreviewSheetHost {
            WpsSecurityAuditTaskSheet(
                task = qaWpsAuditTracked(),
                onStop = {},
                onDismiss = {},
            )
        }
        // 弱密码检测历史页
        "page-history" -> PskSecurityAuditHistoryContent(
            history = qaAuditHistory(),
            onInspect = {},
            onDelete = {},
        )
        // WPA Hashcat：整页与全部子弹层状态
        "page-hashcat" -> QaHashcatScreen(page = null)
        "page-hashcat-empty" -> QaHashcatScreen(page = null, empty = true)
        "sheet-hashcat-preparation-compiling" -> PreviewSheetHost {
            QaHashcatScreen(
                page = null,
                precompile = HashcatPrecompileState(show = true, triggerReason = "请先编译内核再执行任务"),
                kernels = qaHashcatKernelsCompiling(),
            )
        }
        "sheet-hashcat-preparation-failed" -> PreviewSheetHost {
            QaHashcatScreen(
                page = null,
                precompile = HashcatPrecompileState(show = true),
                kernels = qaHashcatKernelsFailed(),
            )
        }
        "sheet-hashcat-input" -> PreviewSheetHost {
            QaHashcatScreen(
                page = HashcatSheetPage.INPUT,
                input = listOf(
                    "WPA*01*4913d600f2c8ac9eb5f6a2c4d1e3b7a9*aabbccddeeff*2eb4fdc3a4ff6601*486f6d65*663b97af9e01*2eb4fdc3a4b3fa4d01*8",
                    "WPA*02**aabbccddeeff*2eb4fdc3a4ff6601*6f6666696365*663b97af9e01*2eb4fdc3a4b3fa4d01*2",
                ).joinToString("\n"),
            )
        }
        "sheet-hashcat-dictionaries" -> PreviewSheetHost {
            QaHashcatScreen(
                page = HashcatSheetPage.DICTIONARIES,
                selectedDictionaryIds = setOf("common-wifi-1000", "phone-numbers"),
            )
        }
        "sheet-hashcat-detail-running" -> PreviewSheetHost {
            QaHashcatScreen(page = HashcatSheetPage.DETAIL, taskId = "hashcat-1")
        }
        "sheet-hashcat-detail-paused" -> PreviewSheetHost {
            val tasks = qaHashcatTasks()
            QaHashcatScreen(
                page = HashcatSheetPage.DETAIL,
                taskId = "hashcat-9",
                tasks = listOf(tasks.first().copy(
                    id = "hashcat-9",
                    state = HashcatTaskState.PAUSED,
                    step = "已暂停，恢复文件已保存",
                    speed = 0,
                    stepCompleted = 0,
                    stepTotal = 0,
                    remainingSeconds = null,
                )),
            )
        }
        "sheet-hashcat-detail-succeeded" -> PreviewSheetHost {
            val tasks = qaHashcatTasks()
            QaHashcatScreen(page = HashcatSheetPage.DETAIL, taskId = "hashcat-2", tasks = listOf(tasks[1]))
        }
        "sheet-hashcat-detail-exhausted" -> PreviewSheetHost {
            val tasks = qaHashcatTasks()
            QaHashcatScreen(page = HashcatSheetPage.DETAIL, taskId = "hashcat-4", tasks = listOf(tasks[3]))
        }
        "sheet-hashcat-handshake" -> PreviewSheetHost {
            QaHashcatScreen(
                page = HashcatSheetPage.HANDSHAKE,
                taskId = "hashcat-1",
                handshakeText = listOf(
                    "WPA*01*4913d600f2c8ac9eb5f6a2c4d1e3b7a9*aabbccddeeff*2eb4fdc3a4ff6601*486f6d65*663b97af9e01*2eb4fdc3a4b3fa4d01*8",
                    "WPA*02**aabbccddeeff*2eb4fdc3a4ff6601*6f6666696365*663b97af9e01*2eb4fdc3a4b3fa4d01*2",
                ).joinToString("\n"),
            )
        }
        else -> Box(modifier = Modifier.fillMaxSize()) {
            Text(text = "场景 $name 尚未接线")
        }
    }
}

/** Hashcat 整页渲染；[page] 为 null 时不盖弹层。 */
@Composable
private fun QaHashcatScreen(
    page: HashcatSheetPage?,
    empty: Boolean = false,
    tasks: List<HashcatTaskSnapshot>? = null,
    kernels: HashcatKernelSnapshot? = null,
    precompile: HashcatPrecompileState = HashcatPrecompileState(),
    input: String = "",
    selectedDictionaryIds: Set<String> = emptySet(),
    taskId: String? = null,
    busy: Boolean = false,
    handshakeText: String? = null,
) {
    HashcatScreenContent(
        tasks = tasks ?: if (empty) emptyList() else qaHashcatTasks(),
        connected = true,
        sheet = qaHashcatSheet(page ?: HashcatSheetPage.INPUT, input, selectedDictionaryIds, taskId, busy, handshakeText)
            .copy(show = page != null),
        precompile = precompile,
        dictionaries = qaHashcatDictionaries(),
        kernels = kernels,
        snackbarHostState = remember { SnackbarHostState() },
        actions = QaHashcatScreenActions,
    )
}

private object QaHashcatScreenActions : HashcatScreenActions {
    override fun open() = Unit
    override fun dismiss() = Unit
    override fun input(value: String) = Unit
    override fun setMode(mode: io.github.bszapp.wifitoolbox.contract.hashcat.HashcatMode) = Unit
    override fun next() = Unit
    override fun previous() = Unit
    override fun select(id: String) = Unit
    override fun run() = Unit
    override fun inspect(id: String) = Unit
    override fun retryTask(id: String) = Unit
    override fun reselectDictionaries(id: String) = Unit
    override fun deleteTask(id: String) = Unit
    override fun toggleTask(id: String) = Unit
    override fun viewHandshake(id: String) = Unit
    override fun exportDictionary(id: String) = Unit
    override fun pickFile() = Unit
    override fun openSpeedTest() = Unit
    override fun selectSpeedTestProtocol(protocol: io.github.bszapp.wifitoolbox.contract.hashcat.HashcatSpeedTestProtocol) = Unit
    override fun selectSpeedTestCredential(credential: io.github.bszapp.wifitoolbox.contract.hashcat.HashcatSpeedTestCredential) = Unit
    override fun speedTest() = Unit
    override fun openPrecompile() = Unit
    override fun dismissPrecompile() = Unit
    override fun compileKernels() = Unit
    override fun clearKernels() = Unit
}

fun main(args: Array<String>) = renderQa(args, qaScenes) { name -> qaSceneContent(name) }
