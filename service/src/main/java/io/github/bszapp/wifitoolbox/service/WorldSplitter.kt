package io.github.bszapp.wifitoolbox.service

import io.github.bszapp.wifitoolbox.contract.world.ModuleKind
import io.github.bszapp.wifitoolbox.contract.world.WorldSplitterKind

internal fun ModuleKind.isWorldSplitter(): Boolean = this == WorldSplitterKind
