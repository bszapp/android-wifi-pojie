package io.github.bszapp.wifitoolbox.contract.settings

import io.github.bszapp.wifitoolbox.contract.world.*
import io.github.bszapp.wifitoolbox.contract.world.modules.logicCalculator.LogicCalculatorConfiguration
import io.github.bszapp.wifitoolbox.contract.world.modules.logicCalculator.LogicRow
import io.github.bszapp.wifitoolbox.contract.world.modules.logicGenerator.LogicGeneratorConfiguration
import io.github.bszapp.wifitoolbox.contract.world.modules.logicGenerator.LogicMatch
import io.github.bszapp.wifitoolbox.contract.world.modules.isPipeNode
import io.github.bszapp.wifitoolbox.contract.world.modules.worldModuleContract
import io.github.bszapp.wifitoolbox.contract.world.modules.worldModuleKinds
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import kotlin.math.abs

/** 出口引用本次放置列表的下标。同一来源只创建一次，重启后无需沿用旧世界的模块编号。 */
data class WorldLayout(
    val modules: List<WorldModuleAddition>,
    val belts: List<WorldBelt>,
    val core: WorldCorePlacement? = null,
    val sources: Map<Int, Int> = emptyMap(),
    val pipes: List<WorldBelt> = emptyList(),
) {
    init {
        require(sources.all { (slot, index) -> slot in 0..5 && index in modules.indices })
    }

    fun placement() = WorldPatch(
        mode = WorldEditMode.RESTORE,
        addModules = modules,
        addBelts = belts,
        addPipes = pipes,
        corePlacement = core,
        coreSources = sources.map { (slot, index) ->
            WorldCoreSourceChange(slot, WorldModuleReference.Added(index))
        },
    )

    val portable get() = core == null && sources.isEmpty() && modules.none { it.coreOwned || it.kind.external } &&
        (modules.isNotEmpty() || belts.isNotEmpty() || pipes.isNotEmpty())

    companion object {
        fun defaultLayout(): WorldLayout = JSONObject(DEFAULT_WORLD_LAYOUT).layout()

        fun capture(world: WorldSnapshot): WorldLayout {
            val indices = world.modules.mapIndexed { index, module -> module.id to index }.toMap()
            return WorldLayout(
                world.modules.map { m ->
                    WorldModuleAddition(m.kind, m.x, m.y, m.turns, m.name, m.configuration, m.coreOwned)
                },
                world.belts, world.corePlacement,
                world.coreSources.associate { it.slot to indices.getValue(it.moduleId) }, world.pipes,
            )
        }
    }
}

data class WorldBlueprint(
    val name: String,
    val description: String,
    val layout: WorldLayout,
    val shareCode: String? = null,
    val shareToken: String? = null,
) {
    init { require(name.isNotBlank() && layout.portable) }

    // 只有本机设置保留分享码和删除令牌。导入的副本不能管理原作者的分享。
    internal fun document(): JSONObject = JSONObject().put("isBlueprint", true)
        .put("name", name).put("description", description).put("layout", layout.json())

    fun exportJson(): String = document().toString()

    companion object {
        fun importJson(text: String): WorldBlueprint {
            val input = JSONTokener(text)
            val data = input.nextValue() as JSONObject
            require(input.nextClean() == '\u0000' && data.get("isBlueprint") == true)
            val result = WorldBlueprint(data.get("name") as String, data.get("description") as String,
                data.getJSONObject("layout").layout())
            // Android的getInt和getBoolean会隐式转换字符串或截断小数，按字段复核原始值。
            require(sameDocument(data, result.document()))
            result.layout.validatePlacement()
            return result
        }

        private fun sameDocument(actual: Any?, expected: Any?): Boolean = when (expected) {
            is JSONObject -> actual is JSONObject && actual.length() == expected.length() &&
                expected.keys().asSequence().all { key -> actual.has(key) && sameDocument(actual.get(key), expected.get(key)) }
            is JSONArray -> actual is JSONArray && actual.length() == expected.length() &&
                (0 until expected.length()).all { sameDocument(actual.get(it), expected.get(it)) }
            else -> actual == expected
        }
    }
}

