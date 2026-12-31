package io.github.bszapp.wifitoolbox.ui

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.util.Log
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Modifier
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.ui.NavDisplay
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import io.github.bszapp.wifitoolbox.ui.component.bottombar.BottomBarMiuix
import io.github.bszapp.wifitoolbox.ui.component.CommonConfirmationDialog
import io.github.bszapp.wifitoolbox.ui.model.DefaultViewModel
import io.github.bszapp.wifitoolbox.ui.model.MainScreenState
import io.github.bszapp.wifitoolbox.ui.model.rememberMainScreenState
import io.github.bszapp.wifitoolbox.ui.navigation.LocalNavigator
import io.github.bszapp.wifitoolbox.ui.navigation.Route
import io.github.bszapp.wifitoolbox.ui.navigation.rememberNavigator
import io.github.bszapp.wifitoolbox.ui.world.modules.capture.CaptureDetailScreen
import io.github.bszapp.wifitoolbox.ui.world.modules.capture.CaptureScreen
import io.github.bszapp.wifitoolbox.ui.world.modules.capture.PcapToolScreen
import io.github.bszapp.wifitoolbox.ui.world.modules.capture.PcapToolWindow
import io.github.bszapp.wifitoolbox.ui.world.modules.capture.PcapPasswordScreen
import io.github.bszapp.wifitoolbox.ui.world.modules.securityAudit.PskSecurityAuditHistoryScreen
import io.github.bszapp.wifitoolbox.ui.screen.HomeScreen
import io.github.bszapp.wifitoolbox.ui.world.LocalBeltFocusAllowed
import io.github.bszapp.wifitoolbox.ui.world.WorldFunctionsScreen
import io.github.bszapp.wifitoolbox.ui.world.modules.RouterPage
import io.github.bszapp.wifitoolbox.ui.world.modules.RouterDestination
import io.github.bszapp.wifitoolbox.ui.world.WorldRoutesScreen
import io.github.bszapp.wifitoolbox.ui.screen.LogScreen
import io.github.bszapp.wifitoolbox.ui.screen.SettingsScreen
import io.github.bszapp.wifitoolbox.ui.screen.ToolsScreen
import io.github.bszapp.wifitoolbox.ui.world.modules.networkInterface.WifiModeScreen
import io.github.bszapp.wifitoolbox.ui.dictionary.DictionaryScreen
import io.github.bszapp.wifitoolbox.ui.dictionary.DictionaryEditorScreen
import io.github.bszapp.wifitoolbox.ui.dictionary.DictionaryViewModel
import io.github.bszapp.wifitoolbox.ui.screen.settings.ColorPaletteScreen
import io.github.bszapp.wifitoolbox.ui.theme.LocalEnableBlur
import io.github.bszapp.wifitoolbox.ui.theme.LocalEnableFloatingBottomBar
import io.github.bszapp.wifitoolbox.ui.theme.LocalEnableFloatingBottomBarBlur
import io.github.bszapp.wifitoolbox.ui.theme.WifiToolboxDefaultTheme
import io.github.bszapp.wifitoolbox.ui.util.rememberBlurBackdrop
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SnackbarDuration
import top.yukonga.miuix.kmp.basic.SnackbarHost
import top.yukonga.miuix.kmp.basic.SnackbarHostState
import top.yukonga.miuix.kmp.basic.SnackbarResult
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.theme.MiuixTheme
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

private const val TAG = "DefaultUI"

