package io.github.bszapp.wifitoolbox.ui.world.modules.capture

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import io.github.bszapp.wifitoolbox.ui.component.CommonConfirmationDialog
import io.github.bszapp.wifitoolbox.ui.navigation.LocalNavigator
import io.github.bszapp.wifitoolbox.ui.navigation.Route
import io.github.bszapp.wifitoolbox.ui.theme.isInDarkTheme
import top.yukonga.miuix.kmp.basic.Surface
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.scripta.editor.CodeEditor
import top.yukonga.scripta.editor.CodeEditorController
import top.yukonga.scripta.editor.EditorColors
import top.yukonga.scripta.editor.rememberCodeEditorController

/** 草稿只随本页的ViewModel保留，禁止把文档放进可恢复的界面状态。 */
internal class PcapPasswordDraft : ViewModel() {
    val original = PcapToolSession.passwords.value
    val initialText = original.entries.joinToString("\n") { it.key + "\n" + it.value }
    var controller: CodeEditorController? = null
}

@Composable
internal fun PcapPasswordScreen(draft: PcapPasswordDraft = viewModel()) {
    val navigator = LocalNavigator.current
    val keyboard = LocalSoftwareKeyboardController.current
    val editor = draft.controller ?: rememberCodeEditorController(draft.initialText)
    SideEffect { draft.controller = editor }
    var error by remember(editor.documentVersion) { mutableStateOf<String?>(null) }
    var discard by remember { mutableStateOf(false) }
    fun close() {
        if (navigator.current() == Route.PcapPasswords) {
            keyboard?.hide()
            navigator.pop()
        }
    }
    fun back() {
        if (editor.isModified && editor.getText() != draft.initialText) discard = true else close()
    }
    NavigationBackHandler(
        state = rememberNavigationEventState(NavigationEventInfo.None),
        isBackEnabled = navigator.current() == Route.PcapPasswords && editor.isModified && !discard,
        onBackCompleted = ::back,
    )
    Surface(Modifier.fillMaxSize(), color = MiuixTheme.colorScheme.surface) {
        Column(Modifier.fillMaxSize().navigationBarsPadding().imePadding()) {
            TopAppBar(title = "密码管理", navigationIcon = { CaptureBackButton(::back) }, actions = {
                TextButton(text = "保存", onClick = {
                    error = PcapToolSession.savePasswords(draft.original, editor.getText())
                    if (error == null) close()
                })
            })
            Text("每两行一组，第一行填写SSID，第二行填写密码。所有解析器窗口共享，应用重启后清空。",
                modifier = Modifier.padding(horizontal = 18.dp, vertical = 8.dp),
                style = MiuixTheme.textStyles.body2, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
            error?.let { message ->
                Text(message, modifier = Modifier.padding(horizontal = 18.dp, vertical = 6.dp),
                    style = MiuixTheme.textStyles.body2, color = MiuixTheme.colorScheme.error)
            }
            CodeEditor(controller = editor, modifier = Modifier.fillMaxWidth().weight(1f), autoClosePairs = false,
                colors = if (isInDarkTheme()) EditorColors.Default else EditorColors.Light)
        }
    }
    CommonConfirmationDialog(show = discard, title = "放弃修改？", content = "尚未保存的密码修改将丢失。",
        cancelButtonText = "继续编辑", confirmButtonText = "放弃修改",
        onDismissRequest = { discard = false }, onCancel = { discard = false },
        onConfirm = { discard = false; close() }, onDismissFinished = {})
}
