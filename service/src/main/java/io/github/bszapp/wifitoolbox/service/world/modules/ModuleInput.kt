package io.github.bszapp.wifitoolbox.service.world.modules

import io.github.bszapp.wifitoolbox.contract.world.ModuleStatus
import io.github.bszapp.wifitoolbox.contract.world.modules.WorldModuleContract
import io.github.bszapp.wifitoolbox.service.WorldInputSource

/** 由单输入口模块按已交付的供给选择自己的工作配方。 */
internal fun WorldModuleContract.inputState(
    inputs: List<WorldInputSource>,
    mode: Int? = null,
): WorldModuleRoutingState {
    val counts = inputs.groupingBy { it.type }.eachCount()
    val recipe = recipes.filter { it.matches(counts, mode) }.maxByOrNull { it.specificity }
    val status = when {
        recipe != null -> ModuleStatus.WORKING
        recipes.isNotEmpty() && recipes.all { candidate -> candidate.hasExcess(counts) } ->
            ModuleStatus.BLOCKED
        else -> ModuleStatus.IDLE
    }
    return WorldModuleRoutingState(available = recipe != null, status = status, recipe = recipe)
}

private fun io.github.bszapp.wifitoolbox.contract.world.WorldRecipe.hasExcess(
    counts: Map<io.github.bszapp.wifitoolbox.contract.world.FlowType, Int>,
): Boolean {
    val limits = requirements.associate { it.type to it.maximum }
    return counts.any { (type, count) -> count > (limits[type] ?: 0) }
}
