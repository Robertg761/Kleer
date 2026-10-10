package app.kleer.playback

/** Media state and settings sampled by an adapter; no engine or UI owner is retained. */
data class SeekGestureContext(
    val sourceGeneration: Long,
    val positionMs: Long,
    val durationMs: Long?,
    val seekability: Seekability,
    val preferences: PlaybackPreferences = PlaybackPreferences(),
    val enabled: Boolean = true,
)

enum class SeekDirection { BACKWARD, FORWARD }

sealed interface SeekGestureEvent {
    data class KeyDown(
        val pressId: Long,
        val direction: SeekDirection,
        val eventUptimeMs: Long,
        val isRepeat: Boolean = false,
    ) : SeekGestureEvent

    data class KeyUp(
        val pressId: Long,
        val direction: SeekDirection,
        val eventUptimeMs: Long,
        val canceled: Boolean = false,
    ) : SeekGestureEvent

    data class DragStart(val dragId: Long, val targetMs: Long) : SeekGestureEvent
    data class DragTo(val dragId: Long, val targetMs: Long) : SeekGestureEvent
    data class DragEnd(val dragId: Long, val canceled: Boolean = false) : SeekGestureEvent
    data class Expire(val gestureId: Long, val sourceGeneration: Long) : SeekGestureEvent
    data object ContextChanged : SeekGestureEvent
    data object Cancel : SeekGestureEvent
}

data class SeekGestureExpiry(
    val gestureId: Long,
    val sourceGeneration: Long,
    val uptimeMs: Long,
)

data class SeekGestureCommit(val sourceGeneration: Long, val targetMs: Long)
data class SeekGestureResult(val state: SeekGesture, val commit: SeekGestureCommit? = null)

/**
 * Immutable input reducer. Repeated DOWN events alone advance the preview; the optional
 * deadline only cancels. Adapters must recheck a commit's generation before seeking.
 */
