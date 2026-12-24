package app.opensky.core

data class ScrubResult(
    val cleanText: String,
    val blocked: Boolean,
    val matchedCategories: List<String>
)

/**
 * Strict PII & secret scrubber for Sora v4.9.0 memory, prompts, and logs.
 * Normalizes fullwidth digits/separators before detection and hard-blocks
 * credentials, OTPs, Luhn-valid bank cards, Chinese Resident IDs, and
 * sensitive medical diagnosis strings.
 */
object PiiScrubber {
    const val CATEGORY_API_KEY = "API_KEY"
    const val CATEGORY_PASSWORD = "PASSWORD"
    const val CATEGORY_OTP = "OTP"
    const val CATEGORY_BANK_CARD = "BANK_CARD"
    const val CATEGORY_CN_ID = "CN_ID"
    const val CATEGORY_SSN = "SSN"
    const val CATEGORY_MEDICAL = "MEDICAL"

    private const val MAX_LOG_LEN = 360

    private val API_KEY_TOKEN_REGEX = Regex(
        """\b(?:sk-[A-Za-z0-9_\-]{12,}|AIza[0-9A-Za-z_\-]{20,}|gh[pousr]_[A-Za-z0-9]{16,}|xox[baprs]-[A-Za-z0-9\-]{10,}|rc-[0-9a-fA-F]{16,}|Bearer\s+[A-Za-z0-9._\-]{12,})""",
        RegexOption.IGNORE_CASE
    )

    private val API_KEY_KV_REGEX = Regex(
        """(\b(?:api[ _-]?key|access[ _-]?token|refresh[ _-]?token|auth[ _-]?token|token|secret|authorization)\s*[:=：]\s*)(\S+)""",
        RegexOption.IGNORE_CASE
    )

    private val PASSWORD_KV_REGEX = Regex(
        """((?:支付密码|登录密码|密码|password|passwd|passcode|pwd|pin码?|cvv|cvc|安全码)\s*[:=：是为]\s*)([A-Za-z0-9!@#$%^&*_.\-+]{3,})""",
        RegexOption.IGNORE_CASE
    )

    private val PASSWORD_SPACE_REGEX = Regex(
        """((?:\b(?:password|passwd|passcode|pwd)\b)\s+)([A-Za-z0-9!@#$%^&*_.\-+]{4,})""",
        RegexOption.IGNORE_CASE
    )

    private val PIN_CVV_SPACE_REGEX = Regex(
        """((?:\b(?:pin|cvv|cvc)\b|安全码|pin码)\s+)(\d{3,8})(?!\d)""",
        RegexOption.IGNORE_CASE
    )

    private val OTP_REGEX = Regex(
        """((?:验证码|动态码|校验码|短信码|otp|verification\s*code)[^\d\n]{0,12})(\d{4,8})(?!\d)""",
        RegexOption.IGNORE_CASE
    )

    private val CN_ID_REGEX = Regex("""(?<!\d)\d{17}[\dXx](?![\dA-Za-z])""")

    private val SSN_REGEX = Regex("""(?<!\d)\d{3}-\d{2}-\d{4}(?!\d)""")

    private val BANK_CARD_CONTEXT_REGEX = Regex(
        """((?:银行卡号?|信用卡号?|储蓄卡号?|借记卡号?|card\s*number)\s*[:：是为]?\s*)(\d(?:[ -]?\d){12,18})(?!\d)""",
        RegexOption.IGNORE_CASE
    )

    private val BANK_CARD_CANDIDATE_REGEX = Regex("""(?<!\d)\d(?:[ -]?\d){12,18}(?!\d)""")

    private val CN_PHONE_LOG_REGEX = Regex("""(?<!\d)1[3-9]\d{9}(?!\d)""")

    private val MEDICAL_REGEX = Regex(
        """(?:(?:病历号|诊断结果|体检报告编号)\s*[:：是为]?\s*[^\s，,。；;]{1,40}|艾滋|抑郁症处方)"""
    )

