package io.github.bszapp.wifitoolbox.contract.world.modules.securityAudit

import io.github.bszapp.wifitoolbox.contract.world.FlowType
import io.github.bszapp.wifitoolbox.contract.world.ModuleKind
import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import io.github.bszapp.wifitoolbox.contract.world.WorldConfiguration
import io.github.bszapp.wifitoolbox.contract.world.WorldFlowRequirement
import io.github.bszapp.wifitoolbox.contract.world.WorldRecipe
import io.github.bszapp.wifitoolbox.contract.world.modules.WorldModuleContract
import io.github.bszapp.wifitoolbox.contract.world.modules.WorldModulePort
import io.github.bszapp.wifitoolbox.contract.world.modules.WorldModulePortDirection
import io.github.bszapp.wifitoolbox.contract.world.modules.standardNetworkModuleMap
import org.json.JSONObject

object SecurityAuditModule : WorldModuleContract {
    override val kind = SecurityAuditKind
    override val recipes = listOf(SecurityAuditRecipe)
    override val ports = listOf(SecurityAuditInputPort)
    override val map = standardNetworkModuleMap("item_port_tools_asm_mc_1", ports)
    override val actions = setOf(SecurityAuditScanAction)
    override val defaultConfiguration: WorldConfiguration = defaultSecurityAuditConfiguration()
    override fun encodeConfiguration(configuration: WorldConfiguration): JSONObject? =
        encodeSecurityAuditConfiguration(configuration)
    override fun decodeConfiguration(json: JSONObject): WorldConfiguration =
        decodeSecurityAuditConfiguration(json)
}

val SecurityAuditInputPort = WorldModulePort("inputs", WorldModulePortDirection.INPUT)

val SecurityAuditKind = ModuleKind("securityAudit", "安全测试", panel = true)
val SecurityAuditRecipe = WorldRecipe(
    "securityAudit.audit", SecurityAuditKind,
    requirements = listOf(
        WorldFlowRequirement(FlowType.SCAN),
        WorldFlowRequirement(FlowType.MANAGED, minimum = 0, maximum = Int.MAX_VALUE),
    ),
)
val SecurityAuditScanAction = WorldAction("securityAudit.scan")
