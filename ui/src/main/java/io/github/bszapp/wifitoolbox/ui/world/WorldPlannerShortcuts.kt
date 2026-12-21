package io.github.bszapp.wifitoolbox.ui.world

import android.content.Context
import android.view.KeyEvent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext

internal enum class PlannerShortcut(val label: String, val defaultToken: String) {
    Undo("撤销", "CTRL+${KeyEvent.KEYCODE_Z}"),
    Redo("重做", "CTRL+${KeyEvent.KEYCODE_Y}"),
    Rotate("旋转", "${KeyEvent.KEYCODE_R}"),
    RotateViewport("旋转视角", "CTRL+${KeyEvent.KEYCODE_R}"),
    Wire("铺设传送带", "${KeyEvent.KEYCODE_E}"),
    Delete("删除", "${KeyEvent.KEYCODE_F}"),
    Cut("剪切", "CTRL+${KeyEvent.KEYCODE_X}"),
    Copy("复制", "CTRL+${KeyEvent.KEYCODE_C}"),
    Paste("粘贴", "CTRL+${KeyEvent.KEYCODE_V}"),
    Placement("放置面板", "${KeyEvent.KEYCODE_P}"),
    Blueprint("蓝图面板", "${KeyEvent.KEYCODE_L}"),
    History("历史面板", "${KeyEvent.KEYCODE_H}"),
    Base("基地面板", "${KeyEvent.KEYCODE_K}"),
    Marquee("批量选择", "${KeyEvent.KEYCODE_X}"),
    Move("移动", "${KeyEvent.KEYCODE_M}"),
    PanUp("向上平移", "${KeyEvent.KEYCODE_W}"),
    PanDown("向下平移", "${KeyEvent.KEYCODE_S}"),
    PanLeft("向左平移", "${KeyEvent.KEYCODE_A}"),
    PanRight("向右平移", "${KeyEvent.KEYCODE_D}"),
}

internal class PlannerShortcutStore private constructor(private val context: Context) {
    private val preferences = context.getSharedPreferences("world_planner_shortcuts", Context.MODE_PRIVATE)
    var bindings by mutableStateOf(PlannerShortcut.entries.associateWith(::read))
        private set

    fun set(action: PlannerShortcut, token: String) {
        preferences.edit().putString(action.name, token).apply()
        bindings = bindings + (action to token)
    }

    private fun read(action: PlannerShortcut): String =
        preferences.getString(action.name, action.defaultToken) ?: action.defaultToken

    companion object {
        fun create(context: Context) = PlannerShortcutStore(context.applicationContext)
    }
}

@Composable
internal fun rememberPlannerShortcutStore(): PlannerShortcutStore {
    val context = LocalContext.current
    return remember(context.applicationContext) { PlannerShortcutStore.create(context) }
}

internal fun shortcutToken(event: KeyEvent): String = buildString {
    if (event.isCtrlPressed) append("CTRL+")
    if (event.isAltPressed) append("ALT+")
    if (event.isShiftPressed) append("SHIFT+")
    if (event.isMetaPressed) append("META+")
    append(event.keyCode)
}

internal fun Map<PlannerShortcut, String>.matches(action: PlannerShortcut, event: KeyEvent): Boolean =
    getValue(action) == shortcutToken(event)

internal fun shortcutLabel(token: String): String {
    val parts = token.split('+')
    val code = parts.last().toIntOrNull() ?: return token
    val key = KeyEvent.keyCodeToString(code).removePrefix("KEYCODE_")
    return (parts.dropLast(1) + key).joinToString("+")
}
