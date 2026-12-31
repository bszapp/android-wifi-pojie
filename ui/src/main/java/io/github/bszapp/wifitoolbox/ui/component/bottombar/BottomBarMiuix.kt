package io.github.bszapp.wifitoolbox.ui.component.bottombar

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.bszapp.wifitoolbox.ui.component.FloatingBottomBar
import io.github.bszapp.wifitoolbox.ui.component.FloatingBottomBarItem
import io.github.bszapp.wifitoolbox.ui.model.MainScreenState
import io.github.bszapp.wifitoolbox.ui.theme.LocalEnableFloatingBottomBar
import io.github.bszapp.wifitoolbox.ui.theme.LocalEnableFloatingBottomBarBlur
import io.github.bszapp.wifitoolbox.ui.util.BlurredBar
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.NavigationBar
import top.yukonga.miuix.kmp.basic.NavigationBarItem
import top.yukonga.miuix.kmp.basic.NavigationItem
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.blur.Backdrop
import top.yukonga.miuix.kmp.blur.LayerBackdrop
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.HomeRepairService
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.Cottage
import androidx.compose.material.icons.rounded.Podcasts
import androidx.compose.material.icons.rounded.Settings
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
fun BottomBarMiuix(
    mainState: MainScreenState,
    blurBackdrop: LayerBackdrop?,
    backdrop: Backdrop,
    modifier: Modifier = Modifier,
) {
    val enableFloatingBottomBar = LocalEnableFloatingBottomBar.current
    val enableFloatingBottomBarBlur = LocalEnableFloatingBottomBarBlur.current
    val items = BottomBarDestination.entries.map { destination ->
        NavigationItem(label = destination.label, icon = destination.icon)
    }

    io.github.bszapp.wifitoolbox.ui.component.ImmediateContent(
        targetState = enableFloatingBottomBar,
        modifier = modifier,
        label = "navigation-bar-style",
    ) { useFloatingBottomBar ->
    if (!useFloatingBottomBar) {
        BlurredBar(blurBackdrop) {
            NavigationBar(
                color = if (blurBackdrop != null) Color.Transparent else MiuixTheme.colorScheme.surface,
            ) {
                items.forEachIndexed { index, item ->
                    NavigationBarItem(
                        modifier = Modifier.weight(1f),
                        icon = item.icon,
                        label = item.label,
                        selected = mainState.selectedPage == index,
                        onClick = { mainState.animateToPage(index) },
                    )
                }
            }
        }
    } else {
        FloatingBottomBar(
            modifier = Modifier
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                .padding(horizontal = 16.dp)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {},
                )
                .padding(bottom = 12.dp + WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()),
            selectedIndex = { mainState.selectedPage },
            onSelected = { mainState.animateToPage(it) },
            backdrop = backdrop,
            tabsCount = items.size,
            isBlurEnabled = enableFloatingBottomBarBlur,
        ) {
            items.forEachIndexed { index, item ->
                FloatingBottomBarItem(
                    onClick = { mainState.animateToPage(index) },
                ) {
                    Icon(
                        imageVector = item.icon,
                        contentDescription = item.label,
                        tint = MiuixTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = item.label,
                        fontSize = 11.sp,
                        lineHeight = 14.sp,
                        color = MiuixTheme.colorScheme.onSurface,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Visible,
                    )
                }
            }
        }
    }
    }
}

private enum class BottomBarDestination(
    val label: String,
    val icon: ImageVector,
) {
    Home("主页", Icons.Rounded.Cottage),
    Routes("路由", Icons.Rounded.Podcasts),
    Functions("功能", Icons.Rounded.Apps),
    Tools("工具", Icons.Rounded.HomeRepairService),
    Setting("设置", Icons.Rounded.Settings),
}
