package app.opensky.android

import app.opensky.android.memory.ReplayCachePersistence
import app.opensky.core.ActionStep
import app.opensky.core.GoalTemplateNormalizer
import app.opensky.core.MobileAction
import app.opensky.core.ReplayControlFingerprint
import app.opensky.core.ReplayRoute
import app.opensky.core.RiskEffect
import app.opensky.core.TransitionEdge
import app.opensky.core.TransitionReplayCache
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Sora v6.8.0 app-layer P0 hardening unit tests (pure JVM JUnit4, no Robolectric).
 */
class V680AppP0HardeningTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun replayCachePersistence_createWithKey_encryptsAtRestAndRoundTripsAndFailsSafeOnWrongKey() {
        val cacheFile = tempFolder.newFile("sora_transition_replay.dat")
        val key32Bytes = ByteArray(32) { idx -> ((idx * 7 + 13) and 0xFF).toByte() }
        val wrongKey32Bytes = ByteArray(32) { idx -> ((idx * 11 + 29) and 0xFF).toByte() }

        val sourceCache = TransitionReplayCache()
        val edge = TransitionEdge(
            packageName = "com.taobao.taobao",
            normalizedGoalTemplate = "在淘宝搜索{PARAM}",
            structuralUiSignature = "home|search_bar|edit_text",
            actionTemplate = ActionStep(
                action = MobileAction.TYPE,
                text = GoalTemplateNormalizer.PARAM_TOKEN,
                submit = false,
                effect = RiskEffect.NONE
            ),
            targetControlFingerprint = ReplayControlFingerprint(
                text = "搜索",
                role = "android.widget.EditText",
                packageName = "com.taobao.taobao"
            ),
            expectedNextSignature = "results|sort|filter|list",
            parameterPlaceholder = GoalTemplateNormalizer.PARAM_TOKEN,
            hitCount = 3,
            lastUsedEpochMs = 1_700_000_000_000L
        )
        assertTrue(sourceCache.recordTransition(edge))

        val writer = ReplayCachePersistence.createWithKey(cacheFile, key32Bytes)
        val savedCount = writer.save(sourceCache)
        assertEquals(1, savedCount)
        assertTrue(cacheFile.exists())

        // Verify on-disk bytes are encrypted ciphertext and contain zero plaintext package/goal strings
        val rawBytes = cacheFile.readBytes()
        assertTrue("Encrypted file should be non-empty", rawBytes.size > 28)
        val rawUtf8 = String(rawBytes, Charsets.UTF_8)
        val rawLatin1 = String(rawBytes, Charsets.ISO_8859_1)
        assertFalse(
            "Encrypted cache must not contain plaintext package name",
            rawUtf8.contains("com.taobao.taobao") || rawLatin1.contains("com.taobao.taobao")
        )
        assertFalse(
            "Encrypted cache must not contain plaintext goal prefix",
            rawUtf8.contains("在淘宝搜索")
        )

        // Round-trip load with the correct key succeeds
        val restoredCache = TransitionReplayCache()
        val readerSameKey = ReplayCachePersistence.createWithKey(cacheFile, key32Bytes)
        val loadedCount = readerSameKey.loadInto(restoredCache)
        assertEquals(1, loadedCount)
        assertEquals(1, restoredCache.size())

        val lookup = restoredCache.lookup(
            packageName = "com.taobao.taobao",
            goal = "在淘宝搜索降噪耳机",
            structuralUiSignature = "home|search_bar|edit_text"
        )
        assertEquals(ReplayRoute.ROUTE_B_PARAM_SUBSTITUTED, lookup.route)
        assertEquals("降噪耳机", lookup.resolvedStep?.text)
        assertEquals("results|sort|filter|list", lookup.matchedEdge?.expectedNextSignature)

        // Load with a wrong key fails safely and returns 0
        val wrongKeyCache = TransitionReplayCache()
        val readerWrongKey = ReplayCachePersistence.createWithKey(cacheFile, wrongKey32Bytes)
        assertEquals(0, readerWrongKey.loadInto(wrongKeyCache))
        assertEquals(0, wrongKeyCache.size())
    }
}
