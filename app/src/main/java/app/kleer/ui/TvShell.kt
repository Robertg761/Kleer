package app.kleer.ui

import androidx.compose.runtime.Composable
import app.kleer.core.CoreFacade

/** TV uses a remote-oriented rail and its own Material theme tree. */
@Composable fun TvShell(core: CoreFacade, incomingLink: String?, onLinkConsumed: () -> Unit) = BrowseShell(core, true, incomingLink, onLinkConsumed)
