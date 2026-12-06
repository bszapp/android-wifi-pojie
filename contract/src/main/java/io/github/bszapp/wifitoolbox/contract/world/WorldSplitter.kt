package io.github.bszapp.wifitoolbox.contract.world

val WorldSplitterKind = ModuleKind("splitter", "分流器")

val WorldSplitterRecipes = FlowType.entries.map { type ->
    WorldRecipe(
        id = "splitter.${type.name.lowercase()}",
        kind = WorldSplitterKind,
        primary = type,
        output = type,
    )
}
