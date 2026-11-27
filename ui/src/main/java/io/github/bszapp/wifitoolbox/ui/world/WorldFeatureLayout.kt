package io.github.bszapp.wifitoolbox.ui.world

import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.add
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Inbox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.bszapp.wifitoolbox.ui.component.ListPopupDefaults
import io.github.bszapp.wifitoolbox.ui.screen.old.ListPageMenuContent
import io.github.bszapp.wifitoolbox.ui.screen.old.ListPageMenuOption
import io.github.bszapp.wifitoolbox.ui.screen.old.ListToolbarAction
import io.github.bszapp.wifitoolbox.ui.theme.LocalEnableBlur
import io.github.bszapp.wifitoolbox.ui.util.BlurredBar
import io.github.bszapp.wifitoolbox.ui.util.rememberBlurBackdrop
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.PopupPositionProvider
import top.yukonga.miuix.kmp.basic.PullToRefresh
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SnackbarHost
import top.yukonga.miuix.kmp.basic.SnackbarHostState
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.basic.rememberPullToRefreshState
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.extended.MoreCircle
import top.yukonga.miuix.kmp.overlay.OverlayListPopup
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.MiuixTheme.colorScheme
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.utils.scrollEndHaptic

@Composable
internal fun WorldFeatureMenu(options: List<ListPageMenuOption>) {
    WorldToolbarMenu(MiuixIcons.MoreCircle, "切换功能", options)
}

@Composable
internal fun WorldToolbarMenu(icon: ImageVector, label: String, options: List<ListPageMenuOption>) {
    Box {
        var show by remember { mutableStateOf(false) }
        OverlayListPopup(show = show, popupPositionProvider = ListPopupDefaults.MenuPositionProvider,
            alignment = PopupPositionProvider.Align.TopEnd, onDismissRequest = { show = false }) {
            ListPageMenuContent(listOf(options), onSelected = { show = false })
        }
        IconButton(onClick = { show = true }, enabled = options.isNotEmpty(), holdDownState = show) {
            Icon(icon, label, tint = colorScheme.onSurface)
        }
    }
}

@Composable
internal fun WorldToolbarButton(action: ListToolbarAction, enabled: Boolean, onClick: () -> Unit) {
    IconButton(onClick = onClick, enabled = enabled) {
        Icon(action.icon, action.description, tint = colorScheme.onSurface)
    }
}

@Composable
internal fun WorldFeatureLayout(
    title: String, bottom: Dp, navigation: @Composable () -> Unit, actions: @Composable () -> Unit,
    refreshing: Boolean, refresh: () -> Unit, floating: @Composable BoxScope.() -> Unit = {},
    snackbarHostState: SnackbarHostState? = null,
    content: @Composable (Modifier, PaddingValues) -> Unit,
) {
    val pullState = rememberPullToRefreshState()
    val scrollBehavior = MiuixScrollBehavior()
    val backdrop = rememberBlurBackdrop(LocalEnableBlur.current)
    val barColor = if (backdrop != null) Color.Transparent else colorScheme.surface
    Scaffold(snackbarHost = {
        snackbarHostState?.let { SnackbarHost(state = it) }
    }, topBar = {
        BlurredBar(backdrop) {
            TopAppBar(title = title, color = barColor, navigationIcon = navigation, actions = { actions() },
                scrollBehavior = scrollBehavior)
        }
    }, contentWindowInsets = WindowInsets.systemBars.add(WindowInsets.displayCutout).only(WindowInsetsSides.Horizontal)) { padding ->
        val layoutDirection = LocalLayoutDirection.current
        PullToRefresh(isRefreshing = refreshing, pullToRefreshState = pullState, onRefresh = refresh,
            refreshTexts = listOf("下拉刷新", "松开刷新", "正在刷新", "刷新完成"),
            contentPadding = PaddingValues(top = padding.calculateTopPadding() + 6.dp, bottom = bottom)) {
            Box(Modifier.fillMaxSize().let { if (backdrop != null) it.layerBackdrop(backdrop) else it }) {
                content(Modifier.fillMaxSize().scrollEndHaptic().overScrollVertical().nestedScroll(scrollBehavior.nestedScrollConnection),
                    PaddingValues(start = padding.calculateStartPadding(layoutDirection) + 12.dp,
                        end = padding.calculateEndPadding(layoutDirection) + 12.dp,
                        top = padding.calculateTopPadding() + 14.dp, bottom = bottom + 8.dp))
                floating()
            }
        }
    }
}

@Composable
internal fun WorldEmptyContent(
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier,
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(
                imageVector = Icons.Rounded.Inbox,
                contentDescription = null,
                modifier = Modifier.size(96.dp),
                tint = MiuixTheme.colorScheme.dividerLine,
            )
            Spacer(Modifier.height(12.dp))
            Text(
                text = "空空如也",
                style = MiuixTheme.textStyles.body1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
        }
    }
}