private fun WorldLayout.validatePlacement() {
    val occupied = hashSetOf<WorldCell>()
    fun occupy(x: Int, y: Int) {
        // 地图投影使用Float，坐标和半格边界都需要精确可表示。
        require(x in -8388607..8388607 && y in -8388607..8388607)
        require(occupied.add(WorldCell(x, y)))
    }
    for (m in modules) {
        val contract = worldModuleContract(m.kind)
        require(m.turns in 0..3 && m.name.isNotBlank())
        require(m.configuration?.javaClass == contract.defaultConfiguration?.javaClass)
        val box = contract.map.bounds(m.x, m.y, m.turns)
        for (x in box.left..box.right) for (y in box.top..box.bottom) occupy(x, y)
    }
    require(pipes.all { it.cell.x in -8388607..8388607 && it.cell.y in -8388607..8388607 })
    validatePipeSpace(modules, belts.map { it.cell }, pipes.map { it.cell }, core)
    for (node in modules) if (node.kind.isPipeNode) occupied.remove(WorldCell(node.x, node.y))
    for (belt in belts) occupy(belt.cell.x, belt.cell.y)
}

// 核心出口按下标引用模块，调整模块顺序时需要同步更新sources。
private const val DEFAULT_WORLD_LAYOUT = """
{
    "modules": [
        {"kind":"cardManager","name":"网卡管理器","x":8,"y":0,"turns":3,"configuration":{"ipv4":"192.168.100.0/24","ipv6":"fd00:100::/64","enabled":true}},
        {"kind":"scanner","name":"扫描控制器","x":8,"y":-3,"turns":3},
        {"kind":"cardManager","name":"网卡管理器","x":8,"y":3,"turns":3,"configuration":{"ipv4":"192.168.100.0/24","ipv6":"fd00:100::/64","enabled":true}},
        {"kind":"androidNetwork","name":"Android网络管理","x":-6,"y":9,"turns":0,"coreOwned":true},
        {"kind":"networkInterface","name":"wlan0","x":-6,"y":12,"turns":0,"coreOwned":true},
        {"kind":"networkInterface","name":"wlan1","x":-6,"y":15,"turns":0,"coreOwned":true},
        {"kind":"junction","name":"分汇流器","x":11,"y":0,"turns":0},
        {"kind":"junction","name":"分汇流器","x":11,"y":3,"turns":0},
        {"kind":"junction","name":"分汇流器","x":6,"y":-3,"turns":0},
        {"kind":"logisticsBridge","name":"物流桥","x":6,"y":0,"turns":0},
        {"kind":"logisticsBridge","name":"物流桥","x":6,"y":3,"turns":0},
        {"kind":"oneWayValve","name":"单向阀","x":6,"y":-2,"turns":0,"configuration":{"limit":null}},
        {"kind":"connection","name":"网络连接","x":10,"y":7,"turns":0},
        {"kind":"capture","name":"监听模式","x":4,"y":7,"turns":0},
        {"kind":"securityAudit","name":"安全测试","x":7,"y":7,"turns":0},
        {"kind":"junction","name":"分汇流器","x":6,"y":5,"turns":0},
        {"kind":"filter","name":"过滤器","x":5,"y":5,"turns":3,"configuration":{"types":["MONITOR"]}},
        {"kind":"junction","name":"分汇流器","x":11,"y":5,"turns":0}
    ],
    "belts": [
        [5,0,10], [5,3,10], [10,-3,10], [11,-3,12], [11,-2,5],
        [11,-1,5], [11,4,5], [10,0,10], [10,3,10], [6,-1,5],
        [6,1,5], [6,2,5], [6,4,5], [4,5,6], [8,5,10],
        [9,5,10], [10,5,10], [7,5,10], [11,1,5], [11,2,5],
        [5,-3,10]
    ],
    "core": {"x":0,"y":0,"turns":0,"sources":[3,null,null,3,4,5]}
}
"""

class WorldLayoutSetting : ValueSetting<WorldLayout?>("worldLayout", null) {
    // 用户保存过的空地图也是有效布局。
    fun layoutForRestore(): WorldLayout = current ?: WorldLayout.defaultLayout()

    override fun toJsonValue() = current?.json()

    override fun loadFromJsonValue(value: Any?) {
        setLoadedValue((value as? JSONObject)?.let {
            runCatching { it.layout().also { layout -> require(layout.core != null) } }.getOrNull()
        })
    }
}

class WorldBlueprintsSetting : ValueSetting<List<WorldBlueprint>>("worldBlueprints", emptyList()) {
    override fun toJsonValue() = JSONArray().apply {
        for (item in current) put(item.document().put("shareCode", item.shareCode).put("shareToken", item.shareToken))
    }

