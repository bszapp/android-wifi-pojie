package io.github.bszapp.wifitoolbox.ui.world.modules.networkInterface

import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview
import io.github.bszapp.wifitoolbox.contract.world.modules.networkInterface.NetworkInterfaceModeOperation
import io.github.bszapp.wifitoolbox.contract.world.modules.networkInterface.NetworkInterfaceModeTarget
import io.github.bszapp.wifitoolbox.ui.component.BlockingLoadingDialog
import io.github.bszapp.wifitoolbox.ui.component.PreviewSheetHost

@Preview(name = "网卡模式切换 · 进行中", showBackground = true, widthDp = 411, heightDp = 891)
@Composable
internal fun WifiModeSwitchSheetPreview() {
    PreviewSheetHost {
        WifiModeSwitchSheet(
            progress = NetworkInterfaceModeOperation(
                target = NetworkInterfaceModeTarget.MONITOR,
                running = true,
                operationId = 3L,
            ),
            onInterrupt = {},
        )
    }
}

/** 始终参与组合；服务保留的切换目标让退出动画期间的文字保持不变。 */
@Composable
internal fun WifiModeSwitchSheet(progress: NetworkInterfaceModeOperation?, onInterrupt: (Long) -> Unit) {
    val message = progress?.target?.let { "正在切换到${it.label}" } ?: "正在切换网卡模式"
    BlockingLoadingDialog(
        visible = progress?.running == true,
        operationId = progress?.operationId ?: 0L,
        text = message,
        interruptionWarning = "强制结束模式切换终端及相关操作，并重新读取网卡实际模式。已执行的命令不会自动回滚。",
        onInterrupt = onInterrupt,
    )
}
