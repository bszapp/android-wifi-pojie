// UI QA 无头渲染器（qbsg 方式）。
// 用法（经 :ui:uiQaRender 任务）:
//   gradle :ui:uiQaRender -PqaArgs="page-home"
//   gradle :ui:uiQaRender -PqaArgs="<场景> [宽] [高] [light|dark|monet-light|monet-dark]"
//   gradle :ui:uiQaRender -PqaArgs="matrix [场景范围] [变体范围]"   // 全矩阵：场景 × 7 变体
// 矩阵范围语法（均以空格分隔）:
//   场景范围：逗号分隔；精确名、通配（*、?）、!排除（仅排除时为全集减去）。
//     例：page-hashcat / sheet-hashcat-* / !sheet-* / page-a,page-b
//   变体范围：逗号分隔；主题名（light、dark、monet-light、monet-dark）或尺寸（412x915、360x740、watch、834x1112）。
//     例：light,dark / 360x740 / light,dark,watch
// 矩阵变体：每场景 4 主题 @412x915 + light @360x740 + light @834x1112 + 方形手表 light @200x200。
package qa

import android.content.res.Configuration
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Density
import androidx.navigationevent.NavigationEventDispatcher
import androidx.navigationevent.NavigationEventDispatcherOwner
import androidx.navigationevent.compose.LocalNavigationEventDispatcherOwner
import com.materialkolor.PaletteStyle
import io.github.bszapp.wifitoolbox.ui.component.LocalQaThemeController
import io.github.bszapp.wifitoolbox.ui.component.LocalSheetPresentationManager
import io.github.bszapp.wifitoolbox.ui.component.SheetPresentationManager
import io.github.bszapp.wifitoolbox.ui.navigation.LocalNavigator
import io.github.bszapp.wifitoolbox.ui.navigation.Route
import io.github.bszapp.wifitoolbox.ui.navigation.rememberNavigator
import io.github.bszapp.wifitoolbox.ui.theme.ColorMode
import io.github.bszapp.wifitoolbox.ui.theme.LocalColorMode
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.swing.Swing
import top.yukonga.miuix.kmp.theme.ColorSchemeMode
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeColorSpec
import top.yukonga.miuix.kmp.theme.ThemeController
import top.yukonga.miuix.kmp.theme.ThemePaletteStyle

private data class QaVariant(val mode: String, val width: Int, val height: Int, val suffix: String? = null)

private val qaVariants = listOf(
    QaVariant("light", 412, 915),
    QaVariant("dark", 412, 915),
    QaVariant("monet-light", 412, 915),
    QaVariant("monet-dark", 412, 915),
    QaVariant("light", 360, 740, suffix = "360x740"),
    QaVariant("light", 834, 1112, suffix = "834x1112"),
    QaVariant("light", 200, 200, suffix = "watch"),
)

internal data class QaPalette(val seed: Int, val style: PaletteStyle)

internal fun qaThemeController(mode: String, palette: QaPalette? = null): ThemeController {
    val scheme = when (mode) {
        "dark" -> ColorSchemeMode.Dark
        "monet-light" -> ColorSchemeMode.MonetLight
        "monet-dark" -> ColorSchemeMode.MonetDark
        else -> ColorSchemeMode.Light
    }
    return ThemeController(
        colorSchemeMode = scheme,
        keyColor = palette?.let { Color(it.seed) },
        paletteStyle = palette?.let { ThemePaletteStyle.valueOf(it.style.name) } ?: ThemePaletteStyle.TonalSpot,
        colorSpec = ThemeColorSpec.Spec2025,
    )
}

private fun qaColorMode(mode: String): ColorMode = when (mode) {
    "dark" -> ColorMode.DARK
    "monet-light" -> ColorMode.MONET_LIGHT
    "monet-dark" -> ColorMode.MONET_DARK
    else -> ColorMode.LIGHT
}

private fun qaConfiguration(variant: QaVariant): Configuration = Configuration().apply {
    screenWidthDp = variant.width
    screenHeightDp = variant.height
    screenLayout = Configuration.SCREENLAYOUT_SIZE_NORMAL or Configuration.SCREENLAYOUT_LONG_NO
    densityDpi = 420
    fontScale = 1f
}

