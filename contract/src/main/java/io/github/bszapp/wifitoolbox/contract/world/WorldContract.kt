package io.github.bszapp.wifitoolbox.contract.world

import android.os.Parcelable
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.flow.StateFlow
import kotlinx.parcelize.Parcelize
import io.github.bszapp.wifitoolbox.contract.world.flow.WorldManagedInputState
import io.github.bszapp.wifitoolbox.contract.world.flow.WorldScan
import io.github.bszapp.wifitoolbox.contract.world.modules.worldModuleContract
import io.github.bszapp.wifitoolbox.contract.world.modules.inputPorts
import io.github.bszapp.wifitoolbox.contract.world.modules.outputPorts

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

fun ModuleKind.leftPortCount(): Int = worldModuleContract(this).inputPorts.size

fun ModuleKind.rightPortCount(): Int = worldModuleContract(this).outputPorts.size

@Parcelize
data class WorldModule(
    val id: Long, val kind: ModuleKind, val name: String,
    val x: Int, val y: Int, val radio: String? = null,
    val status: ModuleStatus = ModuleStatus.IDLE, val recipe: WorldRecipe? = null,
) : Parcelable

enum class WorldPortSide { LEFT, RIGHT }

@Parcelize
data class WorldPort(
    val moduleId: Long,
    val side: WorldPortSide,
    val index: Int,
) : Parcelable

@Parcelize
data class WorldConnection(
    val id: String,
    val ports: List<WorldPort>,
    val types: List<FlowType>,
    val readOnly: Boolean = false,
) : Parcelable

@Parcelize
data class WorldSnapshot(
    val revision: Long,
    val modules: List<WorldModule>,
    val connections: List<WorldConnection>,
    val errors: Map<Long, String>,
) : Parcelable

sealed interface WorldEdit : Parcelable {
    @Parcelize
    data class AddModule(val kind: ModuleKind, val x: Int, val y: Int) : WorldEdit

    @Parcelize
    data class RemoveModule(val moduleId: Long) : WorldEdit

    @Parcelize
    data class Connect(val ports: List<WorldPort>) : WorldEdit

    @Parcelize
    data class Disconnect(val connectionId: String) : WorldEdit

    @Parcelize
    data class MoveModule(val moduleId: Long, val x: Int, val y: Int) : WorldEdit
}

@Parcelize
data class WorldAction(val id: String) : Parcelable

interface IWorldController {
    val snapshot: StateFlow<WorldSnapshot?>
    suspend fun transact(
        moduleId: Long,
        request: Parcelable,
        attachment: ParcelFileDescriptor? = null,
    ): ParcelFileDescriptor
    suspend fun add(kind: ModuleKind, x: Int, y: Int)
    suspend fun move(id: Long, x: Int, y: Int)
    suspend fun remove(id: Long)
    suspend fun connect(ports: List<WorldPort>)
    suspend fun disconnect(connectionId: String)
    suspend fun action(moduleId: Long, action: WorldAction, argument: String = "", value: String = "")
}
