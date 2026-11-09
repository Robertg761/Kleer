package app.kleer.player

import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.ViewTreeObserver
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.kleer.playback.*
import kotlinx.coroutines.delay

private val SeekTrackInset = 12.dp

internal fun PlaybackState.canSeekRelative(): Boolean =
    phase !in setOf(PlaybackPhase.IDLE, PlaybackPhase.FAILED, PlaybackPhase.ENDED) &&
        seekability != Seekability.UNSEEKABLE

internal fun PlaybackState.knownDuration(): Long? = durationMs.takeIf { it > 0 }

/** One input owner, with preview separate from controller position and native history. */
internal class SeekInputOwner(
    private val controller: PlaybackController,
    private val view: View,
    private val lifecycle: Lifecycle,
) {
    var gesture by mutableStateOf(SeekGesture())
        private set
    var focused by mutableStateOf(false)
        private set
    private var windowFocused = view.hasWindowFocus()
    private var selectorOpen = false
    private var disposed = false
    private var sequence = 0L
    private data class Press(val keyCode: Int, val deviceId: Int, val downTime: Long, val id: Long)
    private var ownedPress: Press? = null
    // A canceled or completed physical press cannot restart from a duplicate initial DOWN.
    private var lastInitial: Press? = null

    private fun nextId(): Long? = if (sequence == Long.MAX_VALUE) null else ++sequence
    private fun available(key: Boolean = false): Boolean = !disposed && !selectorOpen &&
        windowFocused && view.hasWindowFocus() &&
        lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && (!key || focused || adopted)
    // A remote press that started while the controls were hidden continues as a normal seek gesture.
    private var adopted = false

    private fun context(key: Boolean = false): SeekGestureContext {
        val current = controller.state.value
        return SeekGestureContext(current.sourceGeneration, current.positionMs,
            current.knownDuration(), current.seekability, current.preferences,
            current.canSeekRelative() && available(key))
    }

    fun cancel() {
        gesture = gesture.reduce(context(), SeekGestureEvent.Cancel, SystemClock.uptimeMillis()).state
        ownedPress = null
    }

    fun setSelectorOpen(open: Boolean) {
        if (open) cancel()
        selectorOpen = open
    }

    fun focusChanged(hasFocus: Boolean) {
        if (!hasFocus && focused) cancel()
        focused = hasFocus
        if (hasFocus) adopted = false
    }

    /**
     * Left/Right pressed while the controls are hidden: start the same progressive gesture the seek
     * bar uses (preview while held, commit on release) before focus has moved to the bar.
     */
    fun adoptKeyPress(event: KeyEvent): Boolean {
        adopted = true
        val handled = nativeKey(event)
        if (event.action == KeyEvent.ACTION_UP) adopted = false
        return handled
    }

    fun windowFocusChanged(hasFocus: Boolean) {
        windowFocused = hasFocus
        if (!hasFocus) cancel()
    }

    fun lifecycleChanged() {
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) cancel()
    }

    fun dispose() { cancel(); disposed = true }

    fun contextChanged() {
        gesture = gesture.reduce(context(), SeekGestureEvent.ContextChanged, SystemClock.uptimeMillis()).state
    }

    private fun submit(event: SeekGestureEvent, key: Boolean = false) {
        val before = context(key)
        val result = gesture.reduce(before, event, SystemClock.uptimeMillis())
        gesture = result.state
        result.commit?.let { commit ->
            // Check again at the engine boundary, including mutations before recomposition.
            val current = context(key)
            if (current.enabled && current.sourceGeneration == commit.sourceGeneration &&
                current.preferences == before.preferences &&
                current.seekability == before.seekability &&
                (key || current.durationMs != null)) {
                controller.seekTo(seekTarget(commit.targetMs, 0, current.durationMs))
            }
        }
    }

    fun expire(expiry: SeekGestureExpiry) {
        submit(SeekGestureEvent.Expire(expiry.gestureId, expiry.sourceGeneration))
    }

    /** Only invoked by the target-local preview handler; all other navigation passes through. */
    fun nativeKey(event: KeyEvent): Boolean {
        val direction = when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND -> SeekDirection.BACKWARD
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> SeekDirection.FORWARD
            else -> return false
        }
        fun Press.matches(): Boolean = keyCode == event.keyCode && deviceId == event.deviceId &&
            downTime == event.downTime
        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (event.repeatCount > 0) {
                    val press = ownedPress?.takeIf { it.matches() } ?: return true
                    submit(SeekGestureEvent.KeyDown(press.id, direction, event.eventTime, isRepeat = true), key = true)
                } else {
                    // Duplicate initial DOWN is always a no-op, including after context
                    // invalidation or expiry removed the reducer's active gesture.
                    if (lastInitial?.matches() == true) return true
                    val press = Press(event.keyCode, event.deviceId, event.downTime, nextId() ?: return true)
                        .also { lastInitial = it; ownedPress = it }
                    submit(SeekGestureEvent.KeyDown(press.id, direction, event.eventTime), key = true)
                }
            }
            KeyEvent.ACTION_UP -> {
                val press = ownedPress?.takeIf { it.matches() } ?: return true
                submit(SeekGestureEvent.KeyUp(press.id, direction, event.eventTime,
                    canceled = event.flags and KeyEvent.FLAG_CANCELED != 0), key = true)
                ownedPress = null
            }
        }
        return true
    }

    fun beginDrag(fraction: Double): Long? {
        val current = context()
        val duration = current.durationMs ?: return null
        if (!current.enabled) return null
        val id = nextId() ?: return null
        ownedPress = null
        submit(SeekGestureEvent.DragStart(id, target(fraction, duration)))
        return id
    }

    fun dragTo(id: Long, fraction: Double) {
        val duration = context().durationMs ?: return cancel()
        submit(SeekGestureEvent.DragTo(id, target(fraction, duration)))
    }

    fun endDrag(id: Long, canceled: Boolean) {
        submit(SeekGestureEvent.DragEnd(id, canceled))
    }

    fun setProgress(fraction: Float): Boolean {
        if (!fraction.isFinite()) return false
        val before = context()
        if (before.durationMs == null) return false
        if (!before.enabled) return false
        cancel()
        val current = context()
        val duration = current.durationMs ?: return false
        if (!current.enabled || current.sourceGeneration != before.sourceGeneration ||
            current.preferences != before.preferences || current.seekability != before.seekability) return false
        controller.seekTo(target(fraction.toDouble(), duration))
        return true
    }

    fun seekStep(forward: Boolean) {
        val before = context()
        if (!before.enabled) return
        cancel()
        val current = context()
        if (!current.enabled || current.sourceGeneration != before.sourceGeneration ||
            current.preferences != before.preferences || current.seekability != before.seekability) return
        val step = current.preferences.seekStepMs
        controller.seekBy(if (forward) step else -step)
    }

    private fun target(fraction: Double, duration: Long): Long =
        (fraction.coerceIn(0.0, 1.0) * duration.toDouble()).toLong().coerceIn(0, duration)
}

