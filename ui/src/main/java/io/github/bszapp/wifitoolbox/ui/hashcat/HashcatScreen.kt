package io.github.bszapp.wifitoolbox.ui.hashcat

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import top.yukonga.miuix.kmp.basic.SnackbarHostState

@Composable
fun HashcatScreen(snackbarHostState: SnackbarHostState, viewModel: HashcatViewModel = viewModel(), initialHandshake: String? = null) {
    val tasks by viewModel.history.collectAsStateWithLifecycle()
    val connected by viewModel.connected.collectAsStateWithLifecycle()
    val sheet by viewModel.sheet.collectAsStateWithLifecycle()
    val precompile by viewModel.precompile.collectAsStateWithLifecycle()
    val dictionaries by viewModel.dictionaries.collectAsStateWithLifecycle()
    val kernels by viewModel.kernels.collectAsStateWithLifecycle()
    LaunchedEffect(initialHandshake) { initialHandshake?.let(viewModel::openIncoming) }
    LaunchedEffect(viewModel, snackbarHostState) {
        viewModel.notices.collect { message ->
            snackbarHostState.showSnackbar(message)
        }
    }
    val pickFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let(viewModel::readFile)
    }
    var pendingExportTaskId by remember { mutableStateOf<String?>(null) }
    val exportDictionaryLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        val taskId = pendingExportTaskId
        pendingExportTaskId = null
        if (uri != null && taskId != null) {
            viewModel.exportDictionary(taskId, uri)
        }
    }
    HashcatScreenContent(
        tasks = tasks,
        connected = connected,
        sheet = sheet,
        precompile = precompile,
        dictionaries = dictionaries,
        kernels = kernels,
        snackbarHostState = snackbarHostState,
        actions = object : HashcatScreenActions {
            override fun open() = viewModel.open()
            override fun dismiss() = viewModel.dismiss()
            override fun input(value: String) = viewModel.input(value)
            override fun setMode(mode: io.github.bszapp.wifitoolbox.contract.hashcat.HashcatMode) = viewModel.setMode(mode)
            override fun next() = viewModel.next()
            override fun previous() = viewModel.previous()
            override fun select(id: String) = viewModel.select(id)
            override fun run() = viewModel.run()
            override fun inspect(id: String) = viewModel.inspect(id)
            override fun retryTask(id: String) = viewModel.retryTask(id)
            override fun reselectDictionaries(id: String) = viewModel.reselectDictionaries(id)
            override fun deleteTask(id: String) = viewModel.deleteTask(id)
            override fun toggleTask(id: String) = viewModel.toggleTask(id)
            override fun viewHandshake(id: String) = viewModel.viewHandshake(id)
            override fun exportDictionary(id: String) {
                pendingExportTaskId = id
                exportDictionaryLauncher.launch("hashcat-dictionary-${id.take(8)}.txt")
            }
            override fun pickFile() = pickFile.launch(arrayOf("*/*"))
            override fun openSpeedTest() = viewModel.openSpeedTest()
            override fun selectSpeedTestProtocol(protocol: io.github.bszapp.wifitoolbox.contract.hashcat.HashcatSpeedTestProtocol) =
                viewModel.selectSpeedTestProtocol(protocol)
            override fun selectSpeedTestCredential(credential: io.github.bszapp.wifitoolbox.contract.hashcat.HashcatSpeedTestCredential) =
                viewModel.selectSpeedTestCredential(credential)
            override fun speedTest() = viewModel.speedTest()
            override fun openPrecompile() = viewModel.openPrecompile()
            override fun dismissPrecompile() = viewModel.dismissPrecompile()
            override fun compileKernels() = viewModel.compileKernels()
            override fun clearKernels() = viewModel.clearKernels()
        },
    )
}
