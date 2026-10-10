package app.kleer.playback

import org.junit.Assert.*
import org.junit.Test

class SeekGestureTest {
    private val forward = SeekDirection.FORWARD
    private val backward = SeekDirection.BACKWARD

    private fun context(
        positionMs: Long = 50_000,
        durationMs: Long? = 1_000_000,
        sourceGeneration: Long = 7,
        seekability: Seekability = Seekability.SEEKABLE,
        preferences: PlaybackPreferences = PlaybackPreferences(),
        enabled: Boolean = true,
    ) = SeekGestureContext(sourceGeneration, positionMs, durationMs, seekability, preferences, enabled)

    /** Only folds real reducer outputs; it invents neither preview nor engine effects. */
    private class Input(var context: SeekGestureContext) {
        var state = SeekGesture()
        val commits = mutableListOf<SeekGestureCommit>()

        fun send(event: SeekGestureEvent, receipt: Long): SeekGestureResult {
            val result = state.reduce(context, event, receipt)
            state = result.state
            result.commit?.let(commits::add)
            return result
        }

        fun down(
            at: Long,
            press: Long = 1,
            direction: SeekDirection = SeekDirection.FORWARD,
            repeat: Boolean = false,
            receipt: Long = at,
        ) = send(SeekGestureEvent.KeyDown(press, direction, at, repeat), receipt)

        fun up(
            at: Long,
            press: Long = 1,
            direction: SeekDirection = SeekDirection.FORWARD,
            canceled: Boolean = false,
            receipt: Long = at,
        ) = send(SeekGestureEvent.KeyUp(press, direction, at, canceled), receipt)

        fun expire(at: Long, token: SeekGestureExpiry = requireNotNull(state.expiry)) =
            send(SeekGestureEvent.Expire(token.gestureId, token.sourceGeneration), at)
    }

    @Test fun singlePressPreviewsOneStepAndCommitsOnlyOnMatchingNormalUp() {
        val input = Input(context())
        input.down(100)
        assertEquals(60_000L, input.state.previewMs)
        assertTrue(input.commits.isEmpty())
        input.up(200)
        assertEquals(listOf(SeekGestureCommit(7, 60_000)), input.commits)
        assertNull(input.state.previewMs)
        assertNull(input.state.expiry)
        input.up(201)
        assertEquals(1, input.commits.size)
    }

    @Test fun backwardPressUsesMediaMillisecondsEvenAtCustomPlaybackSpeed() {
        val input = Input(context(preferences = PlaybackPreferences(options = PlaybackOptions(speed = 2f))))
        input.down(0, direction = backward)
        assertEquals(40_000L, input.state.previewMs)
        input.up(100, direction = backward)
        assertEquals(listOf(SeekGestureCommit(7, 40_000)), input.commits)
    }

    @Test fun separateQuickTapsCanEachCommitWithoutAThrottleBetweenGestures() {
        val input = Input(context())
        input.down(0)
        input.up(20)
        input.context = input.context.copy(positionMs = 60_000)
        input.down(30, press = 2)
        input.up(40, press = 2)
        assertEquals(listOf(SeekGestureCommit(7, 60_000), SeekGestureCommit(7, 70_000)), input.commits)
    }

    @Test fun duplicateInitialDownDoesNotAddAnotherStepOrRenewInitialGrace() {
        val input = Input(context())
        input.down(100)
        input.down(200)
        assertEquals(60_000L, input.state.previewMs)
        assertEquals(1_600L, input.state.expiry?.uptimeMs)
        assertTrue(input.commits.isEmpty())
    }

    @Test fun orphanRepeatAndUpNeverInventAGestureOrCommit() {
        val input = Input(context())
        input.down(500, repeat = true)
        input.up(600)
        assertNull(input.state.previewMs)
        assertNull(input.state.expiry)
        assertTrue(input.commits.isEmpty())
    }

