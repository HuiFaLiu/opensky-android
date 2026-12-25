package app.opensky.core

/**
 * Lightweight V-Droid style candidate short-index coder for Tier-1 text-only turns.
 *
 * Maps eligible interactive [NormalizedControl] entries onto compact 1-based short codes
 * (`C1..CN`, capped at [MAX_ELIGIBLE_CONTROLS]) so the planner can emit fewer output tokens.
 */
object CandidateActionCoder {
    const val MAX_ELIGIBLE_CONTROLS = 30
    private const val MAX_LABEL_CHARS = 20
    private val SHORT_CODE_REGEX = Regex("""^[Cc]?(\d+)$""")

    data class CandidateEntry(
        val code: Int,
        val controlNumber: Int,
        val label: String,
        val clickable: Boolean,
        val editable: Boolean
    )

    data class CandidateCodebook(
        val entries: List<CandidateEntry>,
        val promptBlock: String
    )

    fun isEligible(isTier1TextOnly: Boolean, controls: List<NormalizedControl>): Boolean {
        if (!isTier1TextOnly) return false
        var count = 0
        for (control in controls) {
            if (isInteractiveCandidate(control)) {
                count++
                if (count > MAX_ELIGIBLE_CONTROLS) return false
            }
        }
        return count in 1..MAX_ELIGIBLE_CONTROLS
    }

    fun encode(controls: List<NormalizedControl>): CandidateCodebook? {
        val eligible = ArrayList<Pair<Int, NormalizedControl>>()
        for (index in controls.indices) {
            val control = controls[index]
            if (isInteractiveCandidate(control)) {
                eligible.add((index + 1) to control)
                if (eligible.size > MAX_ELIGIBLE_CONTROLS) return null
            }
        }
        if (eligible.isEmpty()) return null

        val entries = ArrayList<CandidateEntry>(eligible.size)
        val tokens = ArrayList<String>(eligible.size)
        for ((pos, pair) in eligible.withIndex()) {
            val (controlNumber, control) = pair
            val code = pos + 1
            val label = sanitizeLabel(control)
            entries.add(
                CandidateEntry(
                    code = code,
                    controlNumber = controlNumber,
                    label = label,
                    clickable = control.clickable,
                    editable = isEditable(control)
                )
            )
            tokens.add("C$code:$label")
        }

        val promptBlock = "[VDROID_CANDIDATES] ${tokens.joinToString(" | ")}"
        return CandidateCodebook(entries = entries, promptBlock = promptBlock)
    }

    fun decode(code: Int, codebook: CandidateCodebook): CandidateEntry? {
        if (code !in 1..codebook.entries.size) return null
        return codebook.entries[code - 1]
    }

    fun decodeFromText(raw: String, codebook: CandidateCodebook): CandidateEntry? {
        val match = SHORT_CODE_REGEX.matchEntire(raw.trim()) ?: return null
        val code = match.groupValues[1].toIntOrNull() ?: return null
        return decode(code, codebook)
    }

    private fun isEditable(control: NormalizedControl): Boolean =
        control.role.equals("edittext", ignoreCase = true) ||
            control.className.contains("EditText", ignoreCase = true)

    private fun isCheckable(control: NormalizedControl): Boolean =
        control.checked != null ||
            control.role.lowercase() in setOf("checkbox", "switch", "radio")

    private fun isInteractiveCandidate(control: NormalizedControl): Boolean =
        control.clickable || isEditable(control) || isCheckable(control) || control.name.isNotBlank()

    private fun sanitizeLabel(control: NormalizedControl): String {
        val cleaned = ControlNormalizer.cleanName(control.name)
            .replace('|', ' ')
            .replace(':', ' ')
            .replace(Regex("""\s+"""), " ")
            .trim()
        val fallback = cleaned.ifBlank {
            control.role.trim().ifBlank { "item" }
        }
        return if (fallback.length > MAX_LABEL_CHARS) {
            fallback.take(MAX_LABEL_CHARS)
        } else {
            fallback
        }
    }
}
