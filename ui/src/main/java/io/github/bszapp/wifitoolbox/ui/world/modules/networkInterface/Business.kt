package io.github.bszapp.wifitoolbox.ui.world.modules.networkInterface

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import io.github.bszapp.wifitoolbox.contract.world.WorldModule
import io.github.bszapp.wifitoolbox.contract.world.modules.networkInterface.CreateInterfaceAction
import io.github.bszapp.wifitoolbox.contract.world.modules.networkInterface.DeleteInterfaceAction
import io.github.bszapp.wifitoolbox.contract.world.modules.networkInterface.InterfaceModeAction
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.window.WindowDialog

@Composable
internal fun NetworkInterfaceRouteActions(
    module: WorldModule,
    busy: Boolean,
    submit: (WorldAction, String, String) -> Unit,
) {
    var show by remember(module.id) { mutableStateOf(false) }
    var name by remember(module.id) { mutableStateOf("") }
    var confirmDelete by remember(module.id) { mutableStateOf(false) }
    TextButton(text = "管理接口", onClick = { show = true })
    WindowDialog(show = show, title = module.name, onDismissRequest = { show = false }) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            TextField(value = name, onValueChange = { name = it.take(15) }, label = "新接口名称",
                modifier = Modifier.fillMaxWidth())
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                TextButton(text = "新增managed", enabled = name.isNotBlank() && !busy,
                    onClick = { submit(CreateInterfaceAction, name, "managed"); show = false })
                TextButton(text = "新增monitor", enabled = name.isNotBlank() && !busy,
                    onClick = { submit(CreateInterfaceAction, name, "monitor"); show = false })
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                TextButton(text = "切换managed", enabled = !busy,
                    onClick = { submit(InterfaceModeAction, "", "managed"); show = false })
                TextButton(text = "切换monitor", enabled = !busy,
                    onClick = { submit(InterfaceModeAction, "", "monitor"); show = false })
            }
            TextButton(text = if (confirmDelete) "确认请求删除接口" else "请求删除接口",
                enabled = !busy, onClick = {
                    if (confirmDelete) { submit(DeleteInterfaceAction, "", ""); show = false }
                    else confirmDelete = true
                })
        }
    }
}