    @Test fun repeatsAdvanceAtMostOncePer250msAndAccumulateFromPreview() {
        val input = Input(context())
        input.down(0)
        input.context = input.context.copy(positionMs = 1_000)
        input.down(249, repeat = true)
        assertEquals(60_000L, input.state.previewMs)
        input.down(250, repeat = true)
        assertEquals(70_000L, input.state.previewMs)
        input.down(499, repeat = true)
        assertEquals(70_000L, input.state.previewMs)
        input.down(500, repeat = true)
        assertEquals(80_000L, input.state.previewMs)
        assertTrue(input.commits.isEmpty())
        input.up(501)
        assertEquals(listOf(SeekGestureCommit(7, 80_000)), input.commits)
    }

    @Test fun accelerationUsesExactOneAndThreeSecondBoundaries() {
        for ((heldMs, expected) in listOf(999L to 20_000L, 1_000L to 40_000L,
            2_999L to 130_000L, 3_000L to 160_000L)) {
            val input = Input(context(positionMs = 0))
            input.down(0)
            if (heldMs > 1_000) {
                input.down(1_000, repeat = true)
                input.down(1_700, repeat = true)
                input.down(2_400, repeat = true)
            }
            input.down(heldMs, repeat = true)
            assertEquals("hold=$heldMs", expected, input.state.previewMs)
            assertTrue(input.commits.isEmpty())
        }
    }

    @Test fun disablingProgressiveSeekingRetainsOneBaseStepAtLongHolds() {
        val input = Input(context(positionMs = 0, preferences = PlaybackPreferences(
            seekStepMs = 20_000, progressiveSeeking = false)))
        input.down(0)
        for (at in listOf(1_000L, 1_700L, 2_400L, 3_000L)) input.down(at, repeat = true)
        assertEquals(100_000L, input.state.previewMs)
        input.up(3_100)
        assertEquals(listOf(SeekGestureCommit(7, 100_000)), input.commits)
    }

    @Test fun sparseRepeatsApplyOneStepWithoutCatchingUpMissedIntervals() {
        val input = Input(context(positionMs = 0))
        input.down(0)
        input.down(1_400, repeat = true)
        assertEquals(40_000L, input.state.previewMs)
        input.down(2_100, repeat = true)
        assertEquals(70_000L, input.state.previewMs)
        input.up(2_101)
        assertEquals(listOf(SeekGestureCommit(7, 70_000)), input.commits)
    }

    @Test fun accelerationUsesEventUptimeWhileLivenessUsesReceiptUptime() {
        val input = Input(context(positionMs = 0))
        input.down(1_000, receipt = 5_000)
        input.down(2_000, repeat = true, receipt = 5_250)
        assertEquals(40_000L, input.state.previewMs)
        assertEquals(6_000L, input.state.expiry?.uptimeMs)
        input.up(2_001, receipt = 5_251)
        assertEquals(listOf(SeekGestureCommit(7, 40_000)), input.commits)
    }

    @Test fun staleAndNonmonotonicRepeatsDoNotAdvanceOrRefreshLiveness() {
        val input = Input(context())
        input.down(100)
        input.down(400, repeat = true)
        input.down(399, repeat = true, receipt = 500)
        input.down(400, repeat = true, receipt = 600)
        assertEquals(70_000L, input.state.previewMs)
        assertEquals(1_150L, input.state.expiry?.uptimeMs)
        input.expire(1_150)
        assertNull(input.state.previewMs)
        assertTrue(input.commits.isEmpty())
    }

    @Test fun nonmonotonicUpDoesNotCommitAndValidMatchingUpCanStillFinish() {
        val input = Input(context())
        input.down(100)
        input.down(400, repeat = true)
        input.up(399, receipt = 500)
        assertEquals(70_000L, input.state.previewMs)
        assertTrue(input.commits.isEmpty())
        input.up(401, receipt = 501)
        assertEquals(listOf(SeekGestureCommit(7, 70_000)), input.commits)
    }

