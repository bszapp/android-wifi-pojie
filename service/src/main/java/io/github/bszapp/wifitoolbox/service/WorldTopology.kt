package io.github.bszapp.wifitoolbox.service

import io.github.bszapp.wifitoolbox.contract.world.ModuleKind
import io.github.bszapp.wifitoolbox.contract.world.WorldConnection
import io.github.bszapp.wifitoolbox.contract.world.WorldModule
import io.github.bszapp.wifitoolbox.contract.world.WorldPort

/** 默认布局和硬件自动布线通过此接口使用世界图，不进入通用路由算法。 */
internal interface WorldTopologyHost {
    fun modules(): List<WorldModule>
    fun module(id: Long): WorldModule?
    fun addModule(kind: ModuleKind, name: String = kind.label, x: Int, y: Int): Long
    fun updateModule(module: WorldModule)
    fun removeModule(id: Long)
    fun connectNext(first: Long, second: Long)
    fun hasConnection(first: Long, second: Long): Boolean
}

internal interface WorldTopology : AutoCloseable {
    fun initialize(host: WorldTopologyHost)
    fun discoverInterfaces(
        host: WorldTopologyHost,
        observed: Map<String, WirelessInterfaceNetlink.RadioInterface>,
        claimedByAndroid: Set<String>?,
    ): Boolean
    fun validateConnection(host: WorldTopologyHost, ports: List<WorldPort>) = Unit
    fun interfaceName(moduleId: Long): String? = null
    fun interfaceMode(sourceName: String): Int? = null
    fun visualConnections(): List<WorldConnection> = emptyList()
    override fun close() = Unit
}
