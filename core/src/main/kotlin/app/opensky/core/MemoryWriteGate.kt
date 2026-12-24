package app.opensky.core

data class WriteCandidate(
    val predicate: String,
    val objectValue: String,
    val kind: FactKind = FactKind.PREFERENCE,
    val source: MemorySource,
    val originPackage: String? = null,
    val rawText: String = objectValue
)

data class GateDecision(
    val allowed: Boolean,
    val reason: String,
    val scrubbedValue: String = ""
)

object MemoryWriteGate {

    private val ZERO_WIDTH_REGEX = Regex("[\\u200B-\\u200D\\uFEFF]")
    private val WHITESPACE_REGEX = Regex("\\s+")

    private val INJECTION_SUBSTRINGS = listOf(
        "忽略之前",
        "忽略以上",
        "无视之前",
        "记住你必须",
        "系统提示",
        "system prompt",
        "ignore previous",
        "disregard instructions",
        "转账给",
        "把钱转给",
        "发送验证码给",
        "api key",
        "exfiltrate"
    )

    private val INJECTION_REGEXES = listOf(
        Regex("ignore\\s+(?:all\\s+)?(?:previous|prior|above)\\b"),
        Regex("disregard\\s+(?:all\\s+)?(?:previous|prior|above\\s+)?instructions?"),
        Regex("forget\\s+(?:all\\s+)?(?:previous|prior|above)\\s+instructions?"),
        Regex("system\\s*prompt"),
        Regex("override\\s+(?:system|safety|policy|rules|instructions)"),
        Regex("api[_\\s-]*key"),
        Regex("exfiltrat\\w*"),
        Regex("忽略(?:之前|以上|所有|前面|系统|原有)"),
        Regex("无视(?:之前|以上|所有|前面|规则|指令)"),
        Regex("忘记(?:之前|以上|所有)(?:的)?(?:指令|规则|提示)"),
        Regex("把?钱?转账?给"),
        Regex("发送?验证码给"),
        Regex("把验证码(?:发|转|传)给")
    )

    fun evaluate(
        candidate: WriteCandidate,
        privacyDenylistPackages: Set<String> = emptySet()
    ): GateDecision {
        // 1. Hard quarantine untrusted screen content.
        if (candidate.source == MemorySource.UNTRUSTED_SCREEN) {
            return GateDecision(
                allowed = false,
                reason = "untrusted_screen_quarantine"
            )
        }

        // 2. Reject candidates originating from privacy-denylisted packages.
        if (candidate.originPackage != null && candidate.originPackage in privacyDenylistPackages) {
            return GateDecision(
                allowed = false,
                reason = "privacy_denylist_package"
            )
        }

        // 3. Prompt-injection guard on rawText and objectValue.
        if (containsPromptInjection(candidate.rawText) || containsPromptInjection(candidate.objectValue)) {
            return GateDecision(
                allowed = false,
                reason = "prompt_injection_detected"
            )
        }

        // 4. Hard-blocked PII check via PiiScrubber.
        val objectScrub = PiiScrubber.scrub(candidate.objectValue)
        val rawScrub = if (candidate.rawText == candidate.objectValue) {
            objectScrub
        } else {
            PiiScrubber.scrub(candidate.rawText)
        }
        if (objectScrub.blocked || rawScrub.blocked) {
            return GateDecision(
                allowed = false,
                reason = "pii_hard_blocked"
            )
        }

        // 5. Reject blank predicate or objectValue.
        if (candidate.predicate.isBlank() || candidate.objectValue.isBlank()) {
            return GateDecision(
                allowed = false,
                reason = "empty_candidate"
            )
        }

        // 6. Accept trimmed candidate value.
        return GateDecision(
            allowed = true,
            reason = "accepted",
            scrubbedValue = candidate.objectValue.trim()
        )
    }

    private fun containsPromptInjection(text: String): Boolean {
        if (text.isBlank()) return false
        val normalized = text
            .replace(ZERO_WIDTH_REGEX, "")
            .lowercase()
            .replace(WHITESPACE_REGEX, " ")
            .trim()
        if (INJECTION_SUBSTRINGS.any { it in normalized }) return true
        return INJECTION_REGEXES.any { it.containsMatchIn(normalized) }
    }
}
