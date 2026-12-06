package io.github.bszapp.wifitoolbox.contract.world

import android.os.Parcelable
import io.github.bszapp.wifitoolbox.contract.world.modules.worldModuleContract
import kotlinx.parcelize.Parcelize

enum class ModuleStatus(val label: String) {
    IDLE("空闲"), WORKING("工作中"), BLOCKED("堵塞"), ERROR("异常")
}

@Parcelize
data class WorldRecipe(
    val id: String,
    val kind: ModuleKind,
    val primary: FlowType? = null,
    val maximum: Int = 1,
    val extra: FlowType? = null,
    val extraMinimum: Int = 1,
    val extraMaximum: Int = 1,
    val output: FlowType? = null,
    val interfaceMode: Int? = null,
) : Parcelable {

    fun acceptsIngredients(counts: Map<FlowType, Int>, mode: Int?): Boolean {
        if (counts.isNotEmpty() && interfaceMode != null && mode != interfaceMode) return false
        return counts.all { (type, count) ->
            (type == primary && count <= maximum) || (type == extra && count <= extraMaximum)
        }
    }

    fun matches(counts: Map<FlowType, Int>, mode: Int?): Boolean {
        if (!acceptsIngredients(counts, mode)) return false
        if (primary == null) return counts.isEmpty()
        return (counts[primary] ?: 0) in 1..maximum &&
            (extra == null || (counts[extra] ?: 0) in extraMinimum..extraMaximum)
    }
}

val ModuleKind.recipes: List<WorldRecipe>
    get() = if (this == WorldSplitterKind) WorldSplitterRecipes else worldModuleContract(this).recipes
