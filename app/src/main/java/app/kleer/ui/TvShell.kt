package app.kleer.ui

import androidx.compose.runtime.Composable
import app.kleer.core.CoreFacade
import app.kleer.imports.ImportInput

/** TV uses a remote-oriented rail and its own Material theme tree. */
@Composable fun TvShell(core: CoreFacade, incomingLink: String?, onLinkConsumed: () -> Unit,
    incomingImport: ImportInput? = null, onImportConsumed: () -> Unit = {}, openPlayerRequest: Int = 0,
    incomingResume: Pair<String, String>? = null, onResumeConsumed: () -> Unit = {}) = BrowseShell(core, true, incomingLink, onLinkConsumed,
    incomingImport, onImportConsumed, openPlayerRequest, incomingResume = incomingResume, onResumeConsumed = onResumeConsumed)
