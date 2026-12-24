package app.opensky.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryFormatterCacheTest {

    @Test
    fun tenTurnKvCachePrefixStability_ignoresUsageAndRecencyMutations() {
        val baseTime = 1_700_000_000_000L
        val pinnedFacts = listOf(
            MemoryFact(
                id = "p-1",
                subject = "user",
                predicate = "language",
                objectValue = "Chinese (Simplified)",
                kind = FactKind.PREFERENCE,
                source = MemorySource.USER_EXPLICIT,
                validFromMs = baseTime,
                pinned = true,
                usageCount = 1,
                lastUsedAtMs = baseTime
            ),
            MemoryFact(
                id = "p-2",
                subject = "user",
                predicate = "diet",
                objectValue = "No cilantro, low sodium",
                kind = FactKind.CONSTRAINT,
                source = MemorySource.USER_CORRECTION,
                validFromMs = baseTime,
                pinned = false,
                usageCount = 2,
                lastUsedAtMs = baseTime
            ),
            MemoryFact(
                id = "p-3",
                subject = "commute",
                predicate = "mode",
                objectValue = "Subway first, avoid toll roads",
                kind = FactKind.PREFERENCE,
                source = MemorySource.USER_EXPLICIT,
                validFromMs = baseTime,
                pinned = true,
                usageCount = 3,
                lastUsedAtMs = baseTime
            ),
            MemoryFact(
                id = "p-4",
                subject = "user",
                predicate = "inferred_noise",
                objectValue = "Should not enter stable profile",
                kind = FactKind.CONSTRAINT,
                source = MemorySource.INFERRED_HABIT,
                validFromMs = baseTime,
                pinned = false
            )
        )

        val baseline = MemoryFormatter.buildStableProfile(
            facts = pinnedFacts,
            legacyFreeTextPrefs = "Concise answers"
        )
        assertTrue(baseline.profileText.isNotBlank())
        assertNotEquals(0L, baseline.profileEpoch)
        assertFalse(baseline.includedFactIds.contains("p-4"))

        for (turn in 1..10) {
            val mutated = pinnedFacts
                .mapIndexed { idx, fact ->
                    fact.copy(
                        usageCount = fact.usageCount + turn * (idx + 3),
                        lastUsedAtMs = baseTime + turn * 60_000L + idx * 1_000L
                    )
                }
                .shuffled(kotlin.random.Random(turn))

            val snapshot = MemoryFormatter.buildStableProfile(
                facts = mutated,
                legacyFreeTextPrefs = "Concise answers"
            )

            assertEquals("profileText changed on turn $turn", baseline.profileText, snapshot.profileText)
            assertEquals("profileEpoch changed on turn $turn", baseline.profileEpoch, snapshot.profileEpoch)
            assertEquals("includedFactIds changed on turn $turn", baseline.includedFactIds, snapshot.includedFactIds)

            // Different transient Segment 4 facts recalled each turn
            val recalled = listOf(
                MemoryFact(
                    id = "r-$turn-a",
                    subject = "turn$turn",
                    predicate = "topic",
                    objectValue = "Recalled context for turn $turn",
                    kind = FactKind.FACT,
                    source = MemorySource.USER_EXPLICIT,
                    validFromMs = baseTime + turn * 1_000L
                )
            )
            val tail = MemoryFormatter.buildTransientTail(
                recalled = recalled,
                excludeFactIds = snapshot.includedFactIds.toSet()
            )
            assertTrue(tail.tailText.contains("[RECALLED_MEMORY_DATA]"))
            assertTrue(tail.tailText.contains("turn $turn"))
            assertTrue(tail.estimatedTokens <= MemoryFormatter.DEFAULT_MAX_TAIL_TOKENS)
        }
    }

    @Test
    fun supersedingOrForgettingPinnedFact_changesProfileEpoch() {
        val baseTime = 1_700_000_000_000L
        val original = MemoryFact(
            id = "f-1",
            subject = "user",
            predicate = "city",
            objectValue = "Beijing",
            kind = FactKind.FACT,
            source = MemorySource.USER_EXPLICIT,
            validFromMs = baseTime,
            pinned = true
        )
        val keepFact = MemoryFact(
            id = "f-2",
            subject = "user",
            predicate = "timezone",
            objectValue = "Asia/Shanghai",
            kind = FactKind.CONSTRAINT,
            source = MemorySource.USER_EXPLICIT,
            validFromMs = baseTime,
            pinned = true
        )

        val initial = MemoryFormatter.buildStableProfile(listOf(original, keepFact))

        // Supersede original with new value
        val superseded = original.copy(supersededById = "f-1-v2")
        val replacement = original.copy(id = "f-1-v2", objectValue = "Shanghai", validFromMs = baseTime + 10_000L)
        val afterSupersede = MemoryFormatter.buildStableProfile(listOf(superseded, replacement, keepFact))
        assertNotEquals(initial.profileEpoch, afterSupersede.profileEpoch)
        assertFalse(afterSupersede.profileText.contains("Beijing"))
        assertTrue(afterSupersede.profileText.contains("Shanghai"))

        // Forget pinned fact
        val forgotten = original.copy(validToMs = baseTime + 20_000L)
        val afterForget = MemoryFormatter.buildStableProfile(listOf(forgotten, keepFact))
        assertNotEquals(initial.profileEpoch, afterForget.profileEpoch)
        assertFalse(afterForget.profileText.contains("Beijing"))
    }

    @Test
    fun emptyActiveFactsAndLegacy_returnsZeroEpochAndEmptyText() {
        val inactive = MemoryFact(
            id = "old",
            predicate = "pref",
            objectValue = "gone",
            validFromMs = 1L,
            validToMs = 2L,
            pinned = true
        )
        val snapshot = MemoryFormatter.buildStableProfile(listOf(inactive), legacyFreeTextPrefs = "   ")
        assertEquals("", snapshot.profileText)
        assertEquals(0L, snapshot.profileEpoch)
        assertTrue(snapshot.includedFactIds.isEmpty())
    }

    @Test
    fun buildStableProfile_respectsMaxCharsAndScrubsPii() {
        val baseTime = 1_700_000_000_000L
        val facts = listOf(
            MemoryFact(
                id = "pii-1",
                predicate = "api_note",
                objectValue = "api_key=sk-1234567890abcdef123456",
                kind = FactKind.FACT,
                source = MemorySource.USER_EXPLICIT,
                validFromMs = baseTime,
                pinned = true
            )
        )
        val snapshot = MemoryFormatter.buildStableProfile(
            facts = facts,
            legacyFreeTextPrefs = "Backup phone 13812345678 and " + "x".repeat(600),
            maxChars = MemoryFormatter.DEFAULT_MAX_PROFILE_CHARS
        )
        assertTrue(snapshot.profileText.length <= MemoryFormatter.DEFAULT_MAX_PROFILE_CHARS)
        assertFalse(snapshot.profileText.contains("sk-1234567890abcdef123456"))
        assertFalse(snapshot.profileText.contains("13812345678"))
        assertTrue(snapshot.profileText.contains("[REDACTED_API_KEY]"))
        assertTrue(snapshot.profileText.contains("[REDACTED_PHONE]"))
    }

    @Test
    fun buildTransientTail_capsTokensDeduplicatesFiltersInactiveAndScrubsPii() {
        val baseTime = 1_700_000_000_000L
        val verboseFacts = (1..30).map { i ->
            MemoryFact(
                id = "v-$i",
                subject = "project",
                predicate = "note_$i",
                objectValue = "Detailed preference record number $i with extra words about schedules routes meals and reminders.",
                kind = FactKind.FACT,
                source = MemorySource.USER_EXPLICIT,
                validFromMs = baseTime + i
            )
        }
        val excluded = setOf("v-1", "v-2")
        val inactive = MemoryFact(
            id = "v-inactive",
            subject = "project",
            predicate = "obsolete",
            objectValue = "Must not appear",
            validFromMs = baseTime,
            validToMs = baseTime + 5
        )
        val piiFact = MemoryFact(
            id = "v-pii",
            subject = "account",
            predicate = "login",
            objectValue = "password: MySecretPassword123 SSN 123-45-6789",
            validFromMs = baseTime
        )

        val tail = MemoryFormatter.buildTransientTail(
            recalled = listOf(inactive, piiFact) + verboseFacts,
            excludeFactIds = excluded,
            maxTokens = 250
        )

        assertTrue("estimatedTokens=${tail.estimatedTokens} exceeded 250", tail.estimatedTokens <= 250)
        assertTrue(tail.tailText.startsWith("[RECALLED_MEMORY_DATA]"))
        assertTrue(tail.tailText.endsWith("[/RECALLED_MEMORY_DATA]"))
        assertFalse(tail.includedFactIds.contains("v-1"))
        assertFalse(tail.includedFactIds.contains("v-2"))
        assertFalse(tail.includedFactIds.contains("v-inactive"))
        assertFalse(tail.tailText.contains("MySecretPassword123"))
        assertFalse(tail.tailText.contains("123-45-6789"))
        assertTrue(tail.tailText.contains("[REDACTED_PASSWORD]"))
        assertTrue(tail.tailText.contains("[REDACTED_SSN]"))
    }

    @Test
    fun buildTransientTail_singleOversizedFactIsTruncatedWithinBudget() {
        val hugeFact = MemoryFact(
            id = "huge-1",
            subject = "user",
            predicate = "essay",
            objectValue = (1..200).joinToString(" ") { "tokenword$it" },
            validFromMs = 1_700_000_000_000L
        )
        val tail = MemoryFormatter.buildTransientTail(
            recalled = listOf(hugeFact),
            maxTokens = 60
        )
        assertTrue("estimatedTokens=${tail.estimatedTokens} exceeded 60", tail.estimatedTokens <= 60)
        assertEquals(listOf("huge-1"), tail.includedFactIds)
        assertTrue(tail.tailText.contains("…"))
    }

    @Test
    fun estimateTokens_handlesBlankAsciiCjkAndPunctuation() {
        assertEquals(0, MemoryFormatter.estimateTokens(""))
        assertEquals(0, MemoryFormatter.estimateTokens("   \n\t  "))
        assertTrue(MemoryFormatter.estimateTokens("hello world 123") >= 4)
        assertTrue(MemoryFormatter.estimateTokens("你好世界") >= 3)
        assertTrue(MemoryFormatter.estimateTokens("a,b.c!") >= 4)
    }
}
