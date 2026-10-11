package app.kleer.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp

/** Four stable destinations; addon management also has a direct header shortcut. */
@Composable internal fun PhoneNavigation(current: String, onSelect: (String) -> Unit, rail: Boolean = false) {
    val destinations = listOf("Home" to Icons.Default.Home, "Search" to Icons.Default.Search,
        "Library" to Icons.Default.Favorite, "Settings" to Icons.Default.Settings)
    if (LocalDensity.current.fontScale >= 1.5f) {
        // At large text sizes four labels cannot fit across a narrow phone without clipping.
        if (rail) Column(Modifier.width(168.dp).fillMaxHeight().verticalScroll(rememberScrollState()).padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            destinations.forEach { (name, _) -> CinemaAction(name, Modifier.fillMaxWidth(), selected = current == name) { onSelect(name) } }
        } else Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            destinations.chunked(2).forEach { pair ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    pair.forEach { (name, _) -> CinemaAction(name, Modifier.weight(1f), selected = current == name) { onSelect(name) } }
                }
            }
        }
        return
    }
    if (rail) NavigationRail(containerColor = CinemaBackground, modifier = Modifier.width(88.dp).fillMaxHeight().verticalScroll(rememberScrollState())) {
        destinations.forEach { (name, icon) ->
            NavigationRailItem(modifier = Modifier.height(64.dp), selected = current == name, onClick = { onSelect(name) },
                icon = { Icon(icon, contentDescription = name) }, label = { Text(name) },
                colors = NavigationRailItemDefaults.colors(selectedIconColor = CinemaMint, indicatorColor = CinemaSurface,
                    unselectedIconColor = CinemaMuted, selectedTextColor = CinemaForeground, unselectedTextColor = CinemaMuted))
        }
    } else NavigationBar(containerColor = CinemaBackground, tonalElevation = 0.dp, windowInsets = WindowInsets(0, 0, 0, 0)) {
        destinations.forEach { (name, icon) ->
            NavigationBarItem(selected = current == name, onClick = { onSelect(name) },
                icon = { Icon(icon, contentDescription = null) }, label = { Text(name, maxLines = 1) },
                colors = NavigationBarItemDefaults.colors(selectedIconColor = CinemaMint, indicatorColor = CinemaSurface,
                    unselectedIconColor = CinemaMuted, selectedTextColor = CinemaForeground, unselectedTextColor = CinemaMuted))
        }
    }
}
