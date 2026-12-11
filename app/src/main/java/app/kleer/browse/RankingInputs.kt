package app.kleer.browse

import app.kleer.core.CoreSnapshot
import app.kleer.playback.ViewerLanguages

/**
 * What Play's choice of a source depends on besides the listing itself and the title: equal fingerprints mean the same
 * listing would be ranked the same way. A source chosen ahead of time ([NextEpisodePrefetch]) is only started while
 * the fingerprint it was chosen under still holds. A new input to the ranking (a viewer's source preferences, say) is
 * one more line here.
 */
internal fun rankingFingerprint(
    snapshot: CoreSnapshot,
    viewerLanguages: List<String> = ViewerLanguages.current(),
    preferences: SourcePreferences = SourcePreferencesRuntime.live(),
): List<Any?> = listOf(
    // The release languages held against a source (wantedLanguages).
    viewerLanguages,
    // A source from an addon removed or turned off since cannot be started.
    snapshot.addons.filter { it.enabled }.map { it.key }.sorted(),
    // The viewer's quality ceiling, size limit and preferred kind of release (a data class: equal when the same).
    preferences,
)
