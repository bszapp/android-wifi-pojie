package io.github.bszapp.wifitoolbox.contract.world

enum class ModuleStatus(val label: String) {
    IDLE("空闲"), WORKING("工作中"), BLOCKED("堵塞"), ERROR("异常")
}

enum class WorldRecipe(
    val kind: ModuleKind,
    val primary: FlowType? = null,
    val maximum: Int = 1,
    val extra: FlowType? = null, val output: FlowType? = null,
    val interfaceMode: Int? = null,
) {
    SYSTEM(ModuleKind.ANDROID, output = FlowType.ANDROID),
    RADIO(ModuleKind.INTERFACE, output = FlowType.INTERFACE),
    MANAGER(ModuleKind.CARD_MANAGER, FlowType.INTERFACE, output = FlowType.MANAGER, interfaceMode = 2),
    SYSTEM_MANAGED(ModuleKind.MANAGED, FlowType.ANDROID, output = FlowType.MANAGED),
    CARD_MANAGED(ModuleKind.MANAGED, FlowType.MANAGER, output = FlowType.MANAGED),
    MONITOR(ModuleKind.MONITOR, FlowType.INTERFACE, output = FlowType.MONITOR, interfaceMode = 6),
    SPLIT_MANAGED(ModuleKind.SPLITTER, FlowType.MANAGED, output = FlowType.MANAGED),
    SPLIT_MONITOR(ModuleKind.SPLITTER, FlowType.MONITOR, output = FlowType.MONITOR),
    SCAN(ModuleKind.SCANNER, FlowType.MANAGED, maximum = Int.MAX_VALUE, output = FlowType.SCAN),
    DATA(ModuleKind.NETWORK_DATA, FlowType.ANDROID, output = FlowType.NETWORK_DATA),
    DISPLAY(ModuleKind.CONNECTION, FlowType.SCAN),
    CONNECT(ModuleKind.CONNECTION, FlowType.SCAN, extra = FlowType.MANAGED),
    AUDIT(ModuleKind.AUDIT, FlowType.SCAN, extra = FlowType.MANAGED),
    CAPTURE(ModuleKind.CAPTURE, FlowType.MONITOR, maximum = Int.MAX_VALUE);

    fun acceptsIngredients(counts: Map<FlowType, Int>, mode: Int?): Boolean {
        if (counts.isNotEmpty() && interfaceMode != null && mode != interfaceMode) return false
        return counts.all { (type, count) ->
            (type == primary && count <= maximum) || (type == extra && count <= 1)
        }
    }

    fun matches(counts: Map<FlowType, Int>, mode: Int?): Boolean {
        if (!acceptsIngredients(counts, mode)) return false
        if (primary == null) return counts.isEmpty()
        return (counts[primary] ?: 0) in 1..maximum && (extra == null || counts[extra] == 1)
    }
}

val ModuleKind.recipes: List<WorldRecipe>
    get() = recipesByKind.getValue(this)

private val recipesByKind = WorldRecipe.entries.groupBy { it.kind }
