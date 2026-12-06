package io.github.bszapp.wifitoolbox.ui.widget.wifilist

import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.vector.ImageVector
import io.github.bszapp.wifitoolbox.ui.component.TagStyle
import io.github.bszapp.wifitoolbox.ui.model.MergedWifiGroup

data class WifiListAction(
    val text: String,
    val icon: ImageVector,
    val onClick: () -> Unit,
)

data class WifiListLabel(
    val key: String,
    val text: String,
    val style: TagStyle = TagStyle.Secondary,
    val icon: ImageVector? = null,
)

data class WifiListStatus(
    val text: String,
    val positive: Boolean,
)

data class WifiListItemExtension(
    val labels: List<WifiListLabel> = emptyList(),
    val status: WifiListStatus? = null,
    val primaryAction: WifiListAction? = null,
    val menuActions: List<WifiListAction> = emptyList(),
    val footer: (@Composable ColumnScope.() -> Unit)? = null,
)

interface WifiListPageExtension {
    val prioritizedNetworkIds: List<String>
    val bottomAction: WifiListAction?
    fun item(group: MergedWifiGroup): WifiListItemExtension
}
