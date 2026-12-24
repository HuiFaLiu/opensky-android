package app.opensky.android.agent

/**
 * Automatic secret & PII redactor applied before any trace text is stored or exported.
 * Preserves UI labels (e.g. "忘记密码", "API Key设置") while scrubbing actual credential values,
 * API tokens, OTP codes, bank cards, and national ID numbers.
 */
object TaskTraceRedactor {
    private val TOKEN_REGEX = Regex(
        """\b(?:sk-[A-Za-z0-9_\-]{12,}|AIza[0-9A-Za-z_\-]{20,}|gh[pousr]_[A-Za-z0-9]{16,}|xox[baprs]-[A-Za-z0-9\-]{10,}|rc-[0-9a-fA-F]{16,}|Bearer\s+[A-Za-z0-9._\-]{12,})""",
        RegexOption.IGNORE_CASE
    )
    private val KV_SECRET_REGEX = Regex(
        """(\b(?:password|passwd|passcode|pwd|secret|api[ _-]?key|access[ _-]?token|refresh[ _-]?token|authorization)\s*[:=：]\s*)(\S+)""",
        RegexOption.IGNORE_CASE
    )
    private val OTP_REGEX = Regex(
        """((?:验证码|校验码|动态码|otp|verification\s*code)\s*[:：是为]?\s*)(\d{4,8})""",
        RegexOption.IGNORE_CASE
    )
    private val BANK_CARD_REGEX = Regex("""\b\d{15,19}\b""")
    private val CN_ID_REGEX = Regex("""\b\d{17}[\dXx]\b""")

    fun redact(raw: String?, maxLen: Int = 360): String {
        if (raw.isNullOrEmpty()) return ""
        var out = raw.replace('\r', ' ').replace('\n', ' ').trim()
        out = TOKEN_REGEX.replace(out, "[REDACTED_TOKEN]")
        out = KV_SECRET_REGEX.replace(out) { m -> "${m.groupValues[1]}[REDACTED]" }
        out = OTP_REGEX.replace(out) { m -> "${m.groupValues[1]}[REDACTED_OTP]" }
        out = CN_ID_REGEX.replace(out, "[REDACTED_ID]")
        out = BANK_CARD_REGEX.replace(out, "[REDACTED_CARD]")
        return if (out.length > maxLen) out.take(maxLen) + "…" else out
    }
}
