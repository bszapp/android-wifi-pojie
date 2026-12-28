package io.github.bszapp.wifitoolbox.contract.settings

import io.github.bszapp.wifitoolbox.contract.world.*
import io.github.bszapp.wifitoolbox.contract.world.modules.logicCalculator.LogicCalculatorConfiguration
import io.github.bszapp.wifitoolbox.contract.world.modules.logicCalculator.LogicRow
import io.github.bszapp.wifitoolbox.contract.world.modules.logicGenerator.LogicGeneratorConfiguration
import io.github.bszapp.wifitoolbox.contract.world.modules.logicGenerator.LogicMatch
import io.github.bszapp.wifitoolbox.contract.world.modules.worldModuleContract
import io.github.bszapp.wifitoolbox.contract.world.modules.worldModuleKinds
import org.json.JSONArray
import org.json.JSONObject

/** 出口引用本次放置列表的下标。同一来源只创建一次，重启后无需沿用旧世界的模块编号。 */
data class WorldLayout(
    val modules: List<WorldModuleAddition>,
    val belts: List<WorldBelt>,
    val core: WorldCorePlacement? = null,
    val sources: Map<Int, Int> = emptyMap(),
) {
    init {
        require(sources.all { (slot, index) -> slot in 0..5 && index in modules.indices })
    }

    fun placement() = WorldPatch(
        mode = WorldEditMode.RESTORE,
        addModules = modules,
        addBelts = belts,
        corePlacement = core,
        coreSources = sources.map { (slot, index) ->
            WorldCoreSourceChange(slot, WorldModuleReference.Added(index))
        },
    )

    val portable get() = core == null && sources.isEmpty() && modules.none { it.coreOwned || it.kind.external } &&
        (modules.isNotEmpty() || belts.isNotEmpty())

    companion object {
        fun capture(world: WorldSnapshot): WorldLayout {
            val indices = world.modules.mapIndexed { index, module -> module.id to index }.toMap()
            return WorldLayout(
                world.modules.map { m ->
                    WorldModuleAddition(m.kind, m.x, m.y, m.turns, m.name, m.configuration, m.coreOwned)
                },
                world.belts, world.corePlacement,
                world.coreSources.associate { it.slot to indices.getValue(it.moduleId) },
            )
        }
    }
}

data class WorldBlueprint(val name: String, val description: String, val layout: WorldLayout) {
    init { require(name.isNotBlank() && layout.portable) }
}

class WorldLayoutSetting : ValueSetting<WorldLayout?>("worldLayout", null) {
    override fun toJsonValue() = current?.json()

    override fun loadFromJsonValue(value: Any?) {
        setLoadedValue((value as? JSONObject)?.let {
            runCatching { it.layout().also { layout -> require(layout.core != null) } }.getOrNull()
        })
    }
}

class WorldBlueprintsSetting : ValueSetting<List<WorldBlueprint>>("worldBlueprints", emptyList()) {
    override fun toJsonValue() = JSONArray().apply {
        for (item in current) put(JSONObject().put("name", item.name)
            .put("description", item.description).put("layout", item.layout.json()))
    }

    override fun loadFromJsonValue(value: Any?) {
        val array = value as? JSONArray
        setLoadedValue(List(array?.length() ?: 0) { index ->
            runCatching {
                val item = checkNotNull(array).getJSONObject(index)
                WorldBlueprint(item.getString("name"), item.optString("description"), item.getJSONObject("layout").layout())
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
            m.configuration?.let { put("configuration", it.json()) }
        })
    })
    put("belts", JSONArray().apply {
        for (belt in belts) put(JSONArray().put(belt.cell.x).put(belt.cell.y).put(belt.type.connections))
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
    val core = optJSONObject("core")
    val sources = core?.getJSONArray("sources")
    return WorldLayout(
        List(modules.length()) { i ->
            val m = modules.getJSONObject(i)
            val kind = kinds.getValue(m.getString("kind"))
            val config = m.optJSONObject("configuration")?.configuration(worldModuleContract(kind).defaultConfiguration)
            WorldModuleAddition(kind, m.getInt("x"), m.getInt("y"), m.getInt("turns"),
                m.getString("name"), config, m.optBoolean("coreOwned"))
        },
        List(belts.length()) { i ->
            val cell = belts.getJSONArray(i)
            WorldBelt(WorldCell(cell.getInt(0), cell.getInt(1)), WorldBeltType(cell.getInt(2)))
        },
        core?.let { WorldCorePlacement(it.getInt("x"), it.getInt("y"), it.getInt("turns")) },
        buildMap {
            if (sources != null) for (slot in 0..5) if (!sources.isNull(slot)) put(slot, sources.getInt(slot))
        },
    )
}

private fun WorldConfiguration.json(): JSONObject = when (this) {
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