@Composable
internal fun rememberSeekInputOwner(controller: PlaybackController): SeekInputOwner {
    val view = LocalView.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val owner = remember(controller, view, lifecycle) { SeekInputOwner(controller, view, lifecycle) }
    DisposableEffect(owner, view, lifecycle) {
        val tree = view.viewTreeObserver
        val windowListener = ViewTreeObserver.OnWindowFocusChangeListener(owner::windowFocusChanged)
        val lifecycleListener = LifecycleEventObserver { _, _ -> owner.lifecycleChanged() }
        tree.addOnWindowFocusChangeListener(windowListener)
        lifecycle.addObserver(lifecycleListener)
        onDispose {
            if (tree.isAlive) tree.removeOnWindowFocusChangeListener(windowListener)
            else view.viewTreeObserver.removeOnWindowFocusChangeListener(windowListener)
            lifecycle.removeObserver(lifecycleListener)
            owner.dispose()
        }
    }
    val state by controller.state.collectAsState()
    LaunchedEffect(owner, state.sourceGeneration, state.preferences, state.seekability, state.phase,
        state.knownDuration()) { owner.contextChanged() }
    val expiry = owner.gesture.expiry
    LaunchedEffect(owner, expiry) {
        if (expiry != null) {
            delay((expiry.uptimeMs - SystemClock.uptimeMillis()).coerceAtLeast(0))
            owner.expire(expiry)
        }
    }
    return owner
}