    @Test fun holdingAtAnEndpointCannotWrapOrCommitUntilUp() {
        for ((position, direction, expected) in listOf(
            Triple(5_000L, backward, 0L), Triple(995_000L, forward, 1_000_000L))) {
            val input = Input(context(positionMs = position))
            input.down(0, direction = direction)
            input.down(1_000, direction = direction, repeat = true)
            assertEquals(expected, input.state.previewMs)
            assertTrue(input.commits.isEmpty())
            input.up(1_001, direction = direction)
            assertEquals(listOf(SeekGestureCommit(7, expected)), input.commits)
        }
    }

    @Test fun relativeSeekingSaturatesLongWithoutLosingUnknownDurationSupport() {
        val forwardInput = Input(context(positionMs = Long.MAX_VALUE - 5, durationMs = null,
            seekability = Seekability.UNKNOWN))
        forwardInput.down(0)
        assertEquals(Long.MAX_VALUE, forwardInput.state.previewMs)
        forwardInput.up(1)
        assertEquals(listOf(SeekGestureCommit(7, Long.MAX_VALUE)), forwardInput.commits)

        val backwardInput = Input(context(positionMs = 5, durationMs = null))
        backwardInput.down(0, direction = backward)
        assertEquals(0L, backwardInput.state.previewMs)
    }

    @Test fun negativeDurationIsUnknownButZeroDurationClampsRelativePreviewToZero() {
        for ((duration, expected) in listOf(-1L to 60_000L, 0L to 0L)) {
            val input = Input(context(durationMs = duration))
            input.down(0)
            assertEquals(expected, input.state.previewMs)
        }
    }

    @Test fun negativeActualPositionIsNormalizedBeforeTheInitialRelativeStep() {
        val input = Input(context(positionMs = Long.MIN_VALUE, durationMs = null))
        input.down(0)
        assertEquals(10_000L, input.state.previewMs)
        input.up(100)
        assertEquals(listOf(SeekGestureCommit(7, 10_000)), input.commits)
    }

    @Test fun watchdogDeadlineSaturatesInsteadOfWrappingAtLongLimit() {
        val input = Input(context())
        input.down(Long.MAX_VALUE - 100)
        assertEquals(Long.MAX_VALUE, input.state.expiry?.uptimeMs)
        input.up(Long.MAX_VALUE - 99)
        assertEquals(listOf(SeekGestureCommit(7, 60_000)), input.commits)
    }

    @Test fun reversalDiscardsPreviewAndRestartsFromLatestActualPosition() {
        val input = Input(context())
        input.down(0)
        input.down(1_000, repeat = true)
        assertEquals(90_000L, input.state.previewMs)
        input.context = input.context.copy(positionMs = 55_000)
        input.down(1_100, press = 2, direction = backward)
        assertEquals(45_000L, input.state.previewMs)
        input.down(1_350, press = 2, direction = backward, repeat = true)
        assertEquals(35_000L, input.state.previewMs)
        input.up(1_400, press = 2, direction = backward)
        assertEquals(listOf(SeekGestureCommit(7, 35_000)), input.commits)
    }

    @Test fun oldDirectionUpAndRepeatCannotReplaceOrCommitReversedGesture() {
        val input = Input(context())
        input.down(0)
        input.down(100, press = 2, direction = backward)
        input.down(350, repeat = true)
        input.up(400)
        assertEquals(40_000L, input.state.previewMs)
        assertTrue(input.commits.isEmpty())
        input.up(450, press = 2, direction = backward)
        assertEquals(listOf(SeekGestureCommit(7, 40_000)), input.commits)
    }

    @Test fun freshSameDirectionPressRestartsInsteadOfCommittingOldPreview() {
        val input = Input(context())
        input.down(0)
        input.down(250, repeat = true)
        input.context = input.context.copy(positionMs = 52_000)
        input.down(300, press = 2)
        assertEquals(62_000L, input.state.previewMs)
        input.up(350)
        assertTrue(input.commits.isEmpty())
        input.up(400, press = 2)
        assertEquals(listOf(SeekGestureCommit(7, 62_000)), input.commits)
    }

    @Test fun mismatchingDirectionCannotCommitEvenWithAMatchingPressId() {
        val input = Input(context())
        input.down(0)
        input.up(100, direction = backward)
        assertTrue(input.commits.isEmpty())
        input.up(200)
        assertEquals(listOf(SeekGestureCommit(7, 60_000)), input.commits)
    }

