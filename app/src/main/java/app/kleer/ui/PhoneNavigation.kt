package app.kleer.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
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
/**
 * The phone's tab bar, or in landscape ([rail]) its side rail. The rail also carries what the portrait logo bar does
 * ([onAddons], the [profile] avatar), so landscape needs no bar across the top of its short screen.
 */
@Composable internal fun PhoneNavigation(current: String, onSelect: (String) -> Unit, rail: Boolean = false,
    onAddons: (() -> Unit)? = null, profile: RailProfile? = null, onProfile: () -> Unit = {}) {
    val avatar: @Composable () -> Unit = {
        if (profile != null) Box(Modifier.size(48.dp).clip(CinemaShapes.Circle)
            .actionCursor()
            .clickable(role = Role.Button, onClickLabel = "Switch profile", onClick = onProfile)
            .semantics { contentDescription = "Profile: ${profile.name}" }, contentAlignment = Alignment.Center) {
            app.kleer.account.ProfileAvatar(profile.name, profile.color, 32.dp)
        }
    }
    if (LocalDensity.current.fontScale >= 1.5f) {
        // At large text sizes four labels cannot fit across a narrow phone without clipping.
        if (rail) Column(Modifier.width(168.dp).fillMaxHeight().background(CinemaColors.Surface1).verticalScroll(rememberScrollState()).padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            avatar()
            Destinations.forEach { CinemaAction(it.name, Modifier.fillMaxWidth(), selected = current == it.name) { onSelect(it.name) } }
            if (onAddons != null) CinemaAction("Addons", Modifier.fillMaxWidth(), selected = false) { onAddons() }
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
    if (rail) NavigationRail(containerColor = CinemaColors.Surface1, modifier = Modifier.width(88.dp).fillMaxHeight().verticalScroll(rememberScrollState()),
        header = if (profile != null) ({ avatar() }) else null) {
        Destinations.forEach { destination ->
            val selected = current == destination.name
            NavigationRailItem(modifier = Modifier.height(64.dp).actionCursor(), selected = selected, onClick = { onSelect(destination.name) },
                icon = { Icon(if (selected) destination.selectedIcon else destination.icon, contentDescription = null) },
                label = { Text(destination.name) },
                colors = NavigationRailItemDefaults.colors(selectedIconColor = CinemaColors.Accent, indicatorColor = CinemaColors.AccentContainer,
                    unselectedIconColor = CinemaColors.TextSecondary, selectedTextColor = CinemaColors.TextPrimary,
                    unselectedTextColor = CinemaColors.TextSecondary))
        }
        if (onAddons != null) NavigationRailItem(modifier = Modifier.height(64.dp).actionCursor(), selected = false, onClick = onAddons,
            icon = { Icon(KleerIcons.Extension, contentDescription = null) }, label = { Text("Addons") },
            colors = NavigationRailItemDefaults.colors(unselectedIconColor = CinemaColors.TextSecondary, unselectedTextColor = CinemaColors.TextSecondary))
    } else Column {
        Box(Modifier.fillMaxWidth().height(1.dp).background(CinemaColors.Outline))
        NavigationBar(containerColor = CinemaColors.Surface1, tonalElevation = 0.dp, windowInsets = WindowInsets(0, 0, 0, 0),
            modifier = Modifier.height(64.dp)) {
            Destinations.forEach { destination ->
                val selected = current == destination.name
                NavigationBarItem(modifier = Modifier.actionCursor(), selected = selected, onClick = { onSelect(destination.name) },
                    icon = { Icon(if (selected) destination.selectedIcon else destination.icon, contentDescription = null) },
                    label = { Text(destination.name, maxLines = 1) }, colors = navigationColors())
            }
        }
    }
}
