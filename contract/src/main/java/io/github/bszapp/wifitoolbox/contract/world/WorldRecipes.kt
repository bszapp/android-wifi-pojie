package io.github.bszapp.wifitoolbox.contract.world

enum class ModuleStatus(val label: String) {
    IDLE("空闲"), WORKING("工作中"), BLOCKED("堵塞"), ERROR("异常")
}

enum class WorldRecipe(
    val kind: ModuleKind,
    val primary: FlowType? = null,
    val maximum: Int = 1,
    val extra: FlowType? = null,
    val extraMinimum: Int = 1,
    val extraMaximum: Int = 1,
    val output: FlowType? = null,
    val interfaceMode: Int? = null,
) {
    SYSTEM(ModuleKind.ANDROID, output = FlowType.MANAGED),
    RADIO(ModuleKind.INTERFACE, output = FlowType.INTERFACE),
    MANAGER(ModuleKind.CARD_MANAGER, FlowType.INTERFACE, output = FlowType.MANAGED, interfaceMode = 2),
    MONITOR_MANAGER(ModuleKind.CARD_MANAGER, FlowType.INTERFACE, output = FlowType.MONITOR, interfaceMode = 6),
    SPLIT_MANAGED(ModuleKind.SPLITTER, FlowType.MANAGED, output = FlowType.MANAGED),
    SPLIT_MONITOR(ModuleKind.SPLITTER, FlowType.MONITOR, output = FlowType.MONITOR),
    SCAN(ModuleKind.SCANNER, FlowType.MANAGED, maximum = Int.MAX_VALUE, output = FlowType.SCAN),
    DISPLAY(ModuleKind.CONNECTION, FlowType.SCAN),
    CONNECT(ModuleKind.CONNECTION, FlowType.SCAN, extra = FlowType.MANAGED,
        extraMaximum = Int.MAX_VALUE),
    AUDIT(ModuleKind.AUDIT, FlowType.SCAN, extra = FlowType.MANAGED,
        extraMinimum = 0, extraMaximum = Int.MAX_VALUE),
    CAPTURE(ModuleKind.CAPTURE, FlowType.MONITOR, maximum = Int.MAX_VALUE);

    fun acceptsIngredients(counts: Map<FlowType, Int>, mode: Int?): Boolean {
        if (counts.isNotEmpty() && interfaceMode != null && mode != interfaceMode) return false
        return counts.all { (type, count) ->
            (type == primary && count <= maximum) || (type == extra && count <= extraMaximum)
        }
    }

    fun matches(counts: Map<FlowType, Int>, mode: Int?): Boolean {
        if (!acceptsIngredients(counts, mode)) return false
        if (primary == null) return counts.isEmpty()
        return (counts[primary] ?: 0) in 1..maximum &&
            (extra == null || (counts[extra] ?: 0) in extraMinimum..extraMaximum)
    }
}

val ModuleKind.recipes: List<WorldRecipe>
    get() = recipesByKind.getValue(this)

private val recipesByKind = WorldRecipe.entries.groupBy { it.kind }