    @Test fun lostUpExpiresAtInitialGraceAndDoesNotCommit() {
        val input = Input(context())
        input.down(100)
        assertEquals(1_600L, input.state.expiry?.uptimeMs)
        input.expire(1_599)
        assertEquals(60_000L, input.state.previewMs)
        input.expire(1_600)
        assertNull(input.state.previewMs)
        assertNull(input.state.expiry)
        input.up(1_601)
        assertTrue(input.commits.isEmpty())
    }

    @Test fun throttledRealRepeatRenews750msLivenessWithoutMovingPreview() {
        val input = Input(context())
        input.down(0)
        input.down(100, repeat = true)
        assertEquals(60_000L, input.state.previewMs)
        assertEquals(850L, input.state.expiry?.uptimeMs)
        input.down(200, repeat = true)
        assertEquals(60_000L, input.state.previewMs)
        assertEquals(950L, input.state.expiry?.uptimeMs)
        input.expire(949)
        assertEquals(60_000L, input.state.previewMs)
        input.expire(950)
        assertNull(input.state.previewMs)
        assertTrue(input.commits.isEmpty())
    }

    @Test fun delayedUpCannotCommitAnExpiredGestureEvenWhenTimerHasNotRun() {
        val input = Input(context())
        input.down(0)
        input.up(100, receipt = 1_500)
        assertNull(input.state.previewMs)
        assertTrue(input.commits.isEmpty())
    }

    @Test fun repeatArrivingAfterDeadlineCannotReviveLostUpGesture() {
        val input = Input(context())
        input.down(0)
        input.down(1_500, repeat = true)
        input.up(1_501)
        assertNull(input.state.previewMs)
        assertTrue(input.commits.isEmpty())
    }

    @Test fun staleTimerFromCanceledGestureCannotExpireANewerPress() {
        val input = Input(context())
        input.down(0)
        val oldToken = requireNotNull(input.state.expiry)
        input.send(SeekGestureEvent.Cancel, 100)
        input.down(200, press = 2)
        val newToken = requireNotNull(input.state.expiry)
        assertNotEquals(oldToken.gestureId, newToken.gestureId)
        input.expire(1_500, oldToken)
        assertEquals(60_000L, input.state.previewMs)
        input.up(1_600, press = 2)
        assertEquals(listOf(SeekGestureCommit(7, 60_000)), input.commits)
    }

    @Test fun renewedDeadlineRejectsEarlierScheduledExpiryForTheSameGesture() {
        val input = Input(context())
        input.down(0)
        val initial = requireNotNull(input.state.expiry)
        input.down(1_000, repeat = true)
        input.expire(1_500, initial)
        assertEquals(90_000L, input.state.previewMs)
        assertEquals(1_750L, input.state.expiry?.uptimeMs)
        input.up(1_600)
        assertEquals(listOf(SeekGestureCommit(7, 90_000)), input.commits)
    }

    @Test fun expiryWithWrongSourceGenerationIsInert() {
        val input = Input(context())
        input.down(0)
        val token = requireNotNull(input.state.expiry)
        input.send(SeekGestureEvent.Expire(token.gestureId, 6), 100)
        assertEquals(60_000L, input.state.previewMs)
        input.up(200)
        assertEquals(listOf(SeekGestureCommit(7, 60_000)), input.commits)
    }

    @Test fun canceledUpDiscardsPreviewAndLaterNormalUpCannotCommit() {
        val input = Input(context())
        input.down(0)
        input.down(250, repeat = true)
        input.up(300, canceled = true)
        input.up(400)
        assertNull(input.state.previewMs)
        assertNull(input.state.expiry)
        assertTrue(input.commits.isEmpty())
    }

