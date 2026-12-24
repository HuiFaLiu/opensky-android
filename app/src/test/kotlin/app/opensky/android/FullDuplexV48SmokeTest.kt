package app.opensky.android

import app.opensky.android.overlay.OverlayMotion
import app.opensky.android.overlay.OverlayUiSnapshot
import app.opensky.core.ActionJournal
import app.opensky.core.CompensationOp
import app.opensky.core.ConfidenceGatedTurnDetector
import app.opensky.core.DeltaFeedbackFormatter
import app.opensky.core.GoalPatchKind
import app.opensky.core.RuleSemanticTurnDetector
import app.opensky.core.TurnDetectorInput
import app.opensky.core.TurnState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM smoke tests for Sora v4.8.0 overlay delta motion/state constants
 * and end-to-end `:app` classpath access to `:core` full-duplex primitives.
 *
 * Zero Robolectric, zero Android framework calls.
 */
class FullDuplexV48SmokeTest {

    @Test
    fun `OverlayMotion exposes v48 delta banner timing constants`() {
        assertEquals(1200L, OverlayMotion.DELTA_SHIMMER_DURATION_MS)
        assertEquals(2200L, OverlayMotion.DELTA_BANNER_HOLD_MS)
    }

    @Test
    fun `OverlayUiSnapshot defaults and copy preserve delta banner fields`() {
        val initial = OverlayUiSnapshot()
        assertNull(initial.deltaBannerText)
        assertEquals(0L, initial.deltaBannerEpoch)

        val updated = initial.copy(
            deltaBannerText = "已改成冰美式",
            deltaBannerEpoch = 2L
        )
        assertEquals("已改成冰美式", updated.deltaBannerText)
        assertEquals(2L, updated.deltaBannerEpoch)
        // Original snapshot remains immutable.
        assertNull(initial.deltaBannerText)
        assertEquals(0L, initial.deltaBannerEpoch)
    }

    @Test
    fun `app classpath smoke flow wires ActionJournal, DeltaFeedbackFormatter, and ConfidenceGatedTurnDetector`() {
        val turnDetector = ConfidenceGatedTurnDetector(
            primary = null,
            fallback = RuleSemanticTurnDetector()
        )
        val turn = turnDetector.predict(
            TurnDetectorInput(
                partialText = "今天天气怎么样",
                silenceDurationMs = 950L,
                speechDurationMs = 1_000L
            )
        )
        assertEquals(TurnState.FINISHED, turn.state)
        assertTrue(turn.shouldCommit)

        val journal = ActionJournal()
        journal.record(epoch = 1L, actionName = "open_app", target = "抖音", timestampMs = 100L)
        val rollback = journal.planRollbackOnSteer(
            staleEpoch = 1L,
            newEpoch = 2L,
            patchKind = GoalPatchKind.REPLACE_TARGET,
            replacementTarget = "小红书"
        )
        assertFalse(rollback.blockedIrreversible)
        assertEquals(CompensationOp.LAUNCH_REPLACEMENT_APP, rollback.compensations.single().op)
        assertEquals("小红书", rollback.compensations.single().target)

        val feedback = DeltaFeedbackFormatter.format(
            patchKind = GoalPatchKind.REPLACE_TARGET,
            cleanedText = "换成冰美式"
        )
        assertTrue(feedback.shouldSpeak)
        assertEquals("已改成冰美式", feedback.shortSpokenEcho)

        val snapshot = OverlayUiSnapshot().copy(
            deltaBannerText = feedback.shortSpokenEcho,
            deltaBannerEpoch = 2L
        )
        assertEquals("已改成冰美式", snapshot.deltaBannerText)
        assertEquals(2L, snapshot.deltaBannerEpoch)
    }
}
