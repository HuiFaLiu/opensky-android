package app.opensky.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for Sora v5.7.0 history window compaction helper in [AgentOrchestrator].
 */
class OrchestratorFastLoopV570Test {

    @Test
    fun compactHistoryForPromptReturnsUnchangedWhenWithinLimit() {
        val exactTen = (1..10).map { "step-$it" }
        assertEquals(exactTen, AgentOrchestrator.compactHistoryForPrompt(exactTen))

        val fewer = listOf("step-1", "step-2", "step-3")
        assertEquals(fewer, AgentOrchestrator.compactHistoryForPrompt(fewer))

        val empty = emptyList<String>()
        assertEquals(empty, AgentOrchestrator.compactHistoryForPrompt(empty))
    }

    @Test
    fun compactHistoryForPromptSummarizesOmittedEntriesAndKeepsLastTen() {
        val twentyFive = (1..25).map { "step-$it" }
        val compacted = AgentOrchestrator.compactHistoryForPrompt(twentyFive)

        assertEquals(11, compacted.size)
        assertTrue(
            "Expected header mentioning 15 omitted entries, got: ${compacted.first()}",
            compacted.first().contains("15")
        )
        assertEquals(twentyFive.takeLast(10), compacted.drop(1))
    }
}
