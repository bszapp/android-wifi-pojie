package io.github.bszapp.wifitoolbox.contract.world

import android.os.Parcelable
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.flow.StateFlow
import kotlinx.parcelize.Parcelize
import io.github.bszapp.wifitoolbox.contract.world.modules.worldModuleContract
import io.github.bszapp.wifitoolbox.contract.world.modules.leftPorts
import io.github.bszapp.wifitoolbox.contract.world.modules.rightPorts

enum class FlowType(val label: String) {
    INTERFACE("网卡接口"),
    MANAGED("managed控制流"),
    MONITOR("monitor控制流"),
    SCAN("扫描控制流"),
    LOGIC("逻辑流"),
}

@Parcelize
data class ModuleKind(
    val id: String,
    val label: String,
    val panel: Boolean = false,
    val external: Boolean = false,
) : Parcelable

fun ModuleKind.leftPortCount(): Int = worldModuleContract(this).leftPorts.size

fun ModuleKind.rightPortCount(): Int = worldModuleContract(this).rightPorts.size

@Parcelize
data class WorldModule(
    val id: Long, val kind: ModuleKind, val name: String,
    val x: Int, val y: Int,
    val configuration: WorldConfiguration? = null,
    // 仅由对应模块向自己的面板报告。物理图和供需管理不读取这些展示值。
    val status: ModuleStatus = ModuleStatus.IDLE,
    val recipe: WorldRecipe? = null,
    val error: String? = null,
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
) : Parcelable

@Parcelize
data class WorldSnapshot(
    val revision: Long,
    val modules: List<WorldModule>,
    val connections: List<WorldConnection>,
    val interfaces: List<String> = emptyList(),
    val paused: Boolean = false,
) : Parcelable {
    val errors: Map<Long, String> get() = modules.mapNotNull { module ->
        module.error?.let { module.id to it }
    }.toMap()
}

sealed interface WorldEdit : Parcelable {
    @Parcelize
    data class AddModule(
        val kind: ModuleKind, val x: Int, val y: Int,
        val name: String = kind.label,
        val configuration: WorldConfiguration? = null,
    ) : WorldEdit

    /** 端口的moduleId仅在该命令内表示modules的下标。 */
    @Parcelize
    data class Insert(val modules: List<AddModule>, val connections: List<List<WorldPort>>) : WorldEdit

    @Parcelize
    data class Configure(val moduleId: Long, val configuration: WorldConfiguration) : WorldEdit

    @Parcelize
    data class SetPaused(val paused: Boolean) : WorldEdit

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
    suspend fun edit(edit: WorldEdit)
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
