package io.github.bszapp.wifitoolbox.contract.world

import android.os.Parcelable
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.flow.StateFlow
import kotlinx.parcelize.Parcelize
import io.github.bszapp.wifitoolbox.contract.world.flow.WorldManagedInputState
import io.github.bszapp.wifitoolbox.contract.world.flow.WorldScan
import io.github.bszapp.wifitoolbox.contract.world.modules.worldModuleContract

enum class FlowType(val label: String) {
    INTERFACE("网卡接口"),
    MANAGED("managed控制流"),
    MONITOR("monitor控制流"),
    SCAN("扫描控制流"),
}

@Parcelize
data class ModuleKind(
    val id: String,
    val label: String,
    val panel: Boolean = false,
    val external: Boolean = false,
) : Parcelable

fun ModuleKind.inputCount(): Int = if (this == WorldSplitterKind) 1 else worldModuleContract(this).inputCount

fun ModuleKind.outputCount(): Int = if (this == WorldSplitterKind) Int.MAX_VALUE else worldModuleContract(this).outputCount

@Parcelize
data class WorldModule(
    val id: Long, val kind: ModuleKind, val name: String,
    val x: Int, val y: Int, val radio: String? = null,
    val status: ModuleStatus = ModuleStatus.IDLE, val recipe: WorldRecipe? = null,
) : Parcelable

@Parcelize
data class WorldPort(val moduleId: Long, val index: Int) : Parcelable

@Parcelize
data class WorldWire(
    val id: Long,
    val from: WorldPort,
    val to: WorldPort,
    val type: FlowType?,
    val readOnly: Boolean = false,
) : Parcelable

@Parcelize
data class WorldSnapshot(
    val worldId: String,
    val revision: Long,
    val modules: List<WorldModule>,
    val wires: List<WorldWire>,
    val errors: Map<Long, String>,
) : Parcelable

@Parcelize
data class WorldAction(val id: String) : Parcelable

interface IWorldController {
    val snapshot: StateFlow<WorldSnapshot?>
    suspend fun transact(
        worldId: String,
        moduleId: Long,
        request: Parcelable,
        attachment: ParcelFileDescriptor? = null,
    ): ParcelFileDescriptor
    suspend fun add(worldId: String, kind: ModuleKind, x: Int, y: Int)
    suspend fun move(worldId: String, id: Long, x: Int, y: Int)
    suspend fun remove(worldId: String, id: Long)
    suspend fun wire(worldId: String, from: WorldPort, to: WorldPort)
    suspend fun unwire(worldId: String, id: Long)
    suspend fun action(worldId: String, moduleId: Long, action: WorldAction, argument: String = "", value: String = "")
}