@Composable
internal fun SeekControl(owner: SeekInputOwner, state: PlaybackState, modifier: Modifier = Modifier, barHeight: Dp = 64.dp) {
    val duration = state.knownDuration()
    val position = owner.gesture.previewMs ?: state.positionMs
    val fraction = duration?.let { (position.coerceIn(0, it).toDouble() / it).toFloat() } ?: 0f
    // How much is already downloaded ahead of the playhead (debrid/HTTP buffer or torrent read-ahead).
    val buffered = duration?.let { (state.bufferedPositionMs.coerceIn(0, it).toDouble() / it).toFloat() } ?: 0f
    val enabled = state.canSeekRelative()
    val color = if (enabled) Color(0xFF77E2BB) else Color.Gray
    // 48dp (compact phone landscape) still meets the minimum touch target; the track is drawn centred.
    Box(modifier.fillMaxWidth().height(barHeight)
        .border(3.dp, if (owner.focused) Color.White else Color.Transparent)
        .semantics {
            contentDescription = "Seek position"
            stateDescription = when {
                !enabled -> "Unavailable for this source"
                duration == null -> "${formatPlaybackTime(position)} · Duration unavailable; use seek buttons"
                else -> "${formatPlaybackTime(position)} / ${formatPlaybackTime(duration)}"
            }
            progressBarRangeInfo = if (duration != null) ProgressBarRangeInfo(fraction, 0f..1f)
                else ProgressBarRangeInfo.Indeterminate
            if (!enabled) disabled()
            if (enabled && duration != null) setProgress(action = owner::setProgress)
        }
        .onFocusChanged { owner.focusChanged(it.isFocused) }
        .onPreviewKeyEvent { owner.nativeKey(it.nativeKeyEvent) }
        .focusable(enabled)
        // Tapping a point on the bar jumps there.
        .pointerInput(owner) {
            detectTapGestures(onTap = { offset ->
                val inset = SeekTrackInset.roundToPx()
                val trackWidth = size.width - inset * 2
                if (trackWidth > 0) owner.setProgress(((offset.x - inset) / trackWidth).coerceIn(0f, 1f))
            })
        }
        // Position/clock updates must not restart the pointer detector during a drag.
        .pointerInput(owner) {
            var dragId: Long? = null
            var x = 0f
            fun fraction(): Double {
                // Match the pixel rounding used by the Canvas padding below.
                val inset = SeekTrackInset.roundToPx()
                val trackWidth = size.width - inset * 2
                return if (trackWidth > 0) ((x - inset).toDouble() / trackWidth).coerceIn(0.0, 1.0) else 0.0
            }
            try {
                detectHorizontalDragGestures(
                    onDragStart = { offset ->
                        x = offset.x
                        dragId = owner.beginDrag(fraction())
                    },
                    onHorizontalDrag = { change, _ ->
                        x = change.position.x
                        dragId?.let { owner.dragTo(it, fraction()); change.consume() }
                    },
                    onDragEnd = { dragId?.let { owner.endDrag(it, canceled = false) }; dragId = null },
                    onDragCancel = { dragId?.let { owner.endDrag(it, canceled = true) }; dragId = null },
                )
            } finally {
                dragId?.let { owner.endDrag(it, canceled = true) }
            }
        }) {
        Canvas(Modifier.fillMaxSize().padding(horizontal = SeekTrackInset)) {
            val y = size.height / 2
            drawLine(Color.DarkGray, Offset(0f, y), Offset(size.width, y), 4.dp.toPx())
            if (enabled && buffered > fraction) drawLine(Color.Gray, Offset(size.width * fraction, y), Offset(size.width * buffered, y), 4.dp.toPx())
            drawLine(color, Offset(0f, y), Offset(size.width * fraction, y), 4.dp.toPx())
            drawCircle(color, 7.dp.toPx(), Offset(size.width * fraction, y))
        }
    }
}
