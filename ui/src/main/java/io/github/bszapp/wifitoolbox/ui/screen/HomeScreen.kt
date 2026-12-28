package io.github.bszapp.wifitoolbox.ui.screen

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.bszapp.wifitoolbox.ui.model.DefaultViewModel

@Composable
fun HomeScreen(
    viewModel: DefaultViewModel = viewModel(),
    bottomInnerPadding: Dp = 0.dp,
) {
    val serviceInfo by viewModel.startup.serviceInfo.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val appName = remember(context) {
        context.applicationInfo.loadLabel(context.packageManager).toString()
    }

    HomeScreenContent(
        appName = appName,
        serviceInfo = serviceInfo,
        bottomInnerPadding = bottomInnerPadding,
        onStop = { exit -> viewModel.startup.stop(exit) },
    )
}