    override fun loadFromJsonValue(value: Any?) {
        val array = value as? JSONArray
        setLoadedValue(List(array?.length() ?: 0) { index ->
            runCatching {
                val item = checkNotNull(array).getJSONObject(index)
                WorldBlueprint(item.getString("name"), item.optString("description"), item.getJSONObject("layout").layout(),
                    item.opt("shareCode") as? String, item.opt("shareToken") as? String)
            }.getOrNull()
        }.filterNotNull())
    }
}

private fun WorldLayout.json() = JSONObject().apply {
    put("modules", JSONArray().apply {
        for (m in modules) put(JSONObject().apply {
            put("kind", m.kind.id)
            put("name", m.name)
            put("x", m.x)
            put("y", m.y)
            put("turns", m.turns)
            if (m.coreOwned) put("coreOwned", true)
            m.configuration?.let {
                put("configuration", worldModuleContract(m.kind).encodeConfiguration(it) ?: it.json())
            }
        })
    })
    put("belts", JSONArray().apply {
        for (belt in belts) put(JSONArray().put(belt.cell.x).put(belt.cell.y).put(belt.type.connections))
    })
    put("pipes", JSONArray().apply {
        for (pipe in pipes) put(JSONArray().put(pipe.cell.x).put(pipe.cell.y).put(pipe.type.connections))
    })
    core?.let {
        put("core", JSONObject().put("x", it.x).put("y", it.y).put("turns", it.turns)
            .put("sources", JSONArray().apply { repeat(6) { slot -> put(sources[slot] ?: JSONObject.NULL) } }))
    }
}

private fun JSONObject.layout(): WorldLayout {
    val kinds = worldModuleKinds.associateBy { it.id }
    val modules = getJSONArray("modules")
    val belts = getJSONArray("belts")
    val pipes = optJSONArray("pipes") ?: JSONArray()
    val core = optJSONObject("core")
    val sources = core?.getJSONArray("sources")
    return WorldLayout(
        List(modules.length()) { i ->
            val m = modules.getJSONObject(i)
            val kind = kinds.getValue(m.getString("kind"))
            val contract = worldModuleContract(kind)
            val config = m.optJSONObject("configuration")?.let {
                contract.decodeConfiguration(it) ?: it.configuration(contract.defaultConfiguration)
            }
            WorldModuleAddition(kind, m.getInt("x"), m.getInt("y"), m.getInt("turns"),
                m.getString("name").let { if (config is HotspotConfig && it == "热点管理器") kind.label else it },
                config, m.optBoolean("coreOwned"))
        },
        List(belts.length()) { i ->
            val cell = belts.getJSONArray(i)
            WorldBelt(WorldCell(cell.getInt(0), cell.getInt(1)), WorldBeltType(cell.getInt(2)))
        },
        core?.let { WorldCorePlacement(it.getInt("x"), it.getInt("y"), it.getInt("turns")) },
        buildMap {
            if (sources != null) for (slot in 0..5) if (!sources.isNull(slot)) put(slot, sources.getInt(slot))
        },
        List(pipes.length()) { i ->
            val cell = pipes.getJSONArray(i)
            WorldBelt(WorldCell(cell.getInt(0), cell.getInt(1)), WorldBeltType(cell.getInt(2)))
        },
    )
}

private fun NetworkSegment.json() = JSONObject().put("ipv4", ipv4).put("ipv6", ipv6).put("enabled", enabled)
private fun JSONObject.segment() = NetworkSegment(getString("ipv4"), getString("ipv6"), getBoolean("enabled"))
private fun NetworkAccessConfig.json() = JSONObject().put("interfaceName", interfaceName)
private fun JSONObject.accessConfig() = NetworkAccessConfig(
    optString("interfaceName", DEFAULT_NETWORK_ACCESS_INTERFACE))
private fun NetworkConverterConfig.json() = JSONObject().put("ipv4", ipv4).put("ipv6", ipv6)
    .put("enabled", enabled).put("uid", uid)
private fun JSONObject.converterConfig() = NetworkConverterConfig(
    getString("ipv4"), getString("ipv6"), getBoolean("enabled"), optInt("uid", 2000))

