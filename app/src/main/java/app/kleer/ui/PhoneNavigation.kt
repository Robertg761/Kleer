package app.kleer.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp

internal class Destination(val name: String, val icon: ImageVector, val selectedIcon: ImageVector)

internal val Destinations = listOf(
    Destination("Home", Icons.Outlined.Home, Icons.Default.Home),
    Destination("Search", Icons.Outlined.Search, Icons.Default.Search),
    Destination("Library", KleerIcons.VideoLibraryOutlined, KleerIcons.VideoLibrary),
    Destination("Settings", Icons.Outlined.Settings, Icons.Default.Settings))

@Composable private fun navigationColors() = NavigationBarItemDefaults.colors(
    selectedIconColor = CinemaColors.Accent, selectedTextColor = CinemaColors.TextPrimary,
    indicatorColor = CinemaColors.AccentContainer,
    unselectedIconColor = CinemaColors.TextSecondary, unselectedTextColor = CinemaColors.TextSecondary)

/** Four stable destinations; addon management also has a direct header shortcut. */
@Composable internal fun PhoneNavigation(current: String, onSelect: (String) -> Unit, rail: Boolean = false) {
    if (LocalDensity.current.fontScale >= 1.5f) {
        // At large text sizes four labels cannot fit across a narrow phone without clipping.
        if (rail) Column(Modifier.width(168.dp).fillMaxHeight().background(CinemaColors.Surface1).verticalScroll(rememberScrollState()).padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Destinations.forEach { CinemaAction(it.name, Modifier.fillMaxWidth(), selected = current == it.name) { onSelect(it.name) } }
        } else Column(Modifier.fillMaxWidth().background(CinemaColors.Surface1).padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Destinations.chunked(2).forEach { pair ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    pair.forEach { CinemaAction(it.name, Modifier.weight(1f), selected = current == it.name) { onSelect(it.name) } }
                }
            }
        }
        return
    }
    if (rail) NavigationRail(containerColor = CinemaColors.Surface1, modifier = Modifier.width(88.dp).fillMaxHeight().verticalScroll(rememberScrollState())) {
        Destinations.forEach { destination ->
            val selected = current == destination.name
            NavigationRailItem(modifier = Modifier.height(64.dp), selected = selected, onClick = { onSelect(destination.name) },
                icon = { Icon(if (selected) destination.selectedIcon else destination.icon, contentDescription = null) },
                label = { Text(destination.name) },
                colors = NavigationRailItemDefaults.colors(selectedIconColor = CinemaColors.Accent, indicatorColor = CinemaColors.AccentContainer,
                    unselectedIconColor = CinemaColors.TextSecondary, selectedTextColor = CinemaColors.TextPrimary,
                    unselectedTextColor = CinemaColors.TextSecondary))
        }
    } else Column {
        Box(Modifier.fillMaxWidth().height(1.dp).background(CinemaColors.Outline))
        NavigationBar(containerColor = CinemaColors.Surface1, tonalElevation = 0.dp, windowInsets = WindowInsets(0, 0, 0, 0),
            modifier = Modifier.height(64.dp)) {
            Destinations.forEach { destination ->
                val selected = current == destination.name
                NavigationBarItem(selected = selected, onClick = { onSelect(destination.name) },
                    icon = { Icon(if (selected) destination.selectedIcon else destination.icon, contentDescription = null) },
                    label = { Text(destination.name, maxLines = 1) }, colors = navigationColors())
            }
        }
    }
}