    fun scrub(text: String): ScrubResult {
        if (text.isEmpty()) {
            return ScrubResult(cleanText = "", blocked = false, matchedCategories = emptyList())
        }

        val normalized = normalizeFullwidth(text)
        var out = normalized
        val matched = LinkedHashSet<String>()

        // 1. API keys & tokens
        out = API_KEY_TOKEN_REGEX.replace(out) {
            matched.add(CATEGORY_API_KEY)
            "[REDACTED_$CATEGORY_API_KEY]"
        }
        out = API_KEY_KV_REGEX.replace(out) { m ->
            matched.add(CATEGORY_API_KEY)
            "${m.groupValues[1]}[REDACTED_$CATEGORY_API_KEY]"
        }

        // 2. Passwords / PINs / CVV
        out = PASSWORD_KV_REGEX.replace(out) { m ->
            matched.add(CATEGORY_PASSWORD)
            "${m.groupValues[1]}[REDACTED_$CATEGORY_PASSWORD]"
        }
        out = PASSWORD_SPACE_REGEX.replace(out) { m ->
            matched.add(CATEGORY_PASSWORD)
            "${m.groupValues[1]}[REDACTED_$CATEGORY_PASSWORD]"
        }
        out = PIN_CVV_SPACE_REGEX.replace(out) { m ->
            matched.add(CATEGORY_PASSWORD)
            "${m.groupValues[1]}[REDACTED_$CATEGORY_PASSWORD]"
        }

        // 3. OTP / verification codes
        out = OTP_REGEX.replace(out) { m ->
            matched.add(CATEGORY_OTP)
            "${m.groupValues[1]}[REDACTED_$CATEGORY_OTP]"
        }

        // 4. Bank cards (explicitly labeled 13-19 digits OR standalone Luhn-valid 13-19 digits; before CN_ID)
        out = BANK_CARD_CONTEXT_REGEX.replace(out) { m ->
            matched.add(CATEGORY_BANK_CARD)
            "${m.groupValues[1]}[REDACTED_$CATEGORY_BANK_CARD]"
        }
        out = BANK_CARD_CANDIDATE_REGEX.replace(out) { m ->
            val digits = m.value.filter { it in '0'..'9' }
            if (passesLuhn(digits)) {
                matched.add(CATEGORY_BANK_CARD)
                "[REDACTED_$CATEGORY_BANK_CARD]"
            } else {
                m.value
            }
        }

        // 5. Chinese 18-char Resident ID numbers & US SSN
        out = CN_ID_REGEX.replace(out) {
            matched.add(CATEGORY_CN_ID)
            "[REDACTED_$CATEGORY_CN_ID]"
        }
        out = SSN_REGEX.replace(out) {
            matched.add(CATEGORY_SSN)
            "[REDACTED_$CATEGORY_SSN]"
        }

        // 6. Sensitive medical / health diagnosis strings
        out = MEDICAL_REGEX.replace(out) {
            matched.add(CATEGORY_MEDICAL)
            "[REDACTED_$CATEGORY_MEDICAL]"
        }

        val blocked = matched.isNotEmpty()
        return ScrubResult(
            cleanText = if (blocked) out else text,
            blocked = blocked,
            matchedCategories = matched.toList()
        )
    }

    fun containsHardBlockedPii(text: String): Boolean = scrub(text).blocked

    fun redactForLog(text: String): String {
        val scrubbed = scrub(text).cleanText
        val noPhone = CN_PHONE_LOG_REGEX.replace(scrubbed, "[REDACTED_PHONE]")
        val cleaned = noPhone.replace('\r', ' ').replace('\n', ' ').trim()
        return if (cleaned.length > MAX_LOG_LEN) cleaned.take(MAX_LOG_LEN) + "…" else cleaned
    }

    /**
     * Redacts hard-blocked PII and Chinese mobile numbers for prompt injection
     * while preserving newlines and full length (no [MAX_LOG_LEN] truncation).
     */
    fun redactForPrompt(text: String): String {
        val scrubbed = scrub(text).cleanText
        return CN_PHONE_LOG_REGEX.replace(scrubbed, "[REDACTED_PHONE]")
    }

    private fun normalizeFullwidth(text: String): String {
        val sb = StringBuilder(text.length)
        for (ch in text) {
            val mapped = when (ch) {
                in '０'..'９' -> '0' + (ch - '０')
                'Ｘ' -> 'X'
                'ｘ' -> 'x'
                '－', '—', '–' -> '-'
                '\u3000', '\u00A0' -> ' '
                else -> ch
            }
            sb.append(mapped)
        }
        return sb.toString()
    }

    internal fun passesLuhn(digits: String): Boolean {
        if (digits.length !in 13..19) return false
        var sum = 0
        var alternate = false
        for (i in digits.length - 1 downTo 0) {
            val d = digits[i] - '0'
            if (d !in 0..9) return false
            var n = d
            if (alternate) {
                n *= 2
                if (n > 9) n -= 9
            }
            sum += n
            alternate = !alternate
        }
        return sum % 10 == 0
    }
}
