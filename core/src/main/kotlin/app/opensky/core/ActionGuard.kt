package app.opensky.core

enum class GuardSeverity {
    NONE,
    HINT,
    WARNING,
    CRITICAL
}

enum class GuardKind {
    NONE,
    CLICK_NO_EFFECT,
    SCROLL_BOUNDARY,
    REPEAT_ACTION,
    STAGNANT_LOOP,
    OSCILLATION_LOOP,
    UNEXPECTED_APP_EXIT
}

data class GuardVerdict(
    val kind: GuardKind,
    val severity: GuardSeverity,
    val message: String?,
    val shouldAskUser: Boolean = false,
    val askUserPrompt: String? = null
) {
    val requiresRecovery: Boolean
        get() = severity == GuardSeverity.CRITICAL ||
            kind == GuardKind.OSCILLATION_LOOP ||
            kind == GuardKind.UNEXPECTED_APP_EXIT

    companion object {
        val OK = GuardVerdict(GuardKind.NONE, GuardSeverity.NONE, null)
    }
}

internal fun isFrameHashSame(a: Long, b: Long): Boolean {
    if (a == b) return true
    val looksPerceptual64 = ((a ushr 32) != 0L && (b ushr 32) != 0L)
    return looksPerceptual64 && java.lang.Long.bitCount(a xor b) <= 2
}

data class StateKey(
    val packageName: String,
    val uiFingerprint: Long,
    val frameHash: Long
) {
    fun matches(other: StateKey): Boolean {
        val pkgCompatible = packageName == other.packageName ||
            (packageName.isBlank() && other.packageName.isBlank())
        if (!pkgCompatible) return false
        if (frameHash != 0L && other.frameHash != 0L && !isFrameHashSame(frameHash, other.frameHash)) {
            return false
        }
        if (uiFingerprint != 0L && other.uiFingerprint != 0L) {
            return uiFingerprint == other.uiFingerprint
        }
        if (frameHash != 0L && other.frameHash != 0L) {
            return isFrameHashSame(frameHash, other.frameHash)
        }
        return false
    }

    fun isMeaningful(): Boolean = uiFingerprint != 0L || frameHash != 0L
}

/**
 * Prevents blind infinite loops and unexpected app exits in multi-turn autonomous execution:
 * - Detects repeated identical actions when EITHER visual hash OR deep UI fingerprint is unchanged
 * - Detects state-based oscillation cycles (period-2 A↔B↔A↔B, period-3 A→B→C→A→B→C, frequent revisits)
 *   even when screen hashes change between states (stagnantStreak == 0)
 * - Falls back to action-signature oscillation ONLY when state history is absent or screen is unchanged
 *   (preventing false positives on alternating keypad taps like Calculator "1-2-1-2")
 * - Avoids false oscillation triggers on intentional cross-app OPEN_APP switches
 * - Detects unexpected app exits back to the home launcher
 * - Tracks consecutive stagnant turns (3+ triggers CRITICAL escalation)
 */
class ActionGuard {
    private var lastSignature: String = ""
    private var repeatCount: Int = 0
    private var consecutiveStagnantTurns: Int = 0
    private var lastTypedPkg: String = ""
    private var lastTypedTextNormalized: String = ""
    private var consecutiveSamePkgTypes: Int = 0
    private var consecutiveFailedEnterTurns: Int = 0
    private val recentSignatures = ArrayDeque<String>()
    private val recentStates = ArrayDeque<StateKey>()

    val stagnantStreak: Int
        get() = consecutiveStagnantTurns

    fun reset() {
        lastSignature = ""
        repeatCount = 0
        consecutiveStagnantTurns = 0
        lastTypedPkg = ""
        lastTypedTextNormalized = ""
        consecutiveSamePkgTypes = 0
        consecutiveFailedEnterTurns = 0
        recentSignatures.clear()
        recentStates.clear()
    }

