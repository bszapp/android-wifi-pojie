package io.github.bszapp.wifitoolbox.contract.world

import android.os.Parcelable
import io.github.bszapp.wifitoolbox.contract.world.modules.worldModuleContract
import kotlinx.parcelize.Parcelize

enum class ModuleStatus(val label: String) {
    IDLE("空闲"), WORKING("工作中"), BLOCKED("堵塞"), ERROR("异常")
}

@Parcelize
data class WorldFlowRequirement(
    val type: FlowType,
    val minimum: Int = 1,
    val maximum: Int = 1,
) : Parcelable {
    init {
        require(minimum >= 0) { "最小流数量不能小于0" }
        require(maximum >= minimum) { "最大流数量不能小于最小流数量" }
    }
}

@Parcelize
data class WorldRecipe(
    val id: String,
    val kind: ModuleKind,
    val requirements: List<WorldFlowRequirement> = emptyList(),
    val outputs: List<FlowType> = emptyList(),
    val interfaceMode: Int? = null,
) : Parcelable {
    fun matches(counts: Map<FlowType, Int>, mode: Int?): Boolean {
        if (interfaceMode != null && mode != interfaceMode) return false
        val declaredTypes = requirements.mapTo(mutableSetOf()) { it.type }
        if (counts.any { (type, count) -> count > 0 && type !in declaredTypes }) return false
        return requirements.all { requirement ->
            (counts[requirement.type] ?: 0) in requirement.minimum..requirement.maximum
        }
    }

    val specificity: Int
        get() = requirements.sumOf { it.minimum } * 100 + requirements.size
}

val ModuleKind.recipes: List<WorldRecipe>
    get() = worldModuleContract(this).recipes
