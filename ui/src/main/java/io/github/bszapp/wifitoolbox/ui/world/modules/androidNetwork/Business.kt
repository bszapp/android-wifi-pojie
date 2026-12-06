package io.github.bszapp.wifitoolbox.ui.world.modules.androidNetwork

import androidx.compose.runtime.Composable
import top.yukonga.miuix.kmp.basic.TextButton

@Composable
internal fun AndroidNetworkRouteActions(busy: Boolean, remove: () -> Unit) {
    TextButton(text = "请求删除映射", enabled = !busy, onClick = remove)
}
