package app.opensky.core

/**
 * Lightweight pure-JVM semantic diff between pre- and post-action UI snapshots.
 * Replaces vague "screen changed" logs with compact, high-signal state transitions
 * (app switch, toggle/enabled/selected flips, appeared/disappeared controls) in <= 120 chars.
 */
object UiDiff {

    fun summarize(
        beforePkg: String,
        beforeControls: List<NormalizedControl>,
        afterPkg: String,
        afterControls: List<NormalizedControl>,
        maxChars: Int = 120
    ): String {
        val parts = mutableListOf<String>()

        if (beforePkg.isNotBlank() && afterPkg.isNotBlank() && beforePkg != afterPkg) {
            val fromShort = beforePkg.substringAfterLast('.').take(12)
            val toShort = afterPkg.substringAfterLast('.').take(12)
            parts.add("pkg:$fromShort->$toShort")
        }

        val beforeByKey = linkedMapOf<String, NormalizedControl>()
        for (c in beforeControls) {
            val key = keyOf(c)
            if (key.isNotEmpty() && key !in beforeByKey) beforeByKey[key] = c
        }
        val afterByKey = linkedMapOf<String, NormalizedControl>()
        for (c in afterControls) {
            val key = keyOf(c)
            if (key.isNotEmpty() && key !in afterByKey) afterByKey[key] = c
        }

        val stateChanges = mutableListOf<String>()
        for ((k, after) in afterByKey) {
            val before = beforeByKey[k] ?: continue
            val shortName = after.name.take(14)
            if (before.checked != after.checked && after.checked != null) {
                val from = if (before.checked == true) "on" else "off"
                val to = if (after.checked) "on" else "off"
                stateChanges.add("$shortName:$from->$to")
            } else if (before.enabled != after.enabled) {
                val from = if (before.enabled) "en" else "dis"
                val to = if (after.enabled) "en" else "dis"
                stateChanges.add("$shortName:$from->$to")
            } else if (before.selected != after.selected) {
                val to = if (after.selected) "sel" else "unsel"
                stateChanges.add("$shortName:$to")
            }
            if (stateChanges.size >= 3) break
        }
        if (stateChanges.isNotEmpty()) {
            parts.add("~[${stateChanges.joinToString(",")}]")
        }

        val added = afterByKey.entries
            .filter { it.key !in beforeByKey }
            .map { it.value.name.take(14) }
            .distinct()
            .take(3)
        if (added.isNotEmpty()) {
            parts.add("+[${added.joinToString(",")}]")
        }

        val removed = beforeByKey.entries
            .filter { it.key !in afterByKey }
            .map { it.value.name.take(14) }
            .distinct()
            .take(3)
        if (removed.isNotEmpty()) {
            parts.add("-[${removed.joinToString(",")}]")
        }

        if (parts.isEmpty()) return ""
        val joined = parts.joinToString(" ")
        return if (joined.length <= maxChars) joined else joined.take(maxChars - 1) + "…"
    }

    private fun keyOf(c: NormalizedControl): String {
        val clean = c.name.trim().lowercase()
        if (clean.isEmpty() || clean == "(icon)") return ""
        return "${c.role}|$clean"
    }
}
