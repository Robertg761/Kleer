package app.kleer.features

import androidx.compose.material3.Switch
import androidx.compose.runtime.*
import androidx.compose.ui.semantics.Role
import androidx.datastore.preferences.core.*
import app.kleer.settings.collectAsState
import app.kleer.settings.profileKeyName
import app.kleer.ui.*

internal object Comfort {
    fun offer(profile: String) = stringPreferencesKey(profileKeyName(profile, "offer_paused_tv"))
    fun share(profile: String) = booleanPreferencesKey(profileKeyName(profile, "allow_paired_transfer"))
    val spoilers = booleanPreferencesKey("hide_episode_spoilers")
    val stale = booleanPreferencesKey("hide_old_progress")
    val wrap = booleanPreferencesKey("wrap_shelves")
    val shortcut = stringPreferencesKey("poster_hold")
    val margin = intPreferencesKey("tv_inset")
    val gestures = booleanPreferencesKey("swipe_levels")
    val haptic = booleanPreferencesKey("player_haptics")
    val autoPip = booleanPreferencesKey("auto_pip")
    val guard = booleanPreferencesKey("confirm_player_exit")
    val quality = intPreferencesKey("download_height")
    val delete = booleanPreferencesKey("remove_finished_download")
    val next = booleanPreferencesKey("queue_next_download")
    fun label(profile: String, id: String) = stringPreferencesKey(profileKeyName(profile,"shelf_$id"))
}

@Composable internal fun preference(key: Preferences.Key<Boolean>, default: Boolean = false): Boolean =
    LocalFeatureHost.current?.settings?.collectAsState(key, default)?.value ?: default

@Composable internal fun ComfortSwitch(env: FeatureEnv, key: Preferences.Key<Boolean>, title: String,
    hint: String, default: Boolean = false) {
    val on by env.settings.collectAsState(key, default)
    CinemaListRow(title, supporting = hint, role = Role.Switch, trailing = { Switch(on, null) },
        onClick = { env.settings.set(key, !on) })
}

@Composable internal fun ComfortSettings(env: FeatureEnv) {
    ComfortSwitch(env, Comfort.spoilers, "Hide spoilers", "Hide artwork and descriptions for unwatched episodes")
    ComfortSwitch(env, Comfort.stale, "Tidy Continue watching", "Hide titles untouched for 90 days. Progress stays in your library.")
    ComfortSwitch(env, Comfort.guard, "Confirm before leaving playback", "Press Back twice to leave a playing video")
    if (env.television) {
        ComfortSwitch(env, Comfort.wrap, "Loop poster rows", "Right from the last poster returns to the first")
        ChoiceRow("Screen margins", env.settings.collectAsState(Comfort.margin, 0).value,
            listOf("Default" to 0, "Small" to 12, "Medium" to 24, "Large" to 36), KleerIcons.Tune) { env.settings.set(Comfort.margin, it) }
        ChoiceRow("Hold OK on a poster", env.settings.collectAsState(Comfort.shortcut, "Actions").value,
            listOf("Actions","Play","Details").map { it to it }, KleerIcons.Tune) { env.settings.set(Comfort.shortcut, it) }
    } else if (app.kleer.playback.SeekPreviewSupport.available) {
        ComfortSwitch(env, Comfort.gestures, "Swipe controls", "Swipe up or down on the left for brightness or right for volume")
        ComfortSwitch(env, Comfort.haptic, "Playback vibrations", "Feel a tap when seeking or changing playback")
        ComfortSwitch(env, Comfort.autoPip, "Automatic picture in picture", "Keep playing in a small window when leaving Kleer", true)
    }
}

/** The paired keyboard never reads the TV field. Only the active, editable field accepts replacement text. */
internal object PairedText {
    var active: ((String) -> Unit)? = null
    @Composable fun register(enabled: Boolean, input: FieldInput, change: (String) -> Unit) {
        if (!enabled || input !in setOf(FieldInput.Text, FieldInput.Name, FieldInput.Email)) return
        val latest by rememberUpdatedState(change)
        DisposableEffect(Unit) {
            val receiver: (String) -> Unit = { latest(it) }
            active = receiver
            onDispose { if (active === receiver) active = null }
        }
    }
}

private fun placeKey(profile: String, type: String, id: String, video: String) =
    stringPreferencesKey(profileKeyName(profile, "place_" + java.util.UUID.nameUUIDFromBytes("$type/$id/$video".toByteArray())))

internal fun FeatureEnv.recordDevice(video: app.kleer.playback.NowPlaying, at: Long, label: String) {
    settings.set(placeKey(profileId, video.type, video.metaId, video.videoId), "$at|${label.take(60)}")
}

@Composable internal fun TrackDevice(env: FeatureEnv) {
    val profile = env.rememberProfileId()
    val player = env.playback
    LaunchedEffect(player, profile) {
        var last: app.kleer.playback.NowPlaying? = null
        var position = 0L
        fun save() {
            // Disposal can run after the account has closed. Don't reopen it just to save an idle player.
            val video = last ?: return
            last = null
            if (profile != env.profileId) return
            env.recordDevice(video, position, if (env.television) "This TV" else "This phone")
        }
        try {
            player.state.collect { state ->
                val current = player.nowPlaying.value
                if (last != current) save()
                if (state.phase == app.kleer.playback.PlaybackPhase.PLAYING && !state.live && player.directSource.value == null) {
                    last = current
                    position = state.positionMs
                } else if (state.phase != app.kleer.playback.PlaybackPhase.BUFFERING) save()
            }
        } finally { save() }
    }
}

@Composable internal fun playedOn(entry: app.kleer.core.LibraryEntry): String? {
    val env = LocalFeatureHost.current?.env ?: return null
    val key = placeKey(env.rememberProfileId(), entry.type, entry.id, entry.videoId ?: entry.id)
    val mark = env.settings.collectAsState(key, "").value
    val position = mark.substringBefore('|').toLongOrNull() ?: return null
    // A sync from elsewhere can replace the offset. Don't attribute another device's progress to this one.
    return mark.substringAfter('|').takeIf { kotlin.math.abs(entry.positionMs - position) < 2500L }
}