private fun WorldConfiguration.json(): JSONObject = when (this) {
    is NetworkSegment -> json()
    is NetworkAccessConfig -> json()
    is NetworkConverterConfig -> json()
    is HotspotConfig -> JSONObject().put("outputs", JSONArray().apply { outputs.forEach { put(it.json()) } })
        .put("accessPoints", JSONArray().apply {
            for (ap in accessPoints) put(JSONObject().put("input", ap.input).put("segment", ap.segment.json())
                .put("ssid", ap.ssid).put("passphrase", ap.passphrase).put("channel", ap.channel)
                .put("band", ap.band.name).put("auth", ap.auth.name)
                .put("mac", ap.mac).put("wps", ap.wps).put("pin", ap.pin)
                .put("wpsLockDisabled", ap.wpsLockDisabled).put("wpsRandomDefect", ap.wpsRandomDefect))
        })
        .put("access", JSONObject().put("whitelist", access.whitelist).put("allowed", JSONArray(access.allowed))
            .put("blocked", JSONArray(access.blocked)).put("names", JSONArray(access.names)))
        .put("fixed", fixed).put("requestedV4", requestedV4).put("requestedV6", requestedV6)
        .put("forwards", JSONArray().apply {
            for (rule in forwards) put(JSONObject().put("protocol", rule.protocol).put("external", rule.external)
                .put("destination", rule.destination).put("internal", rule.internalPort))
        })
    is WorldConfiguration.Outlet -> JSONObject().put("source", source ?: JSONObject.NULL)
    is WorldConfiguration.Filter -> JSONObject().put("types", JSONArray(types.map { it.name }))
    is WorldConfiguration.Valve -> JSONObject().put("limit", limit ?: JSONObject.NULL)
    is LogicGeneratorConfiguration -> JSONObject().put("types", JSONArray(types.map { it.name })).put("match", match.name)
    is LogicCalculatorConfiguration -> JSONObject().put("rows", JSONArray().apply {
        for (row in rows) put(JSONObject().put("c", row.c).put("d", row.d))
    })
    else -> error("未知的地图配置")
}

private fun JSONObject.configuration(default: WorldConfiguration?): WorldConfiguration {
    fun types() = getJSONArray("types").let { values ->
        List(values.length()) { FlowType.valueOf(values.getString(it)) }.toSet()
    }
    return when (default) {
        is NetworkSegment -> segment()
        is NetworkAccessConfig -> accessConfig()
        is NetworkConverterConfig -> converterConfig()
        is HotspotConfig -> HotspotConfig(List(3) { getJSONArray("outputs").getJSONObject(it).segment() },
            getJSONArray("accessPoints").let { aps -> List(aps.length()) { i ->
                val ap = aps.getJSONObject(i)
                WirelessAccessPoint(ap.getString("input"), ap.getJSONObject("segment").segment(),
                    ap.getString("ssid"), ap.getString("passphrase"), HotspotBand.valueOf(ap.getString("band")),
                    ap.getInt("channel"), HotspotAuth.valueOf(ap.getString("auth")),
                    ap.optString("mac"), ap.optBoolean("wps"), ap.optString("pin"),
                    ap.optBoolean("wpsLockDisabled"), ap.optBoolean("wpsRandomDefect"))
            } },
            getBoolean("fixed"), getString("requestedV4"), getString("requestedV6"),
            getJSONArray("forwards").let { rules -> List(rules.length()) { i ->
                val rule = rules.getJSONObject(i)
                PortForward(rule.getString("protocol"), rule.getInt("external"), rule.getString("destination"), rule.getInt("internal"))
            } }, optJSONObject("access")?.let { acl ->
                fun strings(key: String) = acl.getJSONArray(key).let { list -> List(list.length()) { list.getString(it) } }
                RouterAccess(acl.getBoolean("whitelist"), strings("allowed"), strings("blocked"), strings("names"))
            } ?: RouterAccess())
        is WorldConfiguration.Outlet -> WorldConfiguration.Outlet(if (isNull("source")) null else getString("source"))
        is WorldConfiguration.Filter -> WorldConfiguration.Filter(types())
        is WorldConfiguration.Valve -> WorldConfiguration.Valve(if (isNull("limit")) null else getInt("limit"))
        is LogicGeneratorConfiguration -> LogicGeneratorConfiguration(types(), LogicMatch.valueOf(getString("match")))
        is LogicCalculatorConfiguration -> LogicCalculatorConfiguration(List(4) { index ->
            val row = getJSONArray("rows").getJSONObject(index)
            LogicRow(row.getBoolean("c"), row.getBoolean("d"))
        })
        else -> error("模块没有对应的地图配置")
    }
}
