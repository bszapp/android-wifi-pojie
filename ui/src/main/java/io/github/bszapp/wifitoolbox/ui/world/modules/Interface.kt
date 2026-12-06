package io.github.bszapp.wifitoolbox.ui.world.modules

import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.Dp
import io.github.bszapp.wifitoolbox.contract.world.IWorldController
import io.github.bszapp.wifitoolbox.contract.world.ModuleKind
import io.github.bszapp.wifitoolbox.contract.world.WorldModule
import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import io.github.bszapp.wifitoolbox.contract.world.WorldSnapshot
import io.github.bszapp.wifitoolbox.contract.world.modules.androidNetwork.AndroidNetworkKind
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.CaptureKind
import io.github.bszapp.wifitoolbox.contract.world.modules.cardManager.CardManagerKind
import io.github.bszapp.wifitoolbox.contract.world.modules.connection.ConnectionKind
import io.github.bszapp.wifitoolbox.contract.world.modules.networkInterface.NetworkInterfaceKind
import io.github.bszapp.wifitoolbox.contract.world.modules.scanner.ScannerKind
import io.github.bszapp.wifitoolbox.contract.world.modules.securityAudit.SecurityAuditKind
import io.github.bszapp.wifitoolbox.ui.model.WifiQrNetwork
import io.github.bszapp.wifitoolbox.ui.world.modules.androidNetwork.AndroidNetworkModuleUi
import io.github.bszapp.wifitoolbox.ui.world.modules.capture.CaptureModuleUi
import io.github.bszapp.wifitoolbox.ui.world.modules.cardManager.CardManagerModuleUi
import io.github.bszapp.wifitoolbox.ui.world.modules.connection.ConnectionModuleUi
import io.github.bszapp.wifitoolbox.ui.world.modules.networkInterface.NetworkInterfaceModuleUi
import io.github.bszapp.wifitoolbox.ui.world.modules.scanner.ScannerModuleUi
import io.github.bszapp.wifitoolbox.ui.world.modules.securityAudit.SecurityAuditModuleUi
import io.github.bszapp.wifitoolbox.ui.world.WorldInternalModuleUi

interface WorldModuleUi {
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

val worldModuleUis: Map<ModuleKind, WorldModuleUi> = mapOf(
    AndroidNetworkKind to AndroidNetworkModuleUi,
    NetworkInterfaceKind to NetworkInterfaceModuleUi,
    CardManagerKind to CardManagerModuleUi,
    ScannerKind to ScannerModuleUi,
    ConnectionKind to ConnectionModuleUi,
    SecurityAuditKind to SecurityAuditModuleUi,
    CaptureKind to CaptureModuleUi,
)

fun worldModuleUi(kind: ModuleKind): WorldModuleUi =
    worldModuleUis[kind] ?: WorldInternalModuleUi