    @Test fun explicitFocusLifecycleDisposalCancellationNeverCommits() {
        val input = Input(context())
        input.down(0)
        input.send(SeekGestureEvent.Cancel, 100)
        input.send(SeekGestureEvent.Cancel, 101)
        input.up(200)
        input.down(300, repeat = true)
        assertNull(input.state.previewMs)
        assertNull(input.state.expiry)
        assertTrue(input.commits.isEmpty())
    }

    @Test fun sourceReplacementCancelsBeforeAnyStaleTerminalCanCommit() {
        val input = Input(context())
        input.down(0)
        input.context = input.context.copy(sourceGeneration = 8)
        input.up(100)
        assertNull(input.state.previewMs)
        assertTrue(input.commits.isEmpty())
        input.down(200, press = 2)
        input.up(300, press = 2)
        assertEquals(listOf(SeekGestureCommit(8, 60_000)), input.commits)
    }

    @Test fun sourceChangeCancelsSynchronouslyWithoutWaitingForAnotherInput() {
        val input = Input(context())
        input.down(0)
        input.context = input.context.copy(sourceGeneration = 8)
        input.send(SeekGestureEvent.ContextChanged, 100)
        assertNull(input.state.previewMs)
        assertNull(input.state.expiry)
        assertTrue(input.commits.isEmpty())
    }

    @Test fun legitimateNewDownAfterSourceChangeStartsFromNewActualPosition() {
        val input = Input(context())
        input.down(0)
        input.context = input.context.copy(sourceGeneration = 8, positionMs = 20_000)
        input.down(100, press = 2)
        assertEquals(30_000L, input.state.previewMs)
        input.up(200)
        assertTrue(input.commits.isEmpty())
        input.up(300, press = 2)
        assertEquals(listOf(SeekGestureCommit(8, 30_000)), input.commits)
    }

    @Test fun preferenceChangeAlsoCancelsAtTerminalWithoutARefreshCallback() {
        val input = Input(context())
        input.down(0)
        input.context = input.context.copy(preferences = PlaybackPreferences(seekStepMs = 20_000))
        input.up(100)
        assertNull(input.state.previewMs)
        assertTrue(input.commits.isEmpty())
    }

    @Test fun midgesturePreferenceChangesCancelRatherThanReinterpretPreview() {
        val changes = listOf(
            PlaybackPreferences(seekStepMs = 20_000),
            PlaybackPreferences(progressiveSeeking = false),
            PlaybackPreferences(options = PlaybackOptions(speed = 2f)),
            PlaybackPreferences(options = PlaybackOptions(videoFit = VideoFit.CROP)),
            PlaybackPreferences(timeDisplay = TimeDisplay.REMAINING),
        )
        for (preferences in changes) {
            val input = Input(context())
            input.down(0)
            input.context = input.context.copy(preferences = preferences)
            input.send(SeekGestureEvent.ContextChanged, 100)
            input.up(200)
            assertNull(input.state.previewMs)
            assertTrue(input.commits.isEmpty())
        }
    }

    @Test fun disabledOrKnownUnseekableContextCannotBeginOrFinishASeek() {
        for (unavailable in listOf(context(enabled = false), context(seekability = Seekability.UNSEEKABLE))) {
            val input = Input(unavailable)
            input.down(0)
            assertNull(input.state.previewMs)
            input.send(SeekGestureEvent.DragStart(2, 70_000), 100)
            assertNull(input.state.previewMs)
            assertTrue(input.commits.isEmpty())

            input.context = context()
            input.down(200, press = 3)
            input.context = unavailable
            input.up(300, press = 3)
            assertNull(input.state.previewMs)
            assertTrue(input.commits.isEmpty())
        }
    }

    @Test fun durationUpdateClampsCommitAgainstTheLatestKnownEndpoint() {
        val input = Input(context(positionMs = 50_000, durationMs = null))
        input.down(0)
        input.context = input.context.copy(durationMs = 55_000)
        input.up(100)
        assertEquals(listOf(SeekGestureCommit(7, 55_000)), input.commits)
    }

