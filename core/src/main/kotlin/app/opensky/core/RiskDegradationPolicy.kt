package app.opensky.core

/**
 * Zero-hardcoding generic risk & privacy degradation evaluator.
 *
 * Detects OS-level privacy/security barriers (FLAG_SECURE screenshot errors, low-entropy black frames,
 * focused password fields, accessibilityDataSensitive sparse trees, or repeated silent-dropped taps
 * caused by Android 12+ untrusted-touch / filterTouchesWhenObscured enforcement) and routes cleanly
 * into HUMAN_YIELDED with synchronous 0ms full-overlay removal.
 */
object RiskDegradationPolicy {

    sealed interface DegradationDecision {
        object Proceed : DegradationDecision
        data class YieldToHuman(
            val reasonCode: String,
            val clearAllOverlays: Boolean = true,
            val userMessageZh: String
        ) : DegradationDecision
    }

    fun evaluate(
        secureWindowError: Boolean = false,
        lowEntropyBlackFrame: Boolean = false,
        isPasswordFocused: Boolean = false,
        sparseSensitiveTree: Boolean = false,
        consecutiveNoOpTaps: Int = 0
    ): DegradationDecision {
        return when {
            secureWindowError -> DegradationDecision.YieldToHuman(
                reasonCode = "FLAG_SECURE_WINDOW",
                clearAllOverlays = true,
                userMessageZh = "当前页面受系统隐私保护，已自动隐藏悬浮窗并交由你手动操作。"
            )
            isPasswordFocused -> DegradationDecision.YieldToHuman(
                reasonCode = "PASSWORD_FIELD_FOCUSED",
                clearAllOverlays = true,
                userMessageZh = "检测到密码或敏感输入框，已暂停自动化并交由你手动输入。"
            )
            lowEntropyBlackFrame && sparseSensitiveTree -> DegradationDecision.YieldToHuman(
                reasonCode = "SENSITIVE_OPAQUE_SCREEN",
                clearAllOverlays = true,
                userMessageZh = "当前界面受隐私策略限制不可读取，已暂停并请手动完成后点击继续。"
            )
            consecutiveNoOpTaps >= 2 -> DegradationDecision.YieldToHuman(
                reasonCode = "CONSECUTIVE_OBSCURED_NOOP_TAPS",
                clearAllOverlays = true,
                userMessageZh = "目标页面拦截了悬浮层触控，已清空悬浮窗并交由你手动点击。"
            )
            else -> DegradationDecision.Proceed
        }
    }
}
