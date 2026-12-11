package app.kleer.player

import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.ViewTreeObserver
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import app.kleer.ui.CinemaStyle
import app.kleer.ui.CinemaText
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.runtime.*
import app.kleer.ui.CinemaColors
import app.kleer.ui.LocalMotion
import app.kleer.ui.Motion
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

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
                // A key press is the viewer's own skip; a drag is a scrub ([app.kleer.playback.SkipBackSubtitles]).
                controller.seekTo(seekTarget(commit.targetMs, 0, current.durationMs), stepped = key)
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
    // Derived: this function cannot be skipped, so reading the whole state here would recompose its caller on every
    // position tick.
    val state = controller.state.collectAsState()
    val seekContext by remember(state) { derivedStateOf { state.value.run {
        listOf(sourceGeneration, preferences, seekability, phase, knownDuration()) } } }
    LaunchedEffect(owner, seekContext) { owner.contextChanged() }
    val expiry = owner.gesture.expiry
    LaunchedEffect(owner, expiry) {
        if (expiry != null) {
            // The reducer owns an uptime deadline, independent of Compose's frame clock.
            withContext(Dispatchers.Default) {
                delay((expiry.uptimeMs - SystemClock.uptimeMillis()).coerceAtLeast(0))
            }
            owner.expire(expiry)
        }
    }
    return owner
}

@Composable
internal fun SeekControl(owner: SeekInputOwner, state: PlaybackState, modifier: Modifier = Modifier, barHeight: Dp = 48.dp,
    /** The television timeline: a thinner track and thumb, and focusable even when the source cannot seek. */
    slim: Boolean = false) {
    val duration = state.knownDuration()
    val position = owner.gesture.previewMs ?: state.positionMs
    val fraction = duration?.let { (position.coerceIn(0, it).toDouble() / it).toFloat() } ?: 0f
    val buffered = duration?.let { (state.bufferedPositionMs.coerceIn(0, it).toDouble() / it).toFloat() } ?: 0f
    val enabled = state.canSeekRelative()
    val previewing = owner.gesture.previewMs != null
    val motion = LocalMotion.current
    // Focus and scrubbing share one "engaged" value: the track thickens and the thumb grows with a halo.
    val engaged = animateFloatAsState(if (enabled && (owner.focused || previewing)) 1f else 0f,
        motion.spring(Motion.FocusIn), label = "seek engaged")
    // Fill the gap between ~1 Hz position ticks; jumps (seek, commit, skip) snap instead of gliding.
    val gliding = state.phase == PlaybackPhase.PLAYING && state.playWhenReady && !previewing && !motion.reduced
    val shown = remember { Animatable(fraction) }
    var widthPx by remember { mutableIntStateOf(0) }
    LaunchedEffect(fraction, gliding) {
        val change = kotlin.math.abs(fraction - shown.value)
        // A film moves the thumb a fraction of a pixel per tick. Gliding that would redraw the overlay on every frame
        // for a movement nobody can see, so only a step of a few pixels (a short video) is animated.
        if (!gliding || change > 0.02f || change * widthPx < 3f) shown.snapTo(fraction)
        else shown.animateTo(fraction, tween(500, easing = LinearEasing))
    }
    val played = if (enabled) CinemaColors.Accent else CinemaColors.TextDisabled
    // Chapter marks change only with the file or its duration, never with the position.
    val marks = remember(state.chapters, duration) { chapterMarks(state.chapters, duration) }
    Box(modifier.fillMaxWidth().height(barHeight).onSizeChanged { widthPx = it.width }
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
        .focusable(enabled || slim)
        // A tap on the track seeks there. Drags consume their pointer first, so the two never both fire.
        .pointerInput(owner) {
            detectTapGestures { offset ->
                val inset = SeekTrackInset.roundToPx()
                val trackWidth = size.width - inset * 2
                if (trackWidth > 0) owner.setProgress(((offset.x - inset) / trackWidth).coerceIn(0f, 1f))
            }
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
        // Everything below reads animated values in the draw phase only.
        Canvas(Modifier.fillMaxSize().padding(horizontal = SeekTrackInset)) {
            val e = engaged.value
            val y = size.height / 2
            val thickness = (if (slim) 3.dp + 2.dp * e else 4.dp + 4.dp * e).toPx()
            val half = thickness / 2
            val inner = (size.width - thickness).coerceAtLeast(0f)
            fun x(f: Float) = half + inner * f.coerceIn(0f, 1f)
            drawLine(CinemaColors.ProgressTrack, Offset(x(0f), y), Offset(x(1f), y), thickness, StrokeCap.Round)
            if (buffered > 0f) drawLine(CinemaColors.GlassStrong, Offset(x(0f), y), Offset(x(buffered), y), thickness, StrokeCap.Round)
            val f = shown.value
            drawLine(played, Offset(x(0f), y), Offset(x(f), y), thickness, StrokeCap.Round)
            // Chapter starts: a short gap cut across the track, a few pixels wide.
            if (marks.isNotEmpty()) {
                val gap = (if (slim) 2.dp else 3.dp).toPx()
                val reach = thickness / 2 + 1.dp.toPx()
                // Marks closer than a few pixels to the last one drawn would merge into a band: they are left out.
                val apart = 4.dp.toPx() + gap
                var last = Float.NEGATIVE_INFINITY
                for (mark in marks) {
                    val at = x(mark)
                    if (at - last < apart) continue
                    drawLine(CinemaColors.Ink, Offset(at, y - reach), Offset(at, y + reach), gap)
                    last = at
                }
            }
            if (enabled || duration != null) {
                val radius = (if (slim) 4.dp + 3.dp * e else 6.dp + 3.dp * e).toPx()
                if (e > 0f) drawCircle(CinemaColors.Accent.copy(alpha = .35f * e), radius + (if (slim) 5.dp else 8.dp).toPx() * e, Offset(x(f), y))
                drawCircle(played, radius, Offset(x(f), y))
            }
        }
        if (previewing && duration != null) SeekBubble(seekBubbleText(state.chapters, position), fraction, engaged)
    }
}

/**
 * Time label floating above the thumb while scrubbing or seeking with the remote. It takes no layout space (it is
 * placed above the 48 dp control, inside the overlay's top padding) and is invisible to accessibility, which already
 * hears the position through the control's own state.
 */
private val SeekBubbleMaxWidth = 320.dp

@Composable private fun SeekBubble(text: String, fraction: Float, engaged: State<Float>) {
    CinemaText(text, Modifier
        .layout { measurable, constraints ->
            // A long chapter name ends in "…" instead of running across the whole screen.
            val placeable = measurable.measure(Constraints(maxWidth = minOf(constraints.maxWidth, SeekBubbleMaxWidth.roundToPx())))
            val inset = SeekTrackInset.roundToPx()
            val track = (constraints.maxWidth - inset * 2).coerceAtLeast(0)
            val x = (inset + track * fraction - placeable.width / 2f).toInt()
                .coerceIn(0, (constraints.maxWidth - placeable.width).coerceAtLeast(0))
            layout(0, 0) { placeable.place(IntOffset(x, -placeable.height - 2.dp.roundToPx())) }
        }
        .graphicsLayer { alpha = engaged.value }
        .clip(RoundedCornerShape(10.dp)).background(CinemaColors.Surface4)
        .padding(horizontal = 10.dp, vertical = 4.dp)
        .clearAndSetSemantics { },
        style = CinemaStyle.LabelL, tabular = true, maxLines = 1)
}