private suspend fun renderOnce(
    name: String,
    variant: QaVariant,
    outputRoot: File,
    palette: QaPalette?,
    sceneContent: @Composable (String) -> Unit,
) {
    val dirLabel = if (variant.suffix == null) variant.mode else "${variant.mode}-${variant.suffix}"
    val output = File(outputRoot, "$name-$dirLabel").apply { mkdirs() }

    val mode = if (palette == null || variant.mode.startsWith("monet-")) variant.mode else "monet-${variant.mode}"
    val controller = qaThemeController(mode, palette)
    val owner = object : NavigationEventDispatcherOwner {
        override val navigationEventDispatcher = NavigationEventDispatcher()
    }
    val scene = ImageComposeScene(
        width = variant.width,
        height = variant.height,
        density = Density(1f, 1f),
        coroutineContext = Dispatchers.Swing,
    ) {
        CompositionLocalProvider(
            LocalNavigationEventDispatcherOwner provides owner,
            LocalQaThemeController provides controller,
            LocalColorMode provides qaColorMode(mode),
            LocalContext provides android.content.Context(),
            LocalConfiguration provides qaConfiguration(variant),
        ) {
            MiuixTheme(controller = controller) {
                if (name.startsWith("list-") || name.startsWith("page-") ||
                    name.startsWith("sheet-hashcat")) {
                    CompositionLocalProvider(
                        LocalSheetPresentationManager provides remember { SheetPresentationManager() },
                        LocalNavigator provides rememberNavigator(Route.Main),
                    ) {
                        sceneContent(name)
                    }
                } else {
                    sceneContent(name)
                }
            }
        }
    }

    // 让布局、背景图层与动画收敛。在下一帧绘制前释放快照，避免持有多份离屏缓冲。
    try {
        var nanos = 1L
        repeat(35) {
            scene.render(nanos).close()
            nanos += 16_666_667L
            delay(3)
        }
        scene.render(nanos).use { snapshot ->
            checkNotNull(snapshot.encodeToData()).use { data ->
                File(output, "frame-0000.png").writeBytes(data.bytes)
            }
        }
    } finally {
        scene.close()
    }
    println("Rendered ${File(output, "frame-0000.png").absolutePath}")
}

internal fun renderQa(
    args: Array<String>,
    qaScenes: List<String>,
    scenePalette: (String) -> QaPalette? = { null },
    sceneContent: @Composable (String) -> Unit,
) = runBlocking(Dispatchers.Swing) {
    val name = args.getOrElse(0) { "matrix" }
    // 输出目录由 uiQaRender 任务注入（qa.outDir），脱离任务直接跑时默认 qa-out/。
    val outputRoot = System.getProperty("qa.outDir")?.let { File(it) } ?: File("qa-out")
    if (name == "matrix") {
        val scenes = selectScenes(qaScenes, if (args.size > 1) args[1].split(',') else emptyList())
        val variants = selectVariants(args.getOrNull(2))
        if (scenes.isEmpty() || variants.isEmpty()) {
            println("Matrix skipped: scenes=${scenes.size} variants=${variants.size}")
            return@runBlocking
        }
        var ok = 0
        val failed = mutableListOf<String>()
        for (scene in scenes) {
            for (variant in variants) {
                try {
                    renderOnce(scene, variant, outputRoot, scenePalette(scene), sceneContent)
                    ok++
                } catch (t: Throwable) {
                    failed += "${scene}-${variant.mode}-${variant.width}x${variant.height}: ${t::class.simpleName}: ${t.message}"
                    t.printStackTrace()
                }
            }
        }
        println("Matrix done: ok=$ok failed=${failed.size} scenes=${scenes.size} variants=${variants.size}")
        failed.forEach { println("FAILED $it") }
    } else {
        val width = args.getOrElse(1) { "412" }.toInt()
        val height = args.getOrElse(2) { "915" }.toInt()
        val mode = args.getOrElse(3) { "light" }
        renderOnce(name, QaVariant(mode, width, height), outputRoot, scenePalette(name), sceneContent)
    }
}

/** 精确名或通配（*、?）匹配。 */
private fun matchGlob(pattern: String, text: String): Boolean {
    if ('*' !in pattern && '?' !in pattern) return pattern == text
    val regex = buildString {
        for (char in pattern) {
            when (char) {
                '*' -> append(".*")
                '?' -> append(".")
                else -> append(Regex.escape(char.toString()))
            }
        }
    }
    return Regex(regex).matches(text)
}

/** 解析场景范围：精确与通配联合选择，!前缀排除（仅排除时取全集）。 */
private fun selectScenes(qaScenes: List<String>, specs: List<String>): List<String> {
    val tokens = specs.map { it.trim() }.filter { it.isNotEmpty() }
    if (tokens.isEmpty()) return qaScenes
    val includes = tokens.filter { !it.startsWith("!") }
    val excludes = tokens.filter { it.startsWith("!") }.map { it.removePrefix("!") }
    if (includes.isNotEmpty()) {
        val unmatched = includes.filter { pattern -> qaScenes.none { matchGlob(pattern, it) } }
        unmatched.forEach { println("Matrix warn: no scene matches '$it'") }
    }
    val pool = if (includes.isEmpty()) qaScenes else qaScenes.filter { scene -> includes.any { matchGlob(it, scene) } }
    return pool.filter { scene -> excludes.none { matchGlob(it, scene) } }
}

/** 解析变体范围：主题名（light、dark、monet-light、monet-dark）只匹配基础尺寸变体；尺寸或后缀名（412x915、360x740、watch、834x1112）匹配对应变体。 */
private fun selectVariants(spec: String?): List<QaVariant> {
    val tokens = spec?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: return qaVariants
    val sizePattern = Regex("\\d+x\\d+")
    val isSizeToken: (String) -> Boolean = { token ->
        sizePattern.matches(token) || token == "watch"
    }
    return qaVariants.filter { variant ->
        tokens.any { token ->
            when {
                isSizeToken(token) -> token == variant.suffix || token == "${variant.width}x${variant.height}"
                else -> token == variant.mode && variant.suffix == null
            }
        }
    }
}
