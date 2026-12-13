package io.github.bszapp.wifitoolbox.service.world.modules

import io.github.bszapp.wifitoolbox.contract.world.FlowType
import io.github.bszapp.wifitoolbox.contract.world.WorldConnection
import io.github.bszapp.wifitoolbox.contract.world.WorldPort
import io.github.bszapp.wifitoolbox.contract.world.WorldPortSide
import io.github.bszapp.wifitoolbox.service.WirelessInterfaceNetlink
import io.github.bszapp.wifitoolbox.service.WorldTopology
import io.github.bszapp.wifitoolbox.service.WorldTopologyHost
import io.github.bszapp.wifitoolbox.service.world.modules.androidNetwork.AndroidNetworkServiceModule
import io.github.bszapp.wifitoolbox.service.world.modules.capture.CaptureServiceModule
import io.github.bszapp.wifitoolbox.service.world.modules.cardManager.CardManagerServiceModule
import io.github.bszapp.wifitoolbox.service.world.modules.connection.ConnectionServiceModule
import io.github.bszapp.wifitoolbox.service.world.modules.networkInterface.NetworkInterfaceServiceModule
import io.github.bszapp.wifitoolbox.service.world.modules.scanner.ScannerServiceModule
import io.github.bszapp.wifitoolbox.service.world.modules.securityAudit.SecurityAuditServiceModule
import java.util.UUID

/** 具体模块只在服务组合根中注册默认布局和自动硬件分支。 */
internal class DefaultWorldTopology : WorldTopology {
    private data class ManagedBranch(val manager: Long)
    private data class MonitorBranch(val interfaceName: String, val capture: Long)

    private lateinit var host: WorldTopologyHost
    private var androidId = 0L
    private var connectionId = 0L
    private var auditId = 0L
    private var bottomInterfaceAccess = false
    private var interfaceModes = emptyMap<String, Int>()
    private val interfaces = linkedMapOf<String, Long>()
    private val androidMappings = linkedMapOf<String, String>()
    private val managedBranches = linkedMapOf<String, ManagedBranch>()
    private val monitorBranches = linkedMapOf<String, MonitorBranch>()

    override fun initialize(host: WorldTopologyHost) {
        this.host = host
        androidId = host.addModule(AndroidNetworkServiceModule.contract.kind, x = 0, y = 120)
        val scanner = host.addModule(ScannerServiceModule.contract.kind, x = 540, y = 0)
        connectionId = host.addModule(ConnectionServiceModule.contract.kind, x = 810, y = 0)
        auditId = host.addModule(SecurityAuditServiceModule.contract.kind, x = 810, y = 430)
        host.connectNext(androidId, scanner)
        host.connectNext(scanner, connectionId)
        host.connectNext(androidId, connectionId)
        host.connectNext(scanner, auditId)
        host.connectNext(androidId, auditId)
    }

    override fun discoverInterfaces(
        host: WorldTopologyHost,
        observed: Map<String, WirelessInterfaceNetlink.RadioInterface>,
        claimedByAndroid: Set<String>?,
    ): Boolean {
        val before = signature()
        val mapped = (claimedByAndroid ?: androidMappings.keys).intersect(observed.keys)
        val directAccess = observed.values.any { it.directAccess }
        if (directAccess) bottomInterfaceAccess = true
        interfaceModes = observed.mapValues { it.value.mode }
        androidMappings.keys.retainAll(mapped)
        (mapped - androidMappings.keys).sorted().forEach { name ->
            androidMappings[name] = UUID.nameUUIDFromBytes(
                "android:$name".toByteArray(Charsets.UTF_8),
            ).toString()
        }
        (interfaces.keys - observed.keys).toList().forEach { name ->
            host.removeModule(interfaces.remove(name) ?: return@forEach)
        }
        for ((name, iface) in observed.toSortedMap()) {
            val current = interfaces[name]?.let(host::module)
            if (current != null) {
                if (current.radio != iface.phy) host.updateModule(current.copy(radio = iface.phy))
                continue
            }
            val sibling = host.modules().firstOrNull { iface.phy != null && it.radio == iface.phy }
            val x = sibling?.x ?: generateSequence(-270) { it - 270 }.first { column ->
                host.modules().none { it.x == column }
            }
            val id = host.addModule(
                NetworkInterfaceServiceModule.contract.kind,
                name,
                x,
                sibling?.y ?: 0,
            )
            host.updateModule(requireNotNull(host.module(id)).copy(radio = iface.phy))
            interfaces[name] = id
        }
        synchronizeHardwareRoutes(host, observed)
        return before != signature()
    }