@SuppressLint("UnusedMaterial3ScaffoldPaddingParameter")
@Composable
fun DefaultUI(
    dictionaryViewModel: DictionaryViewModel,
    viewModel: DefaultViewModel = viewModel(),
) {
    val navigator = rememberNavigator(Route.Main)
    val pcapWindow: PcapToolWindow = viewModel(viewModelStoreOwner = LocalActivity.current as ViewModelStoreOwner)
    // NavDisplay只在预测式返回提交时调用onBack。预览、取消和进入子页均不结束会话。
    fun popPage() {
        val leaving = navigator.current()
        navigator.pop()
        if (leaving is Route.PcapParser) pcapWindow.finishPage()
    }
    val dictionaryState = dictionaryViewModel.state
    val sheetPresentation = remember { io.github.bszapp.wifitoolbox.ui.component.SheetPresentationManager() }
    val snackbarHostState = remember { SnackbarHostState() }
    val context = LocalContext.current
    val confirmationDialogs by
        viewModel.confirmationDialogs.collectAsStateWithLifecycle()
    val containerState by viewModel.containerState.collectAsStateWithLifecycle()

    LaunchedEffect(viewModel, snackbarHostState, context) {
        coroutineScope {
            viewModel.errors.collect { error ->
                // 每条错误使用独立协程进入 MIUIX SnackbarHostState，允许同时排队/堆叠显示。
                launch {
                    Log.e(
                        TAG,
                        "收到 App 统一错误广播：${error.message}\n${error.details}",
                    )
                    val result = snackbarHostState.showSnackbar(
                        message = error.message,
                        actionLabel = "复制",
                        duration = SnackbarDuration.Long,
                    )
                    if (result == SnackbarResult.ActionPerformed) {
                        val clipboard =
                            context.getSystemService(ClipboardManager::class.java)
                        clipboard?.setPrimaryClip(
                            ClipData.newPlainText(
                                "Wi-Fi Toolbox 错误详情",
                                error.details,
                            ),
                        )
                    }
                }
            }
        }
    }

    WifiToolboxDefaultTheme {
        CompositionLocalProvider(
            LocalNavigator provides navigator,
            io.github.bszapp.wifitoolbox.ui.component.LocalSheetPresentationManager provides sheetPresentation,
        ) {
            Scaffold(
                modifier = Modifier.fillMaxSize(),
                contentWindowInsets = WindowInsets(0, 0, 0, 0),
            ) {
                Box(modifier = Modifier.fillMaxSize()) {
                    NavDisplay(
                        backStack = navigator.backStack,
                        entryDecorators = listOf(
                            rememberSaveableStateHolderNavEntryDecorator(),
                            rememberViewModelStoreNavEntryDecorator(),
                        ),
                        onBack = ::popPage,
                        entryProvider = entryProvider {
                            entry<Route.Main> {
                                MainPager(
                                    viewModel = viewModel,
                                    snackbarHostState = snackbarHostState,
                                )
                            }
                            entry<Route.ColorPalette> { ColorPaletteScreen() }
                            entry<Route.About> { io.github.bszapp.wifitoolbox.ui.about.MiuixAboutScreen() }
                            entry<Route.WifiQrScanner> {
                                io.github.bszapp.wifitoolbox.ui.screen.WifiQrScannerScreen(
                                    controller = viewModel.wifiQrCamera,
                                    onNetwork = { network ->
                                        if (navigator.current() == Route.WifiQrScanner) {
                                            viewModel.acceptWifiQrNetwork(network)
                                            navigator.pop()
                                        }
                                    },
                                )
                            }
                            entry<Route.Resources> { DictionaryScreen(dictionaryState) }
                            entry<Route.DictionaryEditor> { DictionaryEditorScreen(dictionaryState) }
                            entry<Route.Log> {
                                LogScreen(
                                    viewModel = viewModel,
                                    snackbarHostState = snackbarHostState,
                                )
                            }
                            entry<RouterPage> { page -> RouterDestination(viewModel.world, page) }
                            entry<Route.WifiMode> { WifiModeScreen(viewModel) }
                            entry<Route.PcapParser> { route ->
                                // 已出栈的页面在退出动画期间仍会重组，继续持有其原来的显示快照。
                                val tool = remember(route, pcapWindow) { pcapWindow.tool() }
                                PcapToolScreen(tool, onBack = { if (navigator.current() == route) popPage() })
                            }
                            entry<Route.PcapPasswords> { PcapPasswordScreen() }
                            entry<Route.Capture> { route ->
                                val local = if (route.module == null) remember(route, pcapWindow) { pcapWindow.tool() } else null
                                CaptureScreen(route.bssid, route.deviceMac, route.module, local = local)
                            }
                            entry<Route.CaptureDetail> { route ->
                                val local = if (route.moduleId == null) remember(route, pcapWindow) { pcapWindow.tool() } else null
                                CaptureDetailScreen(route, local = local)
                            }
                            entry<Route.WpaHashcat> { io.github.bszapp.wifitoolbox.ui.hashcat.HashcatScreen(snackbarHostState = snackbarHostState) }
                            entry<Route.PskSecurityAuditHistory> { route ->
                                PskSecurityAuditHistoryScreen(route, viewModel.world) { title, content, confirmed ->
                                    viewModel.showConfirmationDialog(
                                        title = title,
                                        content = content,
                                        onConfirmed = confirmed,
                                    )
                                }
                            }
                            entry<Route.HashcatRun> { route -> io.github.bszapp.wifitoolbox.ui.hashcat.HashcatScreen(
                                snackbarHostState = snackbarHostState, initialHandshake = route.handshake) }
                        },
                    )

                    io.github.bszapp.wifitoolbox.ui.screen.settings.ContainerProgressSheet(
                        state = containerState,
                        onInterrupt = viewModel::interruptContainer,
                    )
                    confirmationDialogs.forEach { dialog ->
                        key(dialog.id) {
                            CommonConfirmationDialog(
                                show = dialog.show,
                                title = dialog.title,
                                content = dialog.content,
                                cancelButtonText = dialog.cancelButtonText,
                                confirmButtonText = dialog.confirmButtonText,
                                onDismissRequest = {
                                    viewModel.dismissConfirmationDialog(dialog.id)
                                },
                                onCancel = {
                                    viewModel.cancelConfirmationDialog(dialog.id)
                                },
                                onConfirm = {
                                    viewModel.confirmConfirmationDialog(dialog.id)
                                },
                                onDismissFinished = {
                                    viewModel.confirmationDialogDismissFinished(dialog.id)
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MainPager(
    viewModel: DefaultViewModel,
    snackbarHostState: SnackbarHostState,
) {
    val navigator = LocalNavigator.current
    val pagerState = rememberPagerState(pageCount = { 5 })
    val mainState = rememberMainScreenState(pagerState)
    val enableBlur = LocalEnableBlur.current
    val enableFloatingBottomBar = LocalEnableFloatingBottomBar.current
    val enableFloatingBottomBarBlur = LocalEnableFloatingBottomBarBlur.current
    val surfaceColor = MiuixTheme.colorScheme.surface
    val blurBackdrop = rememberBlurBackdrop(enableBlur)
    val backdrop = rememberLayerBackdrop {
        drawRect(surfaceColor)
        drawContent()
    }

    val currentPage = mainState.pagerState.currentPage
    LaunchedEffect(currentPage) {
        mainState.syncPage()
    }

    MainScreenBackHandler(mainState = mainState, navigator = navigator)

    val pagerContent = @Composable { bottomInnerPadding: androidx.compose.ui.unit.Dp ->
        Box(modifier = if (blurBackdrop != null) Modifier.layerBackdrop(blurBackdrop) else Modifier) {
            HorizontalPager(
                modifier = Modifier
                    .then(if (enableFloatingBottomBar && enableFloatingBottomBarBlur) Modifier.layerBackdrop(backdrop) else Modifier),
                state = mainState.pagerState,
                beyondViewportPageCount = 4,
            ) { page ->
                when (page) {
                    0 -> HomeScreen(viewModel = viewModel, bottomInnerPadding = bottomInnerPadding)
                    1 -> {
                        // 预加载或跨页滚动时，画布获取焦点会把分页器拉回路由页。
                        val focusAllowed = navigator.current() == Route.Main &&
                            pagerState.settledPage == page && !pagerState.isScrollInProgress
                        CompositionLocalProvider(LocalBeltFocusAllowed provides focusAllowed) {
                            WorldRoutesScreen(viewModel.world, bottomInnerPadding)
                        }
                    }
                    2 -> {
                        val qr by viewModel.scannedWifiNetwork.collectAsStateWithLifecycle()
                        WorldFunctionsScreen(
                            viewModel.world, bottomInnerPadding, currentPage == 2, qr,
                            viewModel::consumeWifiQrNetwork,
                            onScanQr = { navigator.push(Route.WifiQrScanner) },
                        )
                    }
                    3 -> ToolsScreen(bottomInnerPadding = bottomInnerPadding)
                    4 -> SettingsScreen(viewModel = viewModel, bottomInnerPadding = bottomInnerPadding)
                }
            }
        }
    }

    val bottomBar = @Composable {
        Box(modifier = Modifier.fillMaxWidth()) {
            BottomBarMiuix(
                mainState = mainState,
                blurBackdrop = blurBackdrop,
                backdrop = backdrop,
                modifier = Modifier.align(Alignment.BottomCenter),
            )
        }
    }

    Scaffold(
        bottomBar = bottomBar,
        snackbarHost = {
            SnackbarHost(state = snackbarHostState)
        },
    ) { innerPadding ->
        pagerContent(innerPadding.calculateBottomPadding())
    }
}

@Composable
private fun MainScreenBackHandler(
    mainState: MainScreenState,
    navigator: io.github.bszapp.wifitoolbox.ui.navigation.Navigator,
) {
    val navEventState = rememberNavigationEventState(NavigationEventInfo.None)
    NavigationBackHandler(
        state = navEventState,
        isBackEnabled = navigator.current() is Route.Main && navigator.backStackSize() == 1 && mainState.selectedPage != 0,
        onBackCompleted = { mainState.animateToPage(0) },
    )
}
