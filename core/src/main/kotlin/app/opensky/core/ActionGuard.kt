package app.opensky.core

/**
 * Prevents blind infinite loops in multi-turn autonomous execution:
 * - Detects repeated identical actions when EITHER visual hash OR deep UI fingerprint is unchanged
 * - Detects A -> B -> A -> B oscillation cycles across a 6-turn sliding window
 * - Tracks consecutive stagnant turns (3+ triggers CRITICAL escalation)
 */
class ActionGuard {
    private var lastSignature: String = ""
    private var repeatCount: Int = 0
    private var consecutiveStagnantTurns: Int = 0
    private val recentSignatures = ArrayDeque<String>()

    val stagnantStreak: Int
        get() = consecutiveStagnantTurns

    fun reset() {
        lastSignature = ""
        repeatCount = 0
        consecutiveStagnantTurns = 0
        recentSignatures.clear()
    }

    fun signatureOf(steps: List<ActionStep>): String =
        steps.joinToString("|") { s ->
            when (s.action) {
                MobileAction.TAP, MobileAction.LONG_PRESS -> "${s.action.wire}:${(s.x ?: 0) / 30},${(s.y ?: 0) / 30}"
                MobileAction.CLICK_NUMBER -> "num:${s.number}"
                MobileAction.CLICK_CONTROL -> "ctrl:${s.text?.lowercase()?.trim()}"
                MobileAction.OPEN_APP -> "app:${s.text?.lowercase()?.trim()}"
                MobileAction.TYPE -> "type:${s.text?.take(24)}"
                MobileAction.SCROLL -> "scroll:${if ((s.dy ?: 0) >= 0) "down" else "up"}"
                MobileAction.SWIPE -> "swipe:${(s.x ?: 0) / 80},${(s.y ?: 0) / 80}->${(s.x2 ?: 0) / 80},${(s.y2 ?: 0) / 80}"
                else -> "${s.action.wire}:${s.text.orEmpty()}"
            }
        }

    fun recordAndCheck(
        steps: List<ActionStep>,
        beforeHash: Long,
        afterHash: Long,
        beforeUiFp: Long = 0L,
        afterUiFp: Long = 0L
    ): String? {
        val sig = signatureOf(steps)
        val hashUnchanged = (beforeHash != 0L && beforeHash == afterHash)
        val uiUnchanged = (beforeUiFp != 0L && beforeUiFp == afterUiFp)
        // Check UI fingerprint independently too so blinking cursors/ads don't defeat loop detection!
        val screenUnchanged = hashUnchanged || uiUnchanged

        recentSignatures.addLast(sig)
        while (recentSignatures.size > 6) recentSignatures.removeFirst()

        if (screenUnchanged) {
            consecutiveStagnantTurns += 1
        } else {
            consecutiveStagnantTurns = 0
        }

        if (sig == lastSignature && screenUnchanged) {
            repeatCount += 1
        } else {
            lastSignature = sig
            repeatCount = 1
        }

        // Detect A -> B -> A -> B oscillation cycle in recent 4 turns
        val oscillating = recentSignatures.size >= 4 && run {
            val list = recentSignatures.toList()
            val n = list.size
            list[n - 1] == list[n - 3] && list[n - 2] == list[n - 4] && list[n - 1] != list[n - 2]
        }

        if (oscillating) {
            return "OSCILLATION LOOP DETECTED: You are alternating between two actions ($sig) without making progress. Stop repeating; press Back, use a DeepLink system_action, or try a completely different control."
        }

        if (consecutiveStagnantTurns >= 3) {
            return "CRITICAL LOOP DETECTED: The screen has NOT changed for $consecutiveStagnantTurns consecutive turns! Do NOT click similar buttons again. Dismiss popups, scroll, press Back, or switch to a DeepLink/different app."
        }

        val isSingleScroll = steps.size == 1 && steps[0].action == MobileAction.SCROLL
        if (screenUnchanged && isSingleScroll) {
            val isDown = (steps[0].dy ?: 0) >= 0
            val boundary = if (isDown) "BOTTOM_OF_LIST" else "TOP_OF_LIST"
            val dirText = if (isDown) "down" else "up"
            val oppText = if (isDown) "up" else "down"
            return "$boundary: Scrolling $dirText had NO effect on the screen. You have likely reached the end of the scrollable container. Stop scrolling $dirText; switch tabs, use search, scroll $oppText, or finish with what is currently visible."
        }

        return when {
            repeatCount >= 2 && screenUnchanged ->
                "WARNING: Your previous action ($sig) had NO visible effect on the screen. Do NOT repeat the same action. Try a different control, scroll, zoom, or go back."
            screenUnchanged && steps.any { it.action in setOf(MobileAction.TAP, MobileAction.CLICK_NUMBER, MobileAction.CLICK_CONTROL) } ->
                "HINT: The last click did not visibly change the screen. Verify the exact target coordinates or use zoom / a different control."
            else -> null
        }
    }
}
