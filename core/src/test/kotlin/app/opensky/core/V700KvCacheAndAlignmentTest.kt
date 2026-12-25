package app.opensky.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class V700KvCacheAndAlignmentTest {

    @Test
    fun staticCoreSystemPromptCrosses1024TokenKvCacheFloor() {
        val estimatedTokens = PrefixCacheSession.estimateTextTokens(
            SystemPromptComposer.STATIC_CORE_SYSTEM_PROMPT
        )
        assertTrue(
            "Expected STATIC_CORE_SYSTEM_PROMPT estimated tokens ($estimatedTokens) in 1024..1400",
            estimatedTokens in 1024..1400
        )
        assertTrue(
            "Expected DEFAULT_SYSTEM_PROMPT_TOKENS (${PrefixCacheSession.DEFAULT_SYSTEM_PROMPT_TOKENS}) >= 1024",
            PrefixCacheSession.DEFAULT_SYSTEM_PROMPT_TOKENS >= 1024
        )
    }

    @Test
    fun batchImageEvictionRunsOn16TurnStrideWithoutLlmCalls() {
        assertEquals(16, PrefixCacheSession.BATCH_EVICTION_STRIDE)

        val session = PrefixCacheSession()
        for (turn in 1..15) {
            val evicted = session.recordTurnAndMaybeBatchEvict(
                turnIndex = turn,
                textInstruction = "Step $turn: inspect screen",
                imageTokenTag = "<img_t$turn>"
            )
            assertFalse("Turn $turn must not trigger batch eviction", evicted)
        }

        val evictedOn16 = session.recordTurnAndMaybeBatchEvict(
            turnIndex = 16,
            textInstruction = "Step 16: finalize check",
            imageTokenTag = "<img_t16>"
        )
        assertTrue("Turn 16 must trigger batch eviction", evictedOn16)
        assertEquals(16, session.lastBatchEvictionTurn)

        val userContents = session.toConversationTurns()
            .filter { it.role == "user" }
            .joinToString("\n") { it.content }

        for (turn in 1..14) {
            assertFalse(
                "Older image tag <img_t$turn> should be evicted at turn 16",
                userContents.contains("<img_t$turn>")
            )
        }
        assertTrue(
            "Recent image tag <img_t15> must be retained",
            userContents.contains("<img_t15>")
        )
        assertTrue(
            "Most recent image tag <img_t16> must be retained",
            userContents.contains("<img_t16>")
        )
    }

    @Test
    fun ephemeralNoopProbeDiscardedWithoutPollutingKvPrefix() {
        val session = PrefixCacheSession()
        session.setSemiStaticContext(goal = "Open settings and check display")
        session.appendCompletedTurn(
            turnIndex = 1,
            userSummary = "Initial screen",
            assistantSummary = "Tapped Settings",
            turnTokens = 40,
            hadImage = false
        )
        val epochBefore = session.prefixEpoch

        val built = session.buildMessagesWithEphemeralUser("noop probe")
        assertTrue(
            "Built messages with ephemeral user must include the noop probe",
            built.any { it.role == "user" && it.content.contains("noop probe") }
        )

        val discarded = session.discardPendingEphemeral()
        assertTrue("discardPendingEphemeral must return true when a probe is pending", discarded)

        val committedTurns = session.toConversationTurns()
        assertFalse(
            "Committed conversation turns must NOT contain discarded noop probe",
            committedTurns.any { it.content.contains("noop probe") }
        )
        assertEquals(
            "Discarding an ephemeral probe must not break prefixEpoch",
            epochBefore,
            session.prefixEpoch
        )
    }

    @Test
    fun ephemeralProbeCommitAppendsCleanly() {
        val session = PrefixCacheSession()
        session.setSemiStaticContext(goal = "Verify feed count")
        val epochBefore = session.prefixEpoch

        val built = session.buildMessagesWithEphemeralUser("probe check")
        assertTrue(
            "Built messages must include pending ephemeral user probe",
            built.any { it.role == "user" && it.content.contains("probe check") }
        )

        session.commitEphemeral(
            turnIndex = 1,
            assistantSummary = "observed state delta"
        )

        val turns = session.toConversationTurns()
        assertTrue(
            "Committed turns must include committed ephemeral user probe",
            turns.any { it.role == "user" && it.content.contains("probe check") }
        )
        assertTrue(
            "Committed turns must include assistant summary for committed probe",
            turns.any { it.role == "assistant" && it.content.contains("observed state delta") }
        )
        assertEquals(
            "Committing an ephemeral probe must preserve prefixEpoch",
            epochBefore,
            session.prefixEpoch
        )
    }
}
