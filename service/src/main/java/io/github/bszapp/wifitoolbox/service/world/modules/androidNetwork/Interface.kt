package io.github.bszapp.wifitoolbox.service.world.modules.androidNetwork

import io.github.bszapp.wifitoolbox.contract.wifilist.WifiState
import io.github.bszapp.wifitoolbox.contract.wifilist.connection
import io.github.bszapp.wifitoolbox.contract.world.modules.androidNetwork.AndroidNetworkModule
import io.github.bszapp.wifitoolbox.contract.world.modules.androidNetwork.AndroidNetworkOutputPort
import io.github.bszapp.wifitoolbox.contract.world.modules.androidNetwork.AndroidNetworkSystemRecipe
import io.github.bszapp.wifitoolbox.contract.world.FlowType
import io.github.bszapp.wifitoolbox.contract.world.ModuleStatus
import io.github.bszapp.wifitoolbox.service.WorldPublishedFlow
import io.github.bszapp.wifitoolbox.service.supplyAll
import io.github.bszapp.wifitoolbox.service.wifilog.WifiLogAnalyzer
import io.github.bszapp.wifitoolbox.service.world.modules.WorldModuleHost
import io.github.bszapp.wifitoolbox.service.world.modules.WorldModuleRoutingState
import io.github.bszapp.wifitoolbox.service.world.modules.WorldServiceModule
import io.github.bszapp.wifitoolbox.service.world.modules.WorldServiceModuleFactory
import java.net.NetworkInterface
import java.util.concurrent.atomic.AtomicReference

internal object AndroidNetworkServiceModule : WorldServiceModuleFactory {
    override val contract = AndroidNetworkModule

    override fun create(host: WorldModuleHost): WorldServiceModule = AndroidNetworkRuntime(host)
}

private class AndroidNetworkRuntime(
    private val host: WorldModuleHost,
) : WorldServiceModule {
    override val contract = AndroidNetworkModule
    private val state = AtomicReference<WifiState?>(null)
    private var scanner: AndroidWifiScanner? = null
    private val analyzerDelegate = lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        WifiLogAnalyzer(host.systemWifiLogs())
    }
    private val backend = AndroidManagedBackend(
        module = host.moduleId,
        androidApi = host::androidService,
        analyzer = { analyzerDelegate.value },
        systemState = state::get,
        startSystemScan = { requireScanner().startScan(ignoreActive = true) },
    )
    private val managedFlow = host.flows.managedBackend(host.moduleId, backend)
    private val publication: WorldPublishedFlow = host.flows.publish(
        AndroidNetworkOutputPort.id,
        FlowType.MANAGED,
        "系统API",
    )

    override fun start() = refresh()

    override fun refresh() {
        synchronizeScanner()
        publication.supplyAll(managedFlow)
    }

    override fun routingState() = WorldModuleRoutingState(
        available = true,
        outputName = "系统API",
        status = if (publication.demands.value.isEmpty()) ModuleStatus.BLOCKED else ModuleStatus.WORKING,
        recipe = AndroidNetworkSystemRecipe,
    )

    override fun claimedInterfaces(candidates: Set<String>): Set<String> {
        val declared = systemInterfaces().orEmpty().intersect(candidates)
        val mac = state.get().connection?.macAddress
        val connected = mac?.takeUnless {
            it.equals("02:00:00:00:00:00", ignoreCase = true) || it == "00:00:00:00:00:00"
        }?.let { address ->
            candidates.singleOrNull { name ->
                val hardware = NetworkInterface.getByName(name)?.hardwareAddress
                    ?: return@singleOrNull false
                hardware.joinToString(":") { "%02x".format(it.toInt() and 255) }
                    .equals(address, ignoreCase = true)
            }
        }
        return if (connected == null) declared else declared + connected
    }

    override fun close() {
        publication.close()
        scanner?.close()
        scanner = null
        if (analyzerDelegate.isInitialized()) analyzerDelegate.value.close()
    }

    private fun synchronizeScanner() {
        val required = publication.demands.value.isNotEmpty()
        if (required) requireScanner() else {
            scanner?.close()
            scanner = null
        }
    }

    private fun requireScanner(): AndroidWifiScanner = scanner ?: AndroidWifiScanner(
        androidApi = host::androidService,
        onState = {
            state.set(it)
            host.flows.refreshManagedState(managedFlow)
        },
        onSavedNetworksChanged = {},
        onError = host::report,
    ).also {
        scanner = it
        it.start()
    }

    private fun systemInterfaces(): Set<String>? {
        val binder = Class.forName("android.os.ServiceManager")
            .getMethod("getService", String::class.java)
            .invoke(null, "wificond") as? android.os.IBinder ?: return null
        val descriptor = binder.interfaceDescriptor ?: return null
        fun asInterface(type: String, handle: android.os.IBinder): Any =
            Class.forName(type + "\$Stub")
                .getMethod("asInterface", android.os.IBinder::class.java)
                .invoke(null, handle)!!
        val service = asInterface(descriptor, binder)
        var queried = false
        val names = buildSet {
            for (getter in listOf("getClientInterfaces", "getApInterfaces")) {
                val handles = runCatching {
                    Class.forName(descriptor).methods.firstOrNull {
                        it.name.equals(getter, ignoreCase = true) && it.parameterCount == 0
                    }?.invoke(service) as? List<*>
                }.getOrNull() ?: continue
                queried = true
                for (entry in handles) {
                    val handle = when (entry) {
                        is android.os.IBinder -> entry
                        is android.os.IInterface -> entry.asBinder()
                        else -> continue
                    }
                    runCatching {
                        val type = requireNotNull(handle.interfaceDescriptor)
                        Class.forName(type).methods.firstOrNull {
                            it.name.equals("getInterfaceName", ignoreCase = true) &&
                                it.parameterCount == 0
                        }?.invoke(asInterface(type, handle)) as? String
                    }.getOrNull()?.let(::add)
                }
            }
        }
        return names.takeIf { queried }
    }
}