    @Test fun touchDragPreviewsAbsoluteLongTimeAndCommitsOnceAtNormalEnd() {
        val input = Input(context(durationMs = Long.MAX_VALUE))
        input.send(SeekGestureEvent.DragStart(10, 9_007_199_254_740_993), 0)
        assertEquals(9_007_199_254_740_993L, input.state.previewMs)
        assertNull(input.state.expiry)
        input.send(SeekGestureEvent.DragTo(10, 9_007_199_254_740_995), 100)
        assertEquals(9_007_199_254_740_995L, input.state.previewMs)
        assertTrue(input.commits.isEmpty())
        input.send(SeekGestureEvent.DragEnd(10), 200)
        input.send(SeekGestureEvent.DragEnd(10), 201)
        assertEquals(listOf(SeekGestureCommit(7, 9_007_199_254_740_995)), input.commits)
        assertNull(input.state.previewMs)
    }

    @Test fun touchTargetsClampToBothEndpointsWithoutRelativeArithmetic() {
        val input = Input(context(durationMs = 100_000))
        input.send(SeekGestureEvent.DragStart(10, Long.MIN_VALUE), 0)
        assertEquals(0L, input.state.previewMs)
        input.send(SeekGestureEvent.DragTo(10, Long.MAX_VALUE), 100)
        assertEquals(100_000L, input.state.previewMs)
        input.send(SeekGestureEvent.DragEnd(10), 200)
        assertEquals(listOf(SeekGestureCommit(7, 100_000)), input.commits)
    }

    @Test fun canceledTouchAndMismatchingDragTerminalsNeverCommit() {
        val input = Input(context())
        input.send(SeekGestureEvent.DragStart(10, 70_000), 0)
        input.send(SeekGestureEvent.DragTo(9, 90_000), 100)
        input.send(SeekGestureEvent.DragEnd(9), 200)
        assertEquals(70_000L, input.state.previewMs)
        input.send(SeekGestureEvent.DragEnd(10, canceled = true), 300)
        input.send(SeekGestureEvent.DragEnd(10), 400)
        assertNull(input.state.previewMs)
        assertTrue(input.commits.isEmpty())
    }

    @Test fun absoluteTouchNeedsPositiveKnownDurationEvenWhenRelativeSeekIsAllowed() {
        for (duration in listOf(null, -1L, 0L)) {
            val input = Input(context(durationMs = duration, seekability = Seekability.UNKNOWN))
            input.send(SeekGestureEvent.DragStart(10, 70_000), 0)
            input.send(SeekGestureEvent.DragTo(10, 80_000), 100)
            input.send(SeekGestureEvent.DragEnd(10), 200)
            assertNull(input.state.previewMs)
            assertTrue(input.commits.isEmpty())
        }
    }

    @Test fun durationBecomingUnknownCancelsAnActiveTouchGesture() {
        val input = Input(context())
        input.send(SeekGestureEvent.DragStart(10, 70_000), 0)
        input.context = input.context.copy(durationMs = null)
        input.send(SeekGestureEvent.ContextChanged, 100)
        input.send(SeekGestureEvent.DragEnd(10), 200)
        assertNull(input.state.previewMs)
        assertTrue(input.commits.isEmpty())
    }

    @Test fun remotePressReplacesTouchAndStaleDragEndCannotCommitIt() {
        val input = Input(context())
        input.send(SeekGestureEvent.DragStart(10, 70_000), 0)
        input.down(100)
        assertEquals(60_000L, input.state.previewMs)
        input.send(SeekGestureEvent.DragEnd(10), 200)
        assertTrue(input.commits.isEmpty())
        input.up(300)
        assertEquals(listOf(SeekGestureCommit(7, 60_000)), input.commits)
    }

    @Test fun touchReplacesRemoteAndStaleKeyUpCannotCommitIt() {
        val input = Input(context())
        input.down(0)
        input.send(SeekGestureEvent.DragStart(10, 70_000), 100)
        assertNull(input.state.expiry)
        input.up(200)
        assertTrue(input.commits.isEmpty())
        input.send(SeekGestureEvent.DragEnd(10), 300)
        assertEquals(listOf(SeekGestureCommit(7, 70_000)), input.commits)
    }
}
