package app.opensky.core

enum class PopupDismissDecision {
    SAFE_SPLASH_SKIP,
    SAFE_BENIGN_MODAL,
    BLOCKED_UNSAFE_CONTEXT,
    NOT_A_DISMISS_BUTTON
}

/**
 * Pure-JVM safety gate for 0-token local dismissal of splash ads and benign popups
 * (update-later, promo banners, cookie notices).
 *
 * Enforces a strict negative blocklist FIRST: if either the candidate button OR any
 * surrounding dialog text mentions payment, deletion, login/2FA, confirmation, or
 * system permissions, auto-dismissal is unconditionally blocked.
 */
object PopupSafetyClassifier {
    private val UNSAFE_CONTEXT_REGEX = Regex(
        """(\b(pay|payment|checkout|purchase|order|subscribe|renew|transfer|withdraw|delete|remove|erase|uninstall|reset|logout|sign\s*out|login|sign\s*in|password|passcode|otp|2fa|verification\s*code|two-factor|captcha|allow|deny|permission|confirm|submit|send|post|publish|grant)\b|支付|付款|下单|结算|购买|续费|订阅|转账|提现|红包|删除|清空|卸载|注销|重置|恢复出厂|退出登录|登录|密码|验证码|二次验证|身份验证|人脸识别|指纹|权限|允许|拒绝|禁止|确认|确定|提交|发送|发布|授权|签署|同意)""",
        RegexOption.IGNORE_CASE
    )

    private val SPLASH_SKIP_REGEX = Regex(
        """^(?:跳过(?:广告)?|skip(?:\s*ad)?)(?:\s*[\(（]?\d+\s*[s秒]?[\)）]?)?$""",
        RegexOption.IGNORE_CASE
    )

    private val BENIGN_DISMISS_REGEX = Regex(
        """^(?:暂不更新|稍后再说|以后再说|下次再说|以后再评价|暂不评价|不再提示|暂不开启|暂不升级|残忍拒绝|残忍离开|关闭广告|关闭弹窗|我知道了|知道了|not\s*now|maybe\s*later|skip\s*for\s*now|skip\s*update|remind\s*me\s*later|rate\s*later|no\s*thanks|not\s*interested|dismiss|accept\s*necessary\s*only|reject\s*non-essential)$""",
        RegexOption.IGNORE_CASE
    )

    fun classify(buttonLabel: String, surroundingText: String = ""): PopupDismissDecision {
        val label = buttonLabel.trim()
        if (label.isEmpty() || label.length > 24) return PopupDismissDecision.NOT_A_DISMISS_BUTTON

        if (UNSAFE_CONTEXT_REGEX.containsMatchIn(label) ||
            (surroundingText.isNotBlank() && UNSAFE_CONTEXT_REGEX.containsMatchIn(surroundingText))
        ) {
            return PopupDismissDecision.BLOCKED_UNSAFE_CONTEXT
        }

        if (SPLASH_SKIP_REGEX.matches(label)) return PopupDismissDecision.SAFE_SPLASH_SKIP
        if (BENIGN_DISMISS_REGEX.matches(label)) return PopupDismissDecision.SAFE_BENIGN_MODAL
        return PopupDismissDecision.NOT_A_DISMISS_BUTTON
    }

    fun isSafeToAutoDismiss(buttonLabel: String, surroundingText: String = ""): Boolean =
        classify(buttonLabel, surroundingText).let {
            it == PopupDismissDecision.SAFE_SPLASH_SKIP || it == PopupDismissDecision.SAFE_BENIGN_MODAL
        }
}
