package app.kleer.ui

import androidx.compose.runtime.Composable
import app.kleer.playback.PlaybackController

// Desktop stand-in: the desktop player (mpv) has no Clearer voices processing, so neither Settings nor the player
// shows a switch that would do nothing. The Android file is app/src/main/java/app/kleer/ui/ClearerVoicesSetting.kt.

@Suppress("UNUSED_PARAMETER")
@Composable
internal fun ClearerVoicesSettingRow(on: Boolean, onToggle: () -> Unit) {}

@Suppress("UNUSED_PARAMETER")
@Composable
internal fun ClearerVoicesPanelRow(controller: PlaybackController, on: Boolean, passthrough: Boolean) {}