    override fun validateConnection(host: WorldTopologyHost, ports: List<WorldPort>) {
        val modules = ports.map { port -> requireNotNull(host.module(port.moduleId)) { "模块已移除" } }
        val interfaceModule = modules.singleOrNull { it.kind == NetworkInterfaceServiceModule.contract.kind }
            ?: return
        if (modules.none { it.kind == CardManagerServiceModule.contract.kind }) return
        require(host.modules().none { candidate ->
            candidate.kind == CardManagerServiceModule.contract.kind &&
                host.hasConnection(interfaceModule.id, candidate.id)
        }) { "这个网卡接口已经连接网卡管理器" }
    }

    override fun interfaceName(moduleId: Long): String? =
        interfaces.entries.firstOrNull { it.value == moduleId }?.key

    override fun interfaceMode(sourceName: String): Int? = interfaceModes[sourceName]

    override fun visualConnections(): List<WorldConnection> =
        androidMappings.mapNotNull { (name, id) ->
            val interfaceId = interfaces[name] ?: return@mapNotNull null
            WorldConnection(
                id = id,
                ports = listOf(
                    WorldPort(interfaceId, WorldPortSide.LEFT, -1),
                    WorldPort(androidId, WorldPortSide.LEFT, -1 - androidMappings.keys.indexOf(name)),
                ),
                types = listOf(FlowType.INTERFACE),
                readOnly = true,
            )
        }

    private fun synchronizeHardwareRoutes(
        host: WorldTopologyHost,
        observed: Map<String, WirelessInterfaceNetlink.RadioInterface>,
    ) {
        val wlanNames = if (bottomInterfaceAccess) {
            observed.keys.filter { it.startsWith("wlan") }.sorted()
        } else emptyList()
        (managedBranches.keys - wlanNames.toSet()).toList().forEach(::removeManagedBranch)
        wlanNames.forEachIndexed { index, name ->
            val current = managedBranches[name]
            if (current != null && managedBranchValid(name, current)) return@forEachIndexed
            if (current != null) removeManagedBranch(name)
            val manager = host.addModule(
                CardManagerServiceModule.contract.kind,
                x = 0,
                y = 560 + index * 180,
            )
            managedBranches[name] = ManagedBranch(manager)
            host.connectNext(requireNotNull(interfaces[name]), manager)
            host.connectNext(manager, connectionId)
            host.connectNext(manager, auditId)
        }

        val firstWlanByPhy = wlanNames.mapNotNull { name ->
            observed[name]?.phy?.let { phy -> phy to name }
        }.groupBy({ it.first }, { it.second }).mapValues { (_, names) -> names.min() }
        (monitorBranches.keys - firstWlanByPhy.keys).toList().forEach(::removeMonitorBranch)
        firstWlanByPhy.toSortedMap().entries.forEachIndexed { index, (phy, name) ->
            val current = monitorBranches[phy]
            if (current != null && current.interfaceName == name && monitorBranchValid(current)) {
                return@forEachIndexed
            }
            if (current != null) removeMonitorBranch(phy)
            val capture = host.addModule(
                CaptureServiceModule.contract.kind,
                x = 540,
                y = 560 + wlanNames.size * 180 + index * 180,
            )
            monitorBranches[phy] = MonitorBranch(name, capture)
            host.connectNext(requireNotNull(managedBranches[name]).manager, capture)
        }
    }

    private fun managedBranchValid(name: String, branch: ManagedBranch): Boolean {
        val source = interfaces[name] ?: return false
        return host.module(branch.manager)?.kind == CardManagerServiceModule.contract.kind &&
            host.hasConnection(source, branch.manager) &&
            host.hasConnection(branch.manager, connectionId) &&
            host.hasConnection(branch.manager, auditId)
    }

    private fun monitorBranchValid(branch: MonitorBranch): Boolean {
        val manager = managedBranches[branch.interfaceName]?.manager ?: return false
        return host.module(branch.capture)?.kind == CaptureServiceModule.contract.kind &&
            host.hasConnection(manager, branch.capture)
    }

    private fun removeManagedBranch(name: String) {
        managedBranches.remove(name)?.let { host.removeModule(it.manager) }
    }

    private fun removeMonitorBranch(phy: String) {
        monitorBranches.remove(phy)?.let { host.removeModule(it.capture) }
    }

    private fun signature(): String = buildString {
        append(bottomInterfaceAccess)
        append(interfaceModes)
        append(interfaces)
        append(androidMappings)
        append(managedBranches)
        append(monitorBranches)
        append(host.modules().map { listOf(it.id, it.kind.id, it.name, it.x, it.y, it.radio) })
    }
}
