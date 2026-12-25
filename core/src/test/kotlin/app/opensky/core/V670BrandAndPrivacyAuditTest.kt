package app.opensky.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class V670BrandAndPrivacyAuditTest {

    @Test
    fun systemPromptAndCoreSourcesContainZeroLegacyBrand() {
        val prompt = SystemPromptComposer.STATIC_CORE_SYSTEM_PROMPT
        assertTrue("System prompt must identify Sora", prompt.contains("Sora"))
        assertFalse("System prompt must not contain legacy brand", prompt.contains("浮光"))

        val dynamicTail = SystemPromptComposer.buildDynamicRuleTail(
            goal = "在地图上搜索并点赞3个视频",
            currentPackage = "com.autonavi.minimap"
        )
        assertFalse("Dynamic rule tail must not contain legacy brand", dynamicTail.contains("浮光"))
    }

    @Test
    fun piiScrubberBlocksAllSensitiveCategories() {
        val cases = listOf(
            Triple("sk-proj1234567890abcdef", PiiScrubber.CATEGORY_API_KEY, "sk-proj1234567890abcdef"),
            Triple("密码:Abc12345", PiiScrubber.CATEGORY_PASSWORD, "Abc12345"),
            Triple("验证码 482910", PiiScrubber.CATEGORY_OTP, "482910"),
            Triple("110101199001011234", PiiScrubber.CATEGORY_CN_ID, "110101199001011234"),
            Triple("123-45-6789", PiiScrubber.CATEGORY_SSN, "123-45-6789"),
            Triple("4532015112830366", PiiScrubber.CATEGORY_BANK_CARD, "4532015112830366"),
            Triple("银行卡号：6222021234567890123", PiiScrubber.CATEGORY_BANK_CARD, "6222021234567890123")
        )

        for ((input, expectedCategory, rawSecret) in cases) {
            val result = PiiScrubber.scrub(input)
            assertTrue("Expected blocked=true for category $expectedCategory", result.blocked)
            assertTrue(
                "Expected category $expectedCategory in ${result.matchedCategories}",
                result.matchedCategories.contains(expectedCategory)
            )
            assertFalse("Raw secret must be redacted for $expectedCategory", result.cleanText.contains(rawSecret))
        }

        val benign = PiiScrubber.scrub("今天下午帮我查一下上海天气")
        assertFalse("Benign text must not be blocked", benign.blocked)
        assertTrue(benign.matchedCategories.isEmpty())
    }

    @Test
    fun prefixCacheSessionNeverMutatesStaticPromptOrLeaksDeletedImages() {
        val baselineSystemPrompt = SystemPromptComposer.STATIC_CORE_SYSTEM_PROMPT
        val session = PrefixCacheSession(
            systemPromptTokens = PrefixCacheSession.DEFAULT_SYSTEM_PROMPT_TOKENS
        )
        session.setSemiStaticContext(goal = "打开设置并检查存储空间", customInstructions = "保持简洁")

        var snapshotAfterTurn5 = ""
        val expectedStaticHeader = "SYS:${PrefixCacheSession.DEFAULT_SYSTEM_PROMPT_TOKENS}\n" +
            "GOAL:打开设置并检查存储空间\n" +
            "INST:保持简洁\n"

        for (turn in 1..20) {
            val evicted = session.recordTurnAndMaybeBatchEvict(
                turnIndex = turn,
                textInstruction = "Turn $turn inspect screen",
                imageTokenTag = "[IMG_TAG_$turn]",
                keepRecentImages = PrefixCacheSession.DEFAULT_KEEP_RECENT_IMAGES
            )

            assertEquals(
                "Static system prompt must remain byte-identical on turn $turn",
                baselineSystemPrompt,
                SystemPromptComposer.STATIC_CORE_SYSTEM_PROMPT
            )
            assertTrue(
                "Static prefix header must remain byte-identical on turn $turn",
                session.stablePrefixSnapshot(turn).startsWith(expectedStaticHeader)
            )
            assertTrue(
                "TEXT_BEFORE_IMAGE ordering must hold on turn $turn",
                session.isTextBeforeImageOrdered()
            )

            if (turn == 5) {
                snapshotAfterTurn5 = session.stablePrefixSnapshot(5)
            } else if (turn in 6 until PrefixCacheSession.BATCH_EVICTION_STRIDE) {
                assertFalse("No batch eviction expected on turn $turn", evicted)
                assertEquals(
                    "Prefix turns 1..5 must stay byte-identical before stride boundary",
                    snapshotAfterTurn5,
                    session.stablePrefixSnapshot(5)
                )
            } else if (turn == PrefixCacheSession.BATCH_EVICTION_STRIDE) {
                assertTrue("Batch eviction must fire on turn 16", evicted)
                assertEquals(PrefixCacheSession.BATCH_EVICTION_STRIDE, session.lastBatchEvictionTurn)
            }
        }

        val fullSnapshot = session.stablePrefixSnapshot(20)
        val turnsText = session.toConversationTurns().joinToString("\n") { it.content }

        for (oldTurn in 1..14) {
            val leakedTag = "[IMG_TAG_$oldTurn]"
            assertFalse("Evicted image tag $leakedTag must not remain in snapshot", fullSnapshot.contains(leakedTag))
            assertFalse("Evicted image tag $leakedTag must not remain in conversation turns", turnsText.contains(leakedTag))
        }
        assertTrue("Recent image tag 15 must be retained", fullSnapshot.contains("[IMG_TAG_15]"))
        assertTrue("Recent image tag 16 must be retained", fullSnapshot.contains("[IMG_TAG_16]"))
        assertTrue("Latest image tag 20 must be present", fullSnapshot.contains("[IMG_TAG_20]"))
    }
}
