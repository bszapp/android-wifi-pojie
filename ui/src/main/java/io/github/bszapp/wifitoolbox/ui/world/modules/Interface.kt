package io.github.bszapp.wifitoolbox.ui.world.modules

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import io.github.bszapp.wifitoolbox.contract.world.IWorldController
import io.github.bszapp.wifitoolbox.contract.world.ModuleKind
import io.github.bszapp.wifitoolbox.contract.world.WorldModule
import io.github.bszapp.wifitoolbox.contract.world.WorldConfiguration
import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import io.github.bszapp.wifitoolbox.contract.world.WorldSnapshot
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.CaptureKind
import io.github.bszapp.wifitoolbox.contract.world.modules.cardManager.CardManagerKind
import io.github.bszapp.wifitoolbox.contract.world.modules.connection.ConnectionKind
import io.github.bszapp.wifitoolbox.contract.world.modules.scanner.ScannerKind
import io.github.bszapp.wifitoolbox.contract.world.modules.securityAudit.SecurityAuditKind
import io.github.bszapp.wifitoolbox.contract.world.modules.ControlValveModule
import io.github.bszapp.wifitoolbox.contract.world.modules.FilterModule
import io.github.bszapp.wifitoolbox.contract.world.modules.JunctionModule
import io.github.bszapp.wifitoolbox.contract.world.modules.logicCalculator.LogicCalculatorModule
import io.github.bszapp.wifitoolbox.contract.world.modules.logicGenerator.LogicGeneratorModule
import io.github.bszapp.wifitoolbox.contract.world.modules.LogisticsBridgeModule
import io.github.bszapp.wifitoolbox.contract.world.modules.OneWayValveModule
import io.github.bszapp.wifitoolbox.ui.model.WifiQrNetwork
import io.github.bszapp.wifitoolbox.ui.world.modules.capture.CaptureModuleUi
import io.github.bszapp.wifitoolbox.ui.world.modules.cardManager.CardManagerModuleUi
import io.github.bszapp.wifitoolbox.ui.world.modules.connection.ConnectionModuleUi
import io.github.bszapp.wifitoolbox.ui.world.modules.scanner.ScannerModuleUi
import io.github.bszapp.wifitoolbox.ui.world.modules.securityAudit.SecurityAuditModuleUi
import io.github.bszapp.wifitoolbox.ui.world.modules.controlValve.ControlValveModuleUi
import io.github.bszapp.wifitoolbox.ui.world.modules.filter.FilterModuleUi
import io.github.bszapp.wifitoolbox.ui.world.modules.junction.JunctionModuleUi
import io.github.bszapp.wifitoolbox.ui.world.modules.logicCalculator.LogicCalculatorModuleUi
import io.github.bszapp.wifitoolbox.ui.world.modules.logicGenerator.LogicGeneratorModuleUi
import io.github.bszapp.wifitoolbox.ui.world.modules.logisticsBridge.LogisticsBridgeModuleUi
import io.github.bszapp.wifitoolbox.ui.world.modules.oneWayValve.OneWayValveModuleUi

data class WorldModuleEditorPresentation(
    val name: String?,
    val caption: String?,
    val captionColor: Color = Color.Unspecified,
)

interface WorldModuleUi {
    val displaysInEditor: Boolean get() = false

    fun EditorPreviewPresentation(name: String): WorldModuleEditorPresentation? =
        if (displaysInEditor) WorldModuleEditorPresentation(name, null) else null

    fun EditorPresentation(module: WorldModule): WorldModuleEditorPresentation? = null

    @Composable
    fun EditorProperties(
        module: WorldModule,
        update: (WorldConfiguration) -> Unit,
    ) = Unit

    @Composable
    fun RouteActions(
        module: WorldModule,
        busy: Boolean,
        submit: (WorldAction, String, String) -> Unit,
        remove: () -> Unit,
    ) = Unit

    @Composable
    fun Content(
        controller: IWorldController,
        world: WorldSnapshot,
        module: WorldModule,
        navigation: @Composable () -> Unit,
        bottom: Dp,
        active: Boolean,
        qr: WifiQrNetwork?,
        consumeQr: () -> Unit,
        onScanQr: () -> Unit,
    ) = Unit
}

private object AndroidAccessDeviceUi : WorldModuleUi {
    override val displaysInEditor = true
    override fun EditorPresentation(module: WorldModule) = standardEditorPresentation(module, module.error)

    @Composable
    override fun EditorProperties(module: WorldModule, update: (WorldConfiguration) -> Unit) {
        when (val config = module.configuration) {
            is io.github.bszapp.wifitoolbox.contract.world.NetworkAccessConfig -> AccessSettings(config, update)
            is io.github.bszapp.wifitoolbox.contract.world.NetworkSegment ->
                io.github.bszapp.wifitoolbox.ui.world.modules.cardManager.DownstreamSettings(module, update)
            else -> Unit
        }
    }
}

private object NetworkConverterUi : WorldModuleUi {
    override val displaysInEditor = true
    override fun EditorPresentation(module: WorldModule) = standardEditorPresentation(module, module.error)

    @Composable
    override fun EditorProperties(module: WorldModule, update: (WorldConfiguration) -> Unit) {
        val config = module.configuration as? io.github.bszapp.wifitoolbox.contract.world.NetworkConverterConfig
            ?: return
        ConverterSettings(config, update)
    }
}

private object WarehouseUi : WorldModuleUi {
    override val displaysInEditor = true
    override fun EditorPresentation(module: WorldModule) = WorldModuleEditorPresentation(module.name, null)
}

val worldModuleUis: Map<ModuleKind, WorldModuleUi> =
    io.github.bszapp.wifitoolbox.contract.world.modules.warehouseKinds.associateWith { WarehouseUi } + mapOf(
    io.github.bszapp.wifitoolbox.contract.world.modules.PipeJunctionModule.kind to JunctionModuleUi,
    io.github.bszapp.wifitoolbox.contract.world.modules.HotspotModule.kind to HotspotModuleUi,
    io.github.bszapp.wifitoolbox.contract.world.modules.NetworkAccessModule.kind to AndroidAccessDeviceUi,
    io.github.bszapp.wifitoolbox.contract.world.modules.NetworkConverterModule.kind to NetworkConverterUi,
    CardManagerKind to CardManagerModuleUi,
    ScannerKind to ScannerModuleUi,
    ConnectionKind to ConnectionModuleUi,
    SecurityAuditKind to SecurityAuditModuleUi,
    CaptureKind to CaptureModuleUi,
    JunctionModule.kind to JunctionModuleUi,
    LogisticsBridgeModule.kind to LogisticsBridgeModuleUi,
    io.github.bszapp.wifitoolbox.contract.world.modules.PipeBridgeModule.kind to LogisticsBridgeModuleUi,
    FilterModule.kind to FilterModuleUi,
    OneWayValveModule.kind to OneWayValveModuleUi,
    ControlValveModule.kind to ControlValveModuleUi,
    LogicGeneratorModule.kind to LogicGeneratorModuleUi,
    LogicCalculatorModule.kind to LogicCalculatorModuleUi,
)

fun worldModuleUi(kind: ModuleKind): WorldModuleUi =
    requireNotNull(worldModuleUis[kind]) { "未注册的模块界面：${kind.id}" }