    fun signatureOf(steps: List<ActionStep>): String =
        steps.joinToString("|") { s ->
            when (s.action) {
                MobileAction.TAP, MobileAction.LONG_PRESS -> "${s.action.wire}:${(s.x ?: 0) / 30},${(s.y ?: 0) / 30}"
                MobileAction.CLICK_NUMBER -> "num:${s.number}"
                MobileAction.CLICK_CONTROL -> "ctrl:${s.text?.lowercase()?.trim()}"
                MobileAction.OPEN_APP -> "app:${s.text?.lowercase()?.trim()}"
                MobileAction.TYPE -> "type:${s.text?.trim()?.take(24)}"
                MobileAction.SCROLL -> "scroll:${if ((s.dy ?: 0) >= 0) "down" else "up"}"
                MobileAction.SWIPE -> "swipe:${(s.x ?: 0) / 80},${(s.y ?: 0) / 80}->${(s.x2 ?: 0) / 80},${(s.y2 ?: 0) / 80}"
                else -> "${s.action.wire}:${s.text.orEmpty()}"
            }
        }

    fun evaluate(
        steps: List<ActionStep>,
        beforeHash: Long,
        afterHash: Long,
        beforeUiFp: Long = 0L,
        afterUiFp: Long = 0L,
        beforePkg: String = "",
        afterPkg: String = "",
        isLauncherAfter: Boolean = false,
        stepFailed: Boolean = false
    ): GuardVerdict {
        val sig = signatureOf(steps)
        val hasBothHashes = beforeHash != 0L && afterHash != 0L
        val hashUnchanged = hasBothHashes && isFrameHashSame(beforeHash, afterHash)
        val hashChanged = hasBothHashes && !isFrameHashSame(beforeHash, afterHash)
        val uiUnchanged = (beforeUiFp != 0L && beforeUiFp == afterUiFp)
        // Let a real visual frame change override a stale container UI fingerprint on WebView/Canvas.
        val screenUnchanged = hashUnchanged || (uiUnchanged && !hashChanged)

        recentSignatures.addLast(sig)
        while (recentSignatures.size > 8) recentSignatures.removeFirst()

        val beforeState = StateKey(beforePkg, beforeUiFp, beforeHash)
        val afterState = StateKey(afterPkg, afterUiFp, afterHash)
        if (recentStates.isEmpty() && beforeState.isMeaningful()) {
            recentStates.addLast(beforeState)
        }
        if (afterState.isMeaningful()) {
            recentStates.addLast(afterState)
            while (recentStates.size > 8) recentStates.removeFirst()
        }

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

        val lastTypeStep = steps.lastOrNull { it.action == MobileAction.TYPE }
        val samePkg = beforePkg.isBlank() || afterPkg.isBlank() || beforePkg == afterPkg
        val pkg = afterPkg.ifBlank { beforePkg }
        if (lastTypeStep == null) {
            // Non-TYPE turns (e.g. TAP / CLICK_NUMBER / SWIPE) must never trigger INPUT-SUBMIT CHURN.
            consecutiveSamePkgTypes = 0
            lastTypedTextNormalized = ""
            lastTypedPkg = ""
        } else {
            val typedText = lastTypeStep.text.orEmpty().trim().lowercase()
            val hasSubmitFollowUp = steps.any { step ->
                when (step.action) {
                    MobileAction.CLICK_NUMBER, MobileAction.CLICK_CONTROL ->
                        step.text.orEmpty().trim().lowercase() in SUBMIT_LABELS
                    MobileAction.SYSTEM_ACTION ->
                        step.text.orEmpty().trim().lowercase() in SUBMIT_SYSTEM_ACTIONS
                    else -> false
                }
            }
            if (hasSubmitFollowUp && !screenUnchanged) {
                consecutiveSamePkgTypes = 0
                lastTypedTextNormalized = ""
                lastTypedPkg = ""
            } else if (samePkg && pkg == lastTypedPkg &&
                typedText.isNotEmpty() && lastTypedTextNormalized.isNotEmpty() &&
                (typedText == lastTypedTextNormalized ||
                    typedText.startsWith(lastTypedTextNormalized) ||
                    lastTypedTextNormalized.startsWith(typedText))
            ) {
                consecutiveSamePkgTypes += 1
                lastTypedTextNormalized = typedText
            } else {
                lastTypedPkg = pkg
                lastTypedTextNormalized = typedText
                consecutiveSamePkgTypes = 1
            }
        }

        val hasEnterSubmitAction = steps.any {
            it.action == MobileAction.SYSTEM_ACTION &&
                it.text.orEmpty().trim().lowercase() in SUBMIT_SYSTEM_ACTIONS
        }
        if (hasEnterSubmitAction && (stepFailed || screenUnchanged)) {
            consecutiveFailedEnterTurns += 1
        } else {
            consecutiveFailedEnterTurns = 0
        }

        // 1. Unexpected app exit back to launcher (crash, inadvertent Back-out, or home press without app switch)
        val calledHome = steps.any {
            it.action == MobileAction.SYSTEM_ACTION && it.text.orEmpty().trim().lowercase() == "home"
        }
        val hasAppSwitchOrAsk = steps.any {
            it.action == MobileAction.OPEN_APP || it.action == MobileAction.ASK_USER
        }
        if (isLauncherAfter &&
            beforePkg.isNotBlank() &&
            afterPkg.isNotBlank() &&
            beforePkg != afterPkg &&
            calledHome &&
            !hasAppSwitchOrAsk &&
            recentSignatures.size >= 2
        ) {
            return GuardVerdict(
                kind = GuardKind.UNEXPECTED_APP_EXIT,
                severity = GuardSeverity.WARNING,
                message = "UNEXPECTED_APP_EXIT: system_action(\"home\") exited $beforePkg to the launcher ($afterPkg). To navigate back or return to the main feed within the same app, use system_action(\"back\") or tap the \"首页\" tab instead of pressing \"home\"."
            )
        }
        val intentionalHomeOrSwitch = steps.any {
            (it.action == MobileAction.SYSTEM_ACTION && it.text.orEmpty().trim().lowercase() in setOf("home", "recents")) ||
                it.action == MobileAction.OPEN_APP ||
                it.action == MobileAction.ASK_USER
        }
        if (isLauncherAfter &&
            beforePkg.isNotBlank() &&
            afterPkg.isNotBlank() &&
            beforePkg != afterPkg &&
            !intentionalHomeOrSwitch
        ) {
            return GuardVerdict(
                kind = GuardKind.UNEXPECTED_APP_EXIT,
                severity = GuardSeverity.CRITICAL,
                message = "UNEXPECTED_APP_EXIT: The app ($beforePkg) unexpectedly exited to the home launcher ($afterPkg) after ${sig.ifBlank { "the last action" }}. Re-open the target app and use TaskMemory to resume from where you left off."
            )
        }

        // 2. State-based oscillation (period-2, period-3, or frequent revisit) & signature period-2 fallback
        val intentionalCrossAppSwitch = steps.any { it.action == MobileAction.OPEN_APP } &&
            afterPkg.isNotBlank() && afterPkg != beforePkg
        val stateOscillating = !intentionalCrossAppSwitch && detectStateOscillation(screenUnchanged)
        // Gate signature-only A-B-A-B fallback: if we have meaningful state fingerprints and the screen
        // genuinely progressed to new states (e.g., typing "1-2-1-2" on a calculator), do NOT false-positive.
        val allowSigFallback = recentStates.size < 4 || screenUnchanged
        val sigOscillating = allowSigFallback && !intentionalCrossAppSwitch && recentSignatures.size >= 4 && run {
            val list = recentSignatures.toList()
            val n = list.size
            list[n - 1] == list[n - 3] && list[n - 2] == list[n - 4] && list[n - 1] != list[n - 2]
        }

        if (stateOscillating || sigOscillating) {
            return GuardVerdict(
                kind = GuardKind.OSCILLATION_LOOP,
                severity = GuardSeverity.CRITICAL,
                message = "OSCILLATION LOOP DETECTED: You are cycling between previously visited screens/actions ($sig) without making progress. Stop repeating; press Back, use a DeepLink system_action, or try a completely different control."
            )
        }

        // 2b. Repeated TYPE-without-submit churn in the same app (e.g. keyboard hiding Send button)
        if (consecutiveSamePkgTypes >= 2) {
            return GuardVerdict(
                kind = GuardKind.STAGNANT_LOOP,
                severity = GuardSeverity.CRITICAL,
                message = "CRITICAL INPUT-SUBMIT CHURN DETECTED: You have typed into the same app (${afterPkg.ifBlank { beforePkg }}) $consecutiveSamePkgTypes turns in a row without submitting or advancing. Do NOT call type again! Dismiss the soft keyboard with system_action(\"back\") if it covers the Send/Search button, or click the Send/Search icon directly."
            )
        }

        // 2c. Enter/submit circuit breaker: stop wasting turns repeating failed system_action("enter")
        if ((consecutiveFailedEnterTurns >= 1 && screenUnchanged) || consecutiveFailedEnterTurns >= 2) {
            val severity = if (consecutiveFailedEnterTurns >= 2) GuardSeverity.CRITICAL else GuardSeverity.WARNING
            return GuardVerdict(
                kind = GuardKind.STAGNANT_LOOP,
                severity = severity,
                message = "ENTER/SUBMIT FAILED: system_action(\"enter\") did not submit on this app. Do NOT emit blank system_action() or repeat enter. Do NOT call system_action(\"enter\") again! Directly TAP or CLICK_NUMBER the visible '搜索'/'发送' button in the top-right or bottom-right."
            )
        }

        // 3. Consecutive stagnant turns
        if (consecutiveStagnantTurns >= ASK_USER_STAGNANT_THRESHOLD) {
            return GuardVerdict(
                kind = GuardKind.STAGNANT_LOOP,
                severity = GuardSeverity.CRITICAL,
                message = "CRITICAL LOOP DETECTED: The screen has NOT changed for $consecutiveStagnantTurns consecutive turns! Escalating to user assistance (ask_user) instead of retrying.",
                shouldAskUser = true,
                askUserPrompt = "连续 $consecutiveStagnantTurns 次操作后页面仍无变化，可能当前控件无法响应自动点击。请帮我手动点一下目标位置，或告诉我接下来怎么操作？"
            )
        }
        if (consecutiveStagnantTurns >= 3) {
            return GuardVerdict(
                kind = GuardKind.STAGNANT_LOOP,
                severity = GuardSeverity.CRITICAL,
                message = "CRITICAL LOOP DETECTED: The screen has NOT changed for $consecutiveStagnantTurns consecutive turns! Do NOT click similar buttons again. Dismiss popups, scroll, press Back, or switch to a DeepLink/different app. Try tapping the '搜索' button, using physical tap(x, y) on a different region, or calling ask_user if the page is blocked."
            )
        }

        // 4. Scroll boundary detection on 1st stagnant scroll
        val isSingleScroll = steps.size == 1 && steps[0].action == MobileAction.SCROLL
        if (screenUnchanged && isSingleScroll) {
            val isDown = (steps[0].dy ?: 0) >= 0
            val boundary = if (isDown) "BOTTOM_OF_LIST" else "TOP_OF_LIST"
            val dirText = if (isDown) "down" else "up"
            val oppText = if (isDown) "up" else "down"
            return GuardVerdict(
                kind = GuardKind.SCROLL_BOUNDARY,
                severity = GuardSeverity.WARNING,
                message = "$boundary: Scrolling $dirText had NO effect on the screen. You have likely reached the end of the scrollable container. Stop scrolling $dirText; switch tabs, use search, scroll $oppText, or finish with what is currently visible."
            )
        }

        // 5. Repeat action / single no-effect click
        return when {
            repeatCount >= 4 && screenUnchanged -> GuardVerdict(
                kind = GuardKind.REPEAT_ACTION,
                severity = GuardSeverity.WARNING,
                message = "WARNING: Your previous action ($sig) had NO visible effect on the screen. Do NOT repeat the same action. Try a different control, scroll, zoom, or go back.",
                shouldAskUser = repeatCount >= 5,
                askUserPrompt = if (repeatCount >= 5) {
                    "同一个操作已连续重复 $repeatCount 次但页面无变化，请帮我手动操作一下或告诉我接下来怎么做？"
                } else {
                    null
                }
            )
            repeatCount >= 2 && screenUnchanged -> GuardVerdict(
                kind = GuardKind.REPEAT_ACTION,
                severity = GuardSeverity.WARNING,
                message = "WARNING: Your previous action ($sig) had NO visible effect on the screen. Do NOT repeat the same action. Try a different control, scroll, zoom, or go back."
            )
            screenUnchanged && steps.any {
                it.action in setOf(MobileAction.TAP, MobileAction.CLICK_NUMBER, MobileAction.CLICK_CONTROL, MobileAction.TYPE)
            } -> GuardVerdict(
                kind = GuardKind.CLICK_NO_EFFECT,
                severity = GuardSeverity.HINT,
                message = "HINT: The last click did not visibly change the screen. Verify the exact target coordinates or use zoom / a different control."
            )
            else -> GuardVerdict.OK
        }
    }