class SeekGesture private constructor(
    private val active: Active?,
    private val gestureSequence: Long,
    private val lastReceiptUptimeMs: Long?,
    private val lastKeyEventUptimeMs: Long?,
) {
    constructor() : this(null, 0, null, null)

    val previewMs: Long? get() = active?.previewMs
    val expiry: SeekGestureExpiry? get() = (active as? Key)?.let {
        SeekGestureExpiry(it.gestureId, it.origin.sourceGeneration, it.deadlineUptimeMs)
    }

    fun reduce(
        context: SeekGestureContext,
        event: SeekGestureEvent,
        receiptUptimeMs: Long,
    ): SeekGestureResult {
        // Context invalidation and explicit cancellation are synchronous even if an adapter
        // supplies a stale receipt time. Such a time must never keep an obsolete preview alive.
        val checked = with(active = retainedActive(context))
        val validReceipt = receiptUptimeMs >= 0 &&
            (lastReceiptUptimeMs == null || receiptUptimeMs >= lastReceiptUptimeMs)
        if (event == SeekGestureEvent.Cancel) {
            return checked.with(
                active = null,
                lastReceiptUptimeMs = if (validReceipt) receiptUptimeMs else lastReceiptUptimeMs,
            ).result()
        }
        if (!validReceipt) return checked.result()
        val received = checked.with(lastReceiptUptimeMs = receiptUptimeMs)
        if (!context.enabled || context.seekability == Seekability.UNSEEKABLE) {
            return received.with(active = null).result()
        }

        // A stale timer cannot cancel a different gesture even when that gesture happens
        // to be overdue. Normal inputs still check the current deadline before processing.
        if (event is SeekGestureEvent.Expire) return received.expire(event, receiptUptimeMs)
        val currentKey = received.active as? Key
        val current = if (currentKey != null && receiptUptimeMs >= currentKey.deadlineUptimeMs) {
            received.with(active = null)
        } else received

        return when (event) {
            is SeekGestureEvent.KeyDown -> current.keyDown(context, event, receiptUptimeMs)
            is SeekGestureEvent.KeyUp -> current.keyUp(context, event, receiptUptimeMs)
            is SeekGestureEvent.DragStart -> current.dragStart(context, event)
            is SeekGestureEvent.DragTo -> current.dragTo(context, event)
            is SeekGestureEvent.DragEnd -> current.dragEnd(context, event)
            SeekGestureEvent.ContextChanged -> current.result()
            SeekGestureEvent.Cancel, is SeekGestureEvent.Expire -> current.result()
        }
    }

    private fun keyDown(
        context: SeekGestureContext,
        event: SeekGestureEvent.KeyDown,
        receiptUptimeMs: Long,
    ): SeekGestureResult {
        if (!validKeyTime(event.eventUptimeMs, receiptUptimeMs)) return result()
        val key = active as? Key
        if (event.isRepeat) {
            if (key == null || key.pressId != event.pressId || key.direction != event.direction ||
                event.eventUptimeMs <= key.lastEventUptimeMs) return result()
            val advance = event.eventUptimeMs - key.lastStepUptimeMs >= 250
            val heldMs = event.eventUptimeMs - key.firstEventUptimeMs
            val multiplier = when {
                !key.origin.preferences.progressiveSeeking || heldMs < 1_000 -> 1
                heldMs < 3_000 -> 3
                else -> 6
            }
            val target = if (advance) seekTarget(
                key.previewMs,
                stepDelta(key.origin.preferences, key.direction, multiplier),
                context.durationMs,
            ) else key.previewMs
            return with(
                active = key.copy(
                    previewMs = target,
                    lastEventUptimeMs = event.eventUptimeMs,
                    lastStepUptimeMs = if (advance) event.eventUptimeMs else key.lastStepUptimeMs,
                    deadlineUptimeMs = deadline(receiptUptimeMs, 750),
                ),
                lastKeyEventUptimeMs = event.eventUptimeMs,
            ).result()
        }
        // An adapter assigns a new press identity only to a new physical press. Duplicate
        // initial DOWNs do not extend liveness or add a second initial step.
        if (key != null && key.pressId == event.pressId) return result()
        if (gestureSequence == Long.MAX_VALUE) return with(active = null).result()
        val gestureId = gestureSequence + 1
        return with(
            active = Key(
                origin = Origin(context.sourceGeneration, context.preferences),
                gestureId = gestureId,
                previewMs = seekTarget(context.positionMs,
                    stepDelta(context.preferences, event.direction, 1), context.durationMs),
                pressId = event.pressId,
                direction = event.direction,
                firstEventUptimeMs = event.eventUptimeMs,
                lastEventUptimeMs = event.eventUptimeMs,
                lastStepUptimeMs = event.eventUptimeMs,
                deadlineUptimeMs = deadline(receiptUptimeMs, 1_500),
            ),
            gestureSequence = gestureId,
            lastKeyEventUptimeMs = event.eventUptimeMs,
        ).result()
    }

    private fun keyUp(
        context: SeekGestureContext,
        event: SeekGestureEvent.KeyUp,
        receiptUptimeMs: Long,
    ): SeekGestureResult {
        val key = active as? Key ?: return result()
        if (key.pressId != event.pressId || key.direction != event.direction ||
            !validKeyTime(event.eventUptimeMs, receiptUptimeMs) ||
            event.eventUptimeMs < key.lastEventUptimeMs) return result()
        val finished = with(active = null, lastKeyEventUptimeMs = event.eventUptimeMs)
        return if (event.canceled) finished.result() else SeekGestureResult(
            finished,
            SeekGestureCommit(key.origin.sourceGeneration,
                seekTarget(key.previewMs, 0, context.durationMs)),
        )
    }

    private fun dragStart(
        context: SeekGestureContext,
        event: SeekGestureEvent.DragStart,
    ): SeekGestureResult {
        if (!positiveDuration(context.durationMs)) return result()
        if ((active as? Drag)?.dragId == event.dragId) return result()
        if (gestureSequence == Long.MAX_VALUE) return with(active = null).result()
        val gestureId = gestureSequence + 1
        return with(
            active = Drag(
                origin = Origin(context.sourceGeneration, context.preferences),
                gestureId = gestureId,
                previewMs = seekTarget(event.targetMs, 0, context.durationMs),
                dragId = event.dragId,
            ),
            gestureSequence = gestureId,
        ).result()
    }

    private fun dragTo(context: SeekGestureContext, event: SeekGestureEvent.DragTo): SeekGestureResult {
        val drag = active as? Drag ?: return result()
        if (drag.dragId != event.dragId) return result()
        return with(active = drag.copy(
            previewMs = seekTarget(event.targetMs, 0, context.durationMs),
        )).result()
    }

    private fun dragEnd(context: SeekGestureContext, event: SeekGestureEvent.DragEnd): SeekGestureResult {
        val drag = active as? Drag ?: return result()
        if (drag.dragId != event.dragId) return result()
        val finished = with(active = null)
        return if (event.canceled) finished.result() else SeekGestureResult(
            finished,
            SeekGestureCommit(drag.origin.sourceGeneration,
                seekTarget(drag.previewMs, 0, context.durationMs)),
        )
    }

    private fun expire(event: SeekGestureEvent.Expire, receiptUptimeMs: Long): SeekGestureResult {
        val key = active as? Key ?: return result()
        return if (key.gestureId == event.gestureId && key.origin.sourceGeneration == event.sourceGeneration &&
            receiptUptimeMs >= key.deadlineUptimeMs) with(active = null).result() else result()
    }

    private fun retainedActive(context: SeekGestureContext): Active? {
        val current = active ?: return null
        if (!context.enabled || context.seekability == Seekability.UNSEEKABLE ||
            current.origin.sourceGeneration != context.sourceGeneration ||
            current.origin.preferences != context.preferences ||
            (current is Drag && !positiveDuration(context.durationMs))) return null
        val target = seekTarget(current.previewMs, 0, context.durationMs)
        return when (current) {
            is Key -> current.copy(previewMs = target)
            is Drag -> current.copy(previewMs = target)
        }
    }

    private fun validKeyTime(eventUptimeMs: Long, receiptUptimeMs: Long): Boolean =
        eventUptimeMs >= 0 && eventUptimeMs <= receiptUptimeMs &&
            (lastKeyEventUptimeMs == null || eventUptimeMs >= lastKeyEventUptimeMs)

    private fun with(
        active: Active? = this.active,
        gestureSequence: Long = this.gestureSequence,
        lastReceiptUptimeMs: Long? = this.lastReceiptUptimeMs,
        lastKeyEventUptimeMs: Long? = this.lastKeyEventUptimeMs,
    ) = SeekGesture(active, gestureSequence, lastReceiptUptimeMs, lastKeyEventUptimeMs)

    private fun result() = SeekGestureResult(this)

    private data class Origin(val sourceGeneration: Long, val preferences: PlaybackPreferences)

    private sealed interface Active {
        val origin: Origin
        val gestureId: Long
        val previewMs: Long
    }

    private data class Key(
        override val origin: Origin,
        override val gestureId: Long,
        override val previewMs: Long,
        val pressId: Long,
        val direction: SeekDirection,
        val firstEventUptimeMs: Long,
        val lastEventUptimeMs: Long,
        val lastStepUptimeMs: Long,
        val deadlineUptimeMs: Long,
    ) : Active

    private data class Drag(
        override val origin: Origin,
        override val gestureId: Long,
        override val previewMs: Long,
        val dragId: Long,
    ) : Active
}

private fun positiveDuration(durationMs: Long?): Boolean = durationMs != null && durationMs > 0

private fun deadline(receiptUptimeMs: Long, timeoutMs: Long): Long =
    if (receiptUptimeMs > Long.MAX_VALUE - timeoutMs) Long.MAX_VALUE else receiptUptimeMs + timeoutMs

private fun stepDelta(preferences: PlaybackPreferences, direction: SeekDirection, multiplier: Int): Long {
    // Validated preference steps are at most 60 seconds, so the largest multiplied step
    // is 360000 ms. Saturated media-position addition is owned by seekTarget.
    val step = preferences.seekStepMs * multiplier
    return if (direction == SeekDirection.FORWARD) step else -step
}
