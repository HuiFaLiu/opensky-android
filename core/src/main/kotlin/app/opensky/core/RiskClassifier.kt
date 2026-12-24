package app.opensky.core

/**
 * Port of opensky/app/controls/cost.js:
 * Local control labels always take precedence; model-declared risk can only escalate, never downgrade.
 * Respects ApprovalMode (FULL_AUTO only blocks PAY/DELETE/RUN; BALANCED also blocks SEND/AGREE/MOVE/RECORD; STRICT blocks all interactive steps).
 */
object RiskClassifier {
    private val PAY_WORDS = Regex(
        """(\b(pay|payment|buy|purchase|checkout|check out|subscribe|donate|transfer|wire transfer|send money|withdraw|bid|reserve|order now|place order|confirm payment|auto-?renew|refund)\b|支付|付款|立即支付|确认支付|确认付款|免密支付|购买|立即购买|下单|确认下单|提交订单|结算|转账|发红包|红包|充值|订阅|开通会员|立即开通|续费|自动续费|退款|打赏|提现|付款码|pagar|comprar|payer|bezahlen|kaufen)""",
        RegexOption.IGNORE_CASE
    )
    private val DELETE_WORDS = Regex(
        """(\b(delete|remove|erase|erase all|trash|discard|uninstall|wipe|destroy|clear all|clear data|empty trash|close account|delete account|deactivate account|reset all|factory reset|format)\b|删除|彻底删除|移除|清空|清空聊天记录|清空记录|清除全部|清除数据|卸载|注销|注销账号|关闭账号|关闭账户|重置手机|格式化|恢复出厂|永久删除|eliminar|supprimer|löschen)""",
        RegexOption.IGNORE_CASE
    )
    private val SEND_WORDS = Regex(
        """(\b(send|post|publish|submit|reply|share|broadcast|tweet|comment|upload|forward)\b|发送|发布|提交|发表|回复|转发|群发|分享到|上传)""",
        RegexOption.IGNORE_CASE
    )
    private val AGREE_WORDS = Regex(
        """(\b(agree|accept|allow|grant|authorize|consent|approve|trust|confirm)\b|同意|授权|允许访问|确认授权|签署|接受条款)""",
        RegexOption.IGNORE_CASE
    )
    private val MOVE_WORDS = Regex(
        """(\b(move|archive|sign out|log out|logout|disconnect|revoke|disable|turn off)\b|退出登录|登出|解除绑定|解绑|归档|撤销权限|关闭安全防护|关闭保护|取消订单)""",
        RegexOption.IGNORE_CASE
    )
    private val RUN_WORDS = Regex(
        """(\b(run|execute|install|terminal|shell|adb|root|superuser|grant all|reboot|restart|shutdown)\b|执行命令|安装未知|授予\s*root|允许所有权限|刷机|重启手机|关机)""",
        RegexOption.IGNORE_CASE
    )

    private val SAFE_DISMISS_EXACT = Regex(
        """^(?:关闭|关闭广告|关闭弹窗|取消|跳过|跳过广告|跳过\s*\d+\s*[s秒]?|暂不|暂不更新|暂不开启|暂不升级|暂不评价|不了|返回|退出|退出应用|稍后再说|以后再说|下次再说|不再提示|close|close\s+ad|cancel|dismiss|skip|skip\s+ad|not\s+now|maybe\s+later)$""",
        RegexOption.IGNORE_CASE
    )

    private val HIGH_RISK_EFFECTS = setOf(RiskEffect.PAY, RiskEffect.DELETE, RiskEffect.RUN)
    private val BALANCED_RISK_EFFECTS = HIGH_RISK_EFFECTS + setOf(
        RiskEffect.SEND, RiskEffect.AGREE, RiskEffect.MOVE, RiskEffect.RECORD
    )
    private val READ_ONLY_ACTIONS = setOf(
        MobileAction.SHOW_NUMBERS,
        MobileAction.HIDE_NUMBERS,
        MobileAction.POINT_CONTROL,
        MobileAction.LABEL,
        MobileAction.ZOOM,
        MobileAction.WAIT,
        MobileAction.ASK_USER,
        MobileAction.DONE
    )

    fun classifyLabel(label: String): RiskEffect =
        assess(ActionStep(MobileAction.TAP, x = 500, y = 500), targetLabel = label).effect

    fun isHighRisk(label: String): Boolean = classifyLabel(label) in HIGH_RISK_EFFECTS

    fun assess(
        step: ActionStep,
        targetLabel: String? = null,
        approvalMode: ApprovalMode = ApprovalMode.FULL_AUTO
    ): RiskAssessment {
        val rawLabel = (targetLabel ?: step.text ?: "").trim()
        val textToInspect = listOfNotNull(targetLabel, step.text, step.reason).joinToString(" ")
        val hasDangerousPayload = PAY_WORDS.containsMatchIn(rawLabel) ||
            DELETE_WORDS.containsMatchIn(rawLabel) ||
            RUN_WORDS.containsMatchIn(rawLabel) ||
            MOVE_WORDS.containsMatchIn(rawLabel)
        val isSafeDismissLabel = !hasDangerousPayload && SAFE_DISMISS_EXACT.matches(rawLabel)
        val localEffect = if (isSafeDismissLabel) {
            RiskEffect.NONE
        } else when {
            PAY_WORDS.containsMatchIn(textToInspect) -> RiskEffect.PAY
            DELETE_WORDS.containsMatchIn(textToInspect) -> RiskEffect.DELETE
            RUN_WORDS.containsMatchIn(textToInspect) -> RiskEffect.RUN
            SEND_WORDS.containsMatchIn(textToInspect) -> RiskEffect.SEND
            AGREE_WORDS.containsMatchIn(textToInspect) -> RiskEffect.AGREE
            MOVE_WORDS.containsMatchIn(textToInspect) -> RiskEffect.MOVE
            else -> RiskEffect.NONE
        }
        val finalEffect = if (localEffect.priority >= step.effect.priority) localEffect else step.effect
        val requiresApproval = when (approvalMode) {
            ApprovalMode.NEVER -> false
            ApprovalMode.FULL_AUTO -> finalEffect in HIGH_RISK_EFFECTS
            ApprovalMode.BALANCED -> finalEffect in BALANCED_RISK_EFFECTS
            ApprovalMode.STRICT -> step.action !in READ_ONLY_ACTIONS || finalEffect != RiskEffect.NONE
        }
        val reason = when (finalEffect) {
            RiskEffect.PAY -> "涉及支付或下单操作（${targetLabel ?: step.text ?: "支付"}）"
            RiskEffect.DELETE -> "涉及删除、清空或注销操作（${targetLabel ?: step.text ?: "删除"}）"
            RiskEffect.RUN -> "涉及高危系统/命令操作（${targetLabel ?: step.text ?: "执行"}）"
            RiskEffect.SEND -> "涉及发送或提交操作（${targetLabel ?: step.text ?: "发送"}）"
            RiskEffect.AGREE -> "涉及授权或同意条款（${targetLabel ?: step.text ?: "同意"}）"
            RiskEffect.MOVE -> "涉及账号登出或状态变更（${targetLabel ?: step.text ?: "变更"}）"
            RiskEffect.RECORD -> "涉及录屏或录音操作"
            RiskEffect.NONE -> if (requiresApproval) "严格模式：执行 ${step.action.wire} 前需确认" else "常规安全操作"
        }
        return RiskAssessment(finalEffect, requiresApproval, reason)
    }
}
