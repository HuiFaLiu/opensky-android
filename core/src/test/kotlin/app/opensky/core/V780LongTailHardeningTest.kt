package app.opensky.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class V780LongTailHardeningTest {

    @Test
    fun actionJournalEnforcesMaxRecordsCap() {
        val journal = ActionJournal()
        for (i in 1..160) {
            journal.record(
                epoch = 1L,
                actionName = "TAP",
                target = "item_$i",
                timestampMs = i.toLong()
            )
        }
        val all = journal.entries()
        assertTrue("Expected size <= ${ActionJournal.MAX_RECORDS}, got ${all.size}", all.size <= ActionJournal.MAX_RECORDS)
        assertEquals("item_160", all.last().target)
    }

    @Test
    fun taskMemoryEnforcesMaxVisitedPackagesCap() {
        val memory = TaskMemory()
        for (i in 1..50) {
            memory.recordVisitedPackage("com.example.app$i")
        }
        val visited = memory.visitedPackages()
        assertTrue("Expected visited <= ${TaskMemory.MAX_VISITED_PACKAGES}, got ${visited.size}", visited.size <= TaskMemory.MAX_VISITED_PACKAGES)
        assertTrue(visited.contains("com.example.app50"))
        assertFalse(visited.contains("com.example.app1"))
    }

    @Test
    fun qwenDivePipelineAsrFilterAndEpisodicRecallWorkTogether() {
        val processed = AsrTextPostProcessor.process("索拉帮我打开基特哈布")
        assertFalse(processed.shouldDrop)
        assertTrue(processed.cleanText.contains("Sora"))
        assertTrue(processed.cleanText.contains("GitHub"))

        val now = 1_700_000_000_000L
        val filter = SelectiveExecutionFilter.evaluate(
            rawText = processed.cleanText,
            nowMs = now,
            lastAddressedAtMs = 0L
        )
        assertTrue(filter.shouldProcess)

        val memory = EpisodicMemoryIndex()
        memory.record(
            timestampMs = now - 60_000L,
            packageName = "com.github.android",
            userText = processed.cleanText,
            aiReply = "已为你打开 GitHub",
            actionsSummary = "OPEN_APP(GitHub)"
        )
        val hits = memory.recall("刚才GitHub", nowMs = now, limit = 3)
        assertEquals(1, hits.size)
        assertEquals("com.github.android", hits.first().packageName)
    }
}
