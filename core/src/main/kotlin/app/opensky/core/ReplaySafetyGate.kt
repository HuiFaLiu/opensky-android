package app.opensky.core

/**
 * Verdict returned by [ReplaySafetyGate] indicating whether an action step is safe
 * to cache or deterministically replay, along with a machine-readable reason code.
 */
data class ReplayGateVerdict(
    val allowed: Boolean,
    val reason: String
)

/**
 * Pure JVM safety gate and anti-misclick guard for deterministic transition replay.
 * Enforces strict [RiskEffect.NONE] eligibility, blocks non-replayable and submit/risky
 * system actions, and verifies package identity and multi-attribute control fingerprints
 * against live UI controls before permitting replay.
 */
object ReplaySafetyGate {
    private val NON_REPLAYABLE_ACTIONS = setOf(
        MobileAction.ASK_USER,
        MobileAction.DONE,
        MobileAction.RECALL_SCREEN,
        MobileAction.WAIT,
        MobileAction.ZOOM
    )

    private val RISKY_SYSTEM_ACTIONS = setOf(
        "enter",
        "send",
        "submit",
        "confirm",
        "pay",
        "delete"
    )

    fun isStepSafeToCache(step: ActionStep, targetLabel: String? = null): Boolean =
        canCacheOrReplay(step = step, targetLabel = targetLabel).allowed

    fun canCacheOrReplay(
        step: ActionStep,
        targetLabel: String? = null,
        targetFingerprint: ReplayControlFingerprint? = null,
        liveControls: List<ReplayControlFingerprint>? = null,
        currentPackage: String = "",
        structuralUiSignature: String = "valid"
    ): ReplayGateVerdict {
        // 1. Prevent blind/weak RAG injection when structural UI signature is absent.
        if (structuralUiSignature.isBlank()) {
            return ReplayGateVerdict(false, "blank_ui_signature")
        }

        // 2. Block inherently non-replayable actions.
        if (step.action in NON_REPLAYABLE_ACTIONS) {
            return ReplayGateVerdict(false, "non_replayable_action")
        }

        // 3. Block TYPE actions that auto-submit.
        if (step.action == MobileAction.TYPE && step.submit) {
            return ReplayGateVerdict(false, "type_submit_blocked")
        }

        // 4. Block risky system key/action triggers.
        if (step.action == MobileAction.SYSTEM_ACTION && step.text?.trim()?.lowercase() in RISKY_SYSTEM_ACTIONS) {
            return ReplayGateVerdict(false, "risky_system_action")
        }

        // 5. Strict RiskEffect.NONE requirement (declared and locally classified).
        if (step.effect != RiskEffect.NONE) {
            return ReplayGateVerdict(false, "high_risk_effect:${step.effect.wire}")
        }
        val assessment = RiskClassifier.assess(
            step = step,
            targetLabel = targetLabel ?: targetFingerprint?.text,
            approvalMode = ApprovalMode.BALANCED
        )
        if (assessment.effect != RiskEffect.NONE) {
            return ReplayGateVerdict(false, "classified_risk:${assessment.effect.wire}")
        }

        // 6. Verify current package matches target fingerprint package when both are known.
        if (
            targetFingerprint != null &&
            currentPackage.isNotBlank() &&
            !targetFingerprint.packageName.equals(currentPackage, ignoreCase = true)
        ) {
            return ReplayGateVerdict(false, "package_mismatch")
        }

        // 7. Multi-attribute target control verification against live UI controls.
        if (liveControls != null && targetFingerprint != null) {
            val expectedText = targetFingerprint.text.trim()
            val expectedRole = targetFingerprint.role.trim()
            val expectedPkg = targetFingerprint.packageName.trim()
            val matched = liveControls.any { c ->
                c.text.trim().equals(expectedText, ignoreCase = true) &&
                    c.role.trim().equals(expectedRole, ignoreCase = true) &&
                    c.packageName.trim().equals(expectedPkg, ignoreCase = true)
            }
            if (!matched) {
                return ReplayGateVerdict(false, "control_fingerprint_mismatch")
            }
        }

        // 8. Safe for deterministic caching or replay.
        return ReplayGateVerdict(true, "safe_deterministic_replay")
    }
}
