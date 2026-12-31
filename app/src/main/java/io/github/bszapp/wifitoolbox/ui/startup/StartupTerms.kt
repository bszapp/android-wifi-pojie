package io.github.bszapp.wifitoolbox.ui.startup

import android.os.SystemClock
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.Gavel
import androidx.compose.material.icons.rounded.Science
import androidx.compose.material.icons.rounded.Storefront
import androidx.compose.material.icons.rounded.SupportAgent
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.core.app.LocaleManagerCompat

private const val SOURCE_URL = "https://github.com/bszapp/android-wifi-pojie/"
private const val READING_TIME_MS = 5_000L

private enum class TermsPage { Welcome, Usage, Alpha }

private class TermsItem(val icon: ImageVector, val text: AnnotatedString)

private class TermsContent(
    val icon: ImageVector,
    val title: String,
    val description: AnnotatedString,
    val items: List<TermsItem>,
)

@Composable
internal fun StartupTermsGate(
    showTerms: Boolean,
    showAlpha: Boolean,
    onAccept: () -> Unit,
    onAcceptAlpha: () -> Unit,
    content: @Composable () -> Unit,
) {
    var welcomeRead by rememberSaveable { mutableStateOf(false) }
    val page = when {
        showTerms && !welcomeRead -> TermsPage.Welcome
        showTerms -> TermsPage.Usage
        showAlpha -> TermsPage.Alpha
        else -> null
    }
    AnimatedContent(
        targetState = page,
        // 引导页之间共用底部操作栏，只有进出引导时才切换整个界面。
        contentKey = { it != null },
        transitionSpec = { sharedAxisX() },
        label = "startup_terms",
    ) { current ->
        if (current == null) {
            content()
        } else {
            TermsScreen(
                page = current,
                onContinue = when (current) {
                    TermsPage.Welcome -> ({ welcomeRead = true })
                    TermsPage.Usage -> onAccept
                    TermsPage.Alpha -> onAcceptAlpha
                },
            )
        }
    }
}

private fun sharedAxisX() =
    (slideInHorizontally(tween(400)) { it / 10 } + fadeIn(tween(300, delayMillis = 100)))
        .togetherWith(slideOutHorizontally(tween(400)) { -it / 10 } + fadeOut(tween(100)))

@Composable
private fun TermsScreen(page: TermsPage, onContinue: () -> Unit) {
    val context = LocalContext.current
    val chinese = remember(context, LocalConfiguration.current) {
        when (LocaleManagerCompat.getSystemLocales(context)[0]?.language) {
            "zh", "cmn", "yue", "wuu", "nan", "hak", "gan", "hsn" -> true
            else -> false
        }
    }
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        Box(
            modifier = Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(Modifier.widthIn(max = 960.dp).fillMaxSize()) {
                AnimatedContent(
                    targetState = page,
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    transitionSpec = { sharedAxisX() },
                    label = "terms_page",
                ) { current ->
                    TermsPageLayout(termsContent(current, chinese))
                }
                TermsActions(page, chinese, onContinue)
            }
        }
    }
}

@Composable
private fun TermsPageLayout(content: TermsContent) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        if (maxWidth >= 600.dp && maxWidth > maxHeight) {
            Row(
                modifier = Modifier.fillMaxSize().padding(horizontal = 24.dp),
                horizontalArrangement = Arrangement.spacedBy(32.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(
                    Modifier.weight(1f)
                        .verticalScroll(rememberScrollState())
                        .padding(vertical = 24.dp),
                ) {
                    TermsHeader(content)
                }
                Column(
                    Modifier.weight(1f)
                        .verticalScroll(rememberScrollState())
                        .padding(vertical = 24.dp),
                ) {
                    TermsItems(content.items)
                }
            }
        } else {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(
                    Modifier.widthIn(max = 600.dp).fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(start = 24.dp, end = 24.dp, top = 56.dp, bottom = 24.dp),
                ) {
                    TermsHeader(content)
                    Spacer(Modifier.height(32.dp))
                    TermsItems(content.items)
                }
            }
        }
    }
}

