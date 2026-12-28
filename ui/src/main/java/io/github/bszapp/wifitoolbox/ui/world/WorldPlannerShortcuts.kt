package io.github.bszapp.wifitoolbox.ui.world

import android.view.KeyEvent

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
    Placement("放置模式", "${KeyEvent.KEYCODE_P}"),
    Blueprint("蓝图面板", "${KeyEvent.KEYCODE_L}"),
    History("历史面板", "${KeyEvent.KEYCODE_H}"),
    Base("定位协议核心", "${KeyEvent.KEYCODE_K}"),
    Marquee("批量选择", "${KeyEvent.KEYCODE_X}"),
    Move("移动", "${KeyEvent.KEYCODE_M}"),
    PanUp("向上平移", "${KeyEvent.KEYCODE_W}"),
    PanDown("向下平移", "${KeyEvent.KEYCODE_S}"),
    PanLeft("向左平移", "${KeyEvent.KEYCODE_A}"),
    PanRight("向右平移", "${KeyEvent.KEYCODE_D}"),
}

internal val plannerShortcuts = PlannerShortcut.entries.associateWith { it.defaultToken }

private fun shortcutToken(event: KeyEvent): String = buildString {
    if (event.isCtrlPressed) append("CTRL+")
    if (event.isAltPressed) append("ALT+")
    if (event.isShiftPressed) append("SHIFT+")
    if (event.isMetaPressed) append("META+")
    append(event.keyCode)
}

internal fun Map<PlannerShortcut, String>.matches(action: PlannerShortcut, event: KeyEvent): Boolean =
    getValue(action) == shortcutToken(event)
