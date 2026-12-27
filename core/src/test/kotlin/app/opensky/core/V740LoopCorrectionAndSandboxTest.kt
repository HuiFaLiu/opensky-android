package app.opensky.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class V740LoopCorrectionAndSandboxTest {

    @Test
    fun selfRepeatTriggersLlmSelfCorrect() {
        val advisor = LoopCorrectionAdvisor()
        val sig = "tap(btn_submit)"
        advisor.recordTurn(sig, "com.example.shop", 1001L)
        advisor.recordTurn(sig, "com.example.shop", 1001L)

        val result = advisor.evaluate()
        assertTrue(result is LoopIntervention.LlmSelfCorrect)
        val selfCorrect = result as LoopIntervention.LlmSelfCorrect
        assertEquals(LoopPattern.SELF_REPEAT, selfCorrect.pattern)
        assertEquals(1, selfCorrect.correctionAttempt)
        assertTrue(selfCorrect.forceVisionTier2)
        assertTrue(selfCorrect.blockedActionSignatures.contains(sig))
        assertTrue(selfCorrect.promptBlock.isNotBlank())
    }

    @Test
    fun pingPongCycleTriggersLlmSelfCorrect() {
        val advisor = LoopCorrectionAdvisor()
        val actionA = "tap(tab_home)"
        val actionB = "tap(tab_cart)"
        advisor.recordTurn(actionA, "com.example.shop", 1001L)
        advisor.recordTurn(actionB, "com.example.shop", 2002L)
        advisor.recordTurn(actionA, "com.example.shop", 1001L)
        advisor.recordTurn(actionB, "com.example.shop", 2002L)

        val result = advisor.evaluate()
        assertTrue(result is LoopIntervention.LlmSelfCorrect)
        val selfCorrect = result as LoopIntervention.LlmSelfCorrect
        assertEquals(LoopPattern.PING_PONG_CYCLE, selfCorrect.pattern)
        assertTrue(selfCorrect.forceVisionTier2)
        assertTrue(selfCorrect.blockedActionSignatures.contains(actionA))
        assertTrue(selfCorrect.blockedActionSignatures.contains(actionB))
    }

    @Test
    fun noProgressDriftTriggersLlmSelfCorrect() {
        val advisor = LoopCorrectionAdvisor()
        advisor.recordTurn("tap(item_1)", "com.example.shop", 3003L)
        advisor.recordTurn("scroll(down)", "com.example.shop", 3003L)
        advisor.recordTurn("tap(item_2)", "com.example.shop", 3003L)

        val result = advisor.evaluate()
        assertTrue(result is LoopIntervention.LlmSelfCorrect)
        val selfCorrect = result as LoopIntervention.LlmSelfCorrect
        assertEquals(LoopPattern.NO_PROGRESS_DRIFT, selfCorrect.pattern)
        assertTrue(selfCorrect.forceVisionTier2)
        assertEquals(
            listOf("tap(item_1)", "scroll(down)", "tap(item_2)"),
            selfCorrect.blockedActionSignatures
        )
    }

    @Test
    fun exceedingCorrectionBudgetEscalatesToAskUserTakeover() {
        val advisor = LoopCorrectionAdvisor()
        val sig = "tap(retry)"
        advisor.recordTurn(sig, "com.example.shop", 4004L)
        advisor.recordTurn(sig, "com.example.shop", 4004L)

        for (attempt in 1..LoopCorrectionAdvisor.MAX_LLM_CORRECTIONS_PER_LOOP) {
            val res = advisor.evaluate()
            assertTrue(
                "Expected LlmSelfCorrect on attempt $attempt, got $res",
                res is LoopIntervention.LlmSelfCorrect
            )
            assertEquals(attempt, (res as LoopIntervention.LlmSelfCorrect).correctionAttempt)
            advisor.recordTurn(sig, "com.example.shop", 4004L)
        }

        val escalated = advisor.evaluate()
        assertTrue(escalated is LoopIntervention.AskUserTakeover)
        val takeover = escalated as LoopIntervention.AskUserTakeover
        assertEquals(LoopPattern.SELF_REPEAT, takeover.pattern)
        assertTrue(takeover.reason.isNotBlank())
    }

    @Test
    fun uiProgressResetsNoProgressAndAllowsCleanContinue() {
        val advisor = LoopCorrectionAdvisor()
        advisor.recordTurn("tap(btn_next)", "com.example.shop", 5005L)
        advisor.recordTurn("tap(btn_next)", "com.example.shop", 5005L)
        assertTrue(advisor.evaluate() is LoopIntervention.LlmSelfCorrect)

        // New screen fingerprint distinct from both prev and twoBack resets loop state.
        advisor.recordTurn("tap(btn_confirm)", "com.example.shop", 6006L)
        assertEquals(LoopIntervention.None, advisor.evaluate())
    }

    @Test
    fun evalMathComputesArithmeticAndFunctions() {
        val arithmetic = LocalComputeSandbox.evalMath("(128.5 + 71.5) * 3 / 4")
        assertTrue(arithmetic.ok)
        assertNotNull(arithmetic.value)
        assertEquals(150.0, arithmetic.value!!, 1e-9)

        val avgRounded = LocalComputeSandbox.evalMath("round(avg(10, 20, 33))")
        assertTrue(avgRounded.ok)
        assertNotNull(avgRounded.value)
        assertEquals(21.0, avgRounded.value!!, 1e-9)

        val combined = LocalComputeSandbox.evalMath("max(3, 9) - min(2, 5) + 2^3")
        assertTrue(combined.ok)
        assertNotNull(combined.value)
        assertEquals(15.0, combined.value!!, 1e-9)
    }

    @Test
    fun evalMathGuardsDivisionByZeroAndOversizedInput() {
        val divByZero = LocalComputeSandbox.evalMath("10 / 0")
        assertFalse(divByZero.ok)

        val oversizedExpr = "1+".repeat(LocalComputeSandbox.MAX_EXPRESSION_LENGTH / 2 + 2) + "1"
        assertTrue(oversizedExpr.length > LocalComputeSandbox.MAX_EXPRESSION_LENGTH)
        val oversized = LocalComputeSandbox.evalMath(oversizedExpr)
        assertFalse(oversized.ok)

        val depth = LocalComputeSandbox.MAX_AST_DEPTH + 1
        val deepParensExpr = "(".repeat(depth) + "1" + ")".repeat(depth)
        val deepParens = LocalComputeSandbox.evalMath(deepParensExpr)
        assertFalse(deepParens.ok)
    }

    @Test
    fun filterAndSortItemsFiltersAndOrdersDeterministically() {
        val items = listOf(
            StructuredItem(title = "Wireless Earbuds A", price = 299.0, score = 4.6, metadata = "bluetooth"),
            StructuredItem(title = "Wireless Earbuds B", price = 199.0, score = 4.9, metadata = "bluetooth anc"),
            StructuredItem(title = "Wireless Earbuds C", price = 499.0, score = 4.8, metadata = "bluetooth"),
            StructuredItem(title = "Wired Headset D", price = 99.0, score = 4.2, metadata = "usb-c"),
            StructuredItem(title = "Wireless Earbuds E", price = 149.0, score = 4.4, metadata = "bluetooth")
        )

        val byPriceAsc = LocalComputeSandbox.filterAndSortItems(
            items = items,
            minPrice = 150.0,
            maxPrice = 400.0,
            keyword = "wireless",
            sortBy = SortOrder.PRICE_ASC,
            limit = 10
        )
        assertEquals(listOf("Wireless Earbuds B", "Wireless Earbuds A"), byPriceAsc.map { it.title })

        val byScoreDescLimited = LocalComputeSandbox.filterAndSortItems(
            items = items,
            keyword = "bluetooth",
            sortBy = SortOrder.SCORE_DESC,
            limit = 2
        )
        assertEquals(listOf("Wireless Earbuds B", "Wireless Earbuds C"), byScoreDescLimited.map { it.title })
    }

    @Test
    fun extractNumbersParsesPricesSafely() {
        val extracted = LocalComputeSandbox.extractNumbers("原价 ¥299.50，券后 ¥199.00，省 100.5")
        assertEquals(listOf(299.5, 199.0, 100.5), extracted)
    }
}