    fun recordAndCheck(
        steps: List<ActionStep>,
        beforeHash: Long,
        afterHash: Long,
        beforeUiFp: Long = 0L,
        afterUiFp: Long = 0L
    ): String? = evaluate(
        steps = steps,
        beforeHash = beforeHash,
        afterHash = afterHash,
        beforeUiFp = beforeUiFp,
        afterUiFp = afterUiFp
    ).message

    private fun detectStateOscillation(screenUnchanged: Boolean): Boolean {
        val list = recentStates.toList()
        val n = list.size
        // Period-2 state cycle: A -> B -> A -> B
        if (n >= 4 &&
            list[n - 1].matches(list[n - 3]) &&
            list[n - 2].matches(list[n - 4]) &&
            !list[n - 1].matches(list[n - 2])
        ) {
            return true
        }
        // Period-3 state cycle: A -> B -> C -> A -> B -> C
        if (n >= 6 &&
            list[n - 1].matches(list[n - 4]) &&
            list[n - 2].matches(list[n - 5]) &&
            list[n - 3].matches(list[n - 6]) &&
            (!list[n - 1].matches(list[n - 2]) || !list[n - 2].matches(list[n - 3]))
        ) {
            return true
        }
        // Frequent revisit (>= 3 matches in last 6 states) when screen actually transitioned,
        // exempting legitimate hub-and-spoke multi-entity inspection (e.g. A->B->A->C->A->D where spokes are distinct)
        if (!screenUnchanged && n >= 5) {
            val window = list.takeLast(6)
            val latest = window.last()
            val matches = window.count { it.matches(latest) }
            val otherStates = window.filter { !it.matches(latest) }
            var uniqueOtherCount = 0
            for (i in otherStates.indices) {
                if ((0 until i).none { j -> otherStates[j].matches(otherStates[i]) }) {
                    uniqueOtherCount++
                }
            }
            val isHubAndSpokeProgress = otherStates.size >= 2 && uniqueOtherCount == otherStates.size
            if (matches >= 3 && otherStates.isNotEmpty() && !isHubAndSpokeProgress) {
                return true
            }
        }
        return false
    }

    companion object {
        const val ASK_USER_STAGNANT_THRESHOLD = 5
        private val SUBMIT_LABELS = setOf("发送", "搜索", "确定", "send", "search")
        private val SUBMIT_SYSTEM_ACTIONS = setOf("enter", "search", "submit", "send")
    }
}
