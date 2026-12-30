package io.github.bszapp.wifitoolbox.contract.world.modules

import io.github.bszapp.wifitoolbox.contract.world.*
import io.github.bszapp.wifitoolbox.contract.world.modules.WorldModulePortDirection.*

object HotspotModule : WorldModuleContract {
    override val kind = ModuleKind("hotspot", "路由器", panel = true)
    val outlets = listOf("lan1", "lan2", "lan3")
    override val ports = listOf(WorldModulePort("interface", INPUT), WorldModulePort("wan", INPUT, pipe = true)) +
        outlets.map { WorldModulePort(it, OUTPUT, pipe = true) }
    override val map = WorldModuleMap("hotspot", buildMap {
        put("interface", listOf(WorldModuleMapSocket(-1, -1, WorldBeltEdge.NORTH, label = "网卡")))
        put("wan", listOf(WorldModuleMapSocket(1, -1, WorldBeltEdge.NORTH, label = "上游")))
        outlets.forEachIndexed { i, port ->
            put(port, listOf(WorldModuleMapSocket(i-1, 1, WorldBeltEdge.SOUTH, label = "L" + (i+1))))
        }
    })
    override val defaultConfiguration = HotspotConfig()
    override val actions = emptySet<WorldAction>()
    override val recipes = listOf(WorldRecipe("hotspot.route", kind, listOf(
        WorldFlowRequirement(FlowType.INTERFACE, 0, Int.MAX_VALUE, "interface"),
        WorldFlowRequirement(FlowType.NETWORK, 0, 1, "wan"),
    ), List(3) { FlowType.NETWORK }, outputPorts = outlets))
}