@Composable
private fun TermsHeader(content: TermsContent) {
    Icon(
        imageVector = content.icon,
        contentDescription = null,
        modifier = Modifier.size(48.dp),
        tint = MaterialTheme.colorScheme.primary,
    )
    Spacer(Modifier.height(24.dp))
    Text(
        text = content.title,
        modifier = Modifier.semantics { heading() },
        style = MaterialTheme.typography.displaySmall.copy(lineBreak = LineBreak.Heading),
        color = MaterialTheme.colorScheme.onSurface,
    )
    Spacer(Modifier.height(16.dp))
    Text(
        text = content.description,
        style = MaterialTheme.typography.bodyLarge.copy(lineBreak = LineBreak.Paragraph),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun TermsItems(items: List<TermsItem>) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        items.forEachIndexed { index, item ->
            val top = if (index == 0) 24.dp else 4.dp
            val bottom = if (index == items.lastIndex) 24.dp else 4.dp
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(top, top, bottom, bottom),
                color = MaterialTheme.colorScheme.surfaceBright,
            ) {
                Row(
                    modifier = Modifier.padding(20.dp),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Icon(
                        imageVector = item.icon,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        text = item.text,
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyMedium.copy(lineBreak = LineBreak.Paragraph),
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
        }
    }
}

@Composable
private fun termsContent(page: TermsPage, chinese: Boolean): TermsContent {
    val primary = MaterialTheme.colorScheme.primary
    val emphasis = SpanStyle(fontWeight = FontWeight.Bold, color = primary)
    val link = LinkAnnotation.Url(
        SOURCE_URL,
        TextLinkStyles(SpanStyle(color = primary, textDecoration = TextDecoration.Underline)),
    )
    return when (page) {
        TermsPage.Welcome -> TermsContent(
            icon = Icons.Rounded.Wifi,
            title = if (chinese) "欢迎来到WifiToolbox" else "Welcome to WifiToolbox",
            description = buildAnnotatedString {
                if (chinese) {
                    append("WifiToolbox是开源")
                    withStyle(emphasis) { append("免费") }
                    append("的软件，官方没有提供任何形式的付费支持服务，源代码仓库地址在")
                    withLink(link) { append(SOURCE_URL) }
                    append("。")
                } else {
                    append("WifiToolbox is ")
                    withStyle(emphasis) { append("free") }
                    append(" and open source. We do not offer any paid support services. The source code is available at ")
                    withLink(link) { append(SOURCE_URL) }
                    append(".")
                }
            },
            items = listOf(
                TermsItem(
                    Icons.Rounded.Storefront,
                    AnnotatedString(
                        if (chinese) {
                            "近期本应用频繁遭受倒卖现象，且相应卖家仅提供了应用安装包未提供任何其余服务，如果您通过有偿协助等付费方式取得本应用，" +
                                    "在遇到问题时请在与卖家约定的服务框架下，优先向卖家求助。"
                        } else {
                            "Recently, this app has frequently been resold by sellers who provide only the installation package and no other services. " +
                                    "If you paid to obtain this app, including through paid assistance, please contact the seller first for help " +
                                    "with any problems under the terms of your service agreement."
                        },
                    ),
                ),
                TermsItem(
                    Icons.Rounded.SupportAgent,
                    buildAnnotatedString {
                        if (chinese) {
                            append("如果卖家没有提供您预期的服务，")
                            withStyle(emphasis) { append("请退款或通过其它形式积极维护您的合法权益") }
                            append("，也欢迎向作者反馈此类现象。")
                        } else {
                            append("If the seller has not provided the service you expected, ")
                            withStyle(emphasis) { append("request a refund or take other steps to protect your legal rights") }
                            append(". You are also welcome to report such cases to the app's developer.")
                        }
                    },
                ),
            ),
        )

        TermsPage.Usage -> TermsContent(
            icon = Icons.Rounded.VerifiedUser,
            title = if (chinese) "关于应用中破解功能说明" else "Using the WiFi cracking tools",
            description = buildAnnotatedString {
                if (chinese) {
                    append("本应用包含一些用于安全研究、教学演示使用的WiFi破解工具，例如PIN漏洞检测、弱密码检测、抓包+Hashcat等，此类工具使用时")
                    withStyle(emphasis) { append("必须严格遵循当地法律，仅可在自己所有的设备上测试") }
                    append("，不得非法侵入他人网络、干扰他人网络正常功能或窃取网络数据。")
                } else {
                    append("This app includes WiFi cracking tools for security research and teaching demonstrations, " +
                            "such as PIN vulnerability checks, weak password checks and packet capture with Hashcat. ")
                    withStyle(emphasis) { append("You must comply with local laws and test only on devices you own") }
                    append(".")
                }
            },
            items = listOf(
                TermsItem(
                    Icons.Rounded.Gavel,
                    buildAnnotatedString {
                        if (chinese) {
                            append("《中华人民共和国网络安全法》第二十九条明令禁止上述行为。根据《中华人民共和国刑法》第二百八十五条，" +
                                    "违反国家规定，非法获取计算机信息系统数据或非法控制计算机信息系统，情节严重的，可能构成犯罪，")
                            withStyle(emphasis) { append("违规使用需自行承担法律后果") }
                            append("。")
                        } else {
                            append("In the UK, knowingly trying to gain unauthorized access to programs or data can be an offence under the Computer Misuse Act 1990. " +
                                    "In the US, intentionally accessing a protected computer without authorization and obtaining information from it can violate " +
                                    "the Computer Fraud and Abuse Act. ")
                            withStyle(emphasis) { append("You are responsible for the legal consequences of any misuse") }
                            append(".")
                        }
                    },
                ),
            ),
        )

        TermsPage.Alpha -> TermsContent(
            icon = Icons.Rounded.Science,
            title = if (chinese) "Alpha版本说明" else "About the Alpha version",
            description = AnnotatedString(
                if (chinese) {
                    "您当前使用的是Alpha内测版，存在大量不稳定功能和BUG，请在明确了解风险的情况下继续使用，如果您是初次了解此应用建议切换至其他稳定发行版。"
                } else {
                    "You are using an internal Alpha build with many unstable features and bugs. " +
                            "Continue only if you understand the risks. If you are new to this app, we recommend switching to a stable release."
                },
            ),
            items = listOf(
                TermsItem(
                    Icons.Rounded.BugReport,
                    AnnotatedString(
                        if (chinese) {
                            "在Alpha版本中遇到BUG请首先升级到最新构建版本，若问题仍存可以在Github或者群聊中反馈。"
                        } else {
                            "If you encounter a bug in the Alpha version, update to the latest build first. " +
                                    "If the problem persists, you can report it on GitHub or in the group chat."
                        },
                    ),
                ),
            ),
        )
    }
}

@Composable
private fun TermsActions(page: TermsPage, chinese: Boolean, onContinue: () -> Unit) {
    val activity = LocalActivity.current
    val requiresConsent = page == TermsPage.Usage
    var deadline by rememberSaveable(page) { mutableLongStateOf(0L) }
    val progress = remember(page) { mutableFloatStateOf(0f) }
    val ready by remember(page) { derivedStateOf { progress.floatValue >= 1f } }
    LaunchedEffect(page) {
        while (!ready) {
            withFrameNanos {
                val now = SystemClock.elapsedRealtime()
                if (deadline == 0L) deadline = now + READING_TIME_MS
                val remaining = (deadline - now).coerceIn(0L, READING_TIME_MS)
                progress.floatValue = 1f - remaining.toFloat() / READING_TIME_MS
            }
        }
    }
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f)) {
            if (requiresConsent) {
                TextButton(
                    onClick = { activity?.finish() },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(if (chinese) "不同意并退出" else "Decline and exit")
                }
            }
        }
        Spacer(Modifier.width(8.dp))
        Button(
            onClick = onContinue,
            enabled = ready,
            modifier = Modifier.animateContentSize().heightIn(min = 48.dp),
        ) {
            if (!ready) {
                CircularProgressIndicator(
                    progress = { progress.floatValue },
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                    color = LocalContentColor.current,
                    trackColor = MaterialTheme.colorScheme.outlineVariant,
                )
                Spacer(Modifier.width(8.dp))
            }
            Text(
                text = if (requiresConsent) {
                    if (chinese) "同意并继续" else "Agree and continue"
                } else {
                    if (chinese) "知道了" else "Got it"
                },
                textAlign = TextAlign.Center,
            )
        }
    }
}
