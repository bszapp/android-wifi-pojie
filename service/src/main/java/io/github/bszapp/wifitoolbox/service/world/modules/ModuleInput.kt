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
    val status = if (recipe != null) ModuleStatus.WORKING else ModuleStatus.IDLE
    return WorldModuleRoutingState(available = recipe != null, status = status, recipe = recipe)
}
