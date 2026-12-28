package qa

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import io.github.bszapp.wifitoolbox.contract.startup.StartupInfo
import io.github.bszapp.wifitoolbox.contract.startup.StartupMode
import io.github.bszapp.wifitoolbox.ui.component.bottombar.BottomBarMiuix
import io.github.bszapp.wifitoolbox.ui.model.rememberMainScreenState
import io.github.bszapp.wifitoolbox.ui.screen.HomeScreenContent
import io.github.bszapp.wifitoolbox.ui.theme.LocalEnableBlur
import io.github.bszapp.wifitoolbox.ui.theme.LocalEnableFloatingBottomBar
import io.github.bszapp.wifitoolbox.ui.theme.LocalEnableFloatingBottomBarBlur
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.shader.isRenderEffectSupported
import top.yukonga.miuix.kmp.shader.isRuntimeShaderSupported
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal const val HOME_SCENE = "page-home"

object QaHome {
    @JvmStatic
    fun main(args: Array<String>) = renderQa(args, listOf(HOME_SCENE)) { QaHomePage() }
}

private val qaServiceInfo = StartupInfo(
    trustedUid = 10123,
    trustedUidText = "uid=10123",
    startupMode = StartupMode.ROOT.name,
    versionName = "3.1.0-Alpha.9",
    versionCode = 3L,
    serviceUid = 0,
    serviceUidText = "uid=0(root)",
    servicePid = 24816,
)

@Composable
internal fun QaHomePage() {
    QaGlassScaffold { bottomPadding ->
        HomeScreenContent(
            appName = "wifi工具箱",
            serviceInfo = qaServiceInfo,
            bottomInnerPadding = bottomPadding,
            onStop = {},
        )
    }
}

/** 只录制页面内容供悬浮底栏折射，避免把底栏自身录入背景。 */
@Composable
internal fun QaGlassScaffold(content: @Composable (Dp) -> Unit) {
    check(isRenderEffectSupported() && isRuntimeShaderSupported()) { "当前QA后端无法渲染液态玻璃" }
    CompositionLocalProvider(
        LocalEnableBlur provides true,
        LocalEnableFloatingBottomBar provides true,
        LocalEnableFloatingBottomBarBlur provides true,
    ) {
        val mainState = rememberMainScreenState(rememberPagerState(pageCount = { 5 }))
        val surface = MiuixTheme.colorScheme.surface
        val backdrop = rememberLayerBackdrop {
            drawRect(surface)
            drawContent()
        }
        Scaffold(
            bottomBar = {
                Box(Modifier.fillMaxWidth()) {
                    BottomBarMiuix(
                        mainState = mainState,
                        blurBackdrop = null,
                        backdrop = backdrop,
                        modifier = Modifier.align(Alignment.BottomCenter),
                    )
                }
            },
        ) { innerPadding ->
            Box(Modifier.fillMaxSize().layerBackdrop(backdrop)) {
                content(innerPadding.calculateBottomPadding())
            }
        }
    }
}
