package app.opensky.core

/**
 * Tier-1 standard URL DeepLink router.
 *
 * v2.3.0 Policy: Undocumented third-party app private URI schemes (taobao://, xhsdiscover://,
 * imeituan://, pinduoduo://, etc.) frequently land on broken H5 wrappers, login walls, or sibling
 * promo redirects on 2025-2026 Chinese Android app builds. Those are intentionally disabled so the
 * agent uses `open_app` + native in-app search boxes directly. Only standard http(s) URLs are routed here.
 */
object DeepLinkRouter {
    data class DeepLinkSpec(
        val uri: String,
        val preferredPackage: String? = null,
        val fallbackAppName: String? = null
    )

    /**
     * Resolves safe standard deep-link directives (currently `open_url:<url>`).
     * Returns null for disabled third-party private schemes so callers fall back to native app UI.
     */
    fun resolve(actionText: String): DeepLinkSpec? {
        val idx = actionText.indexOf(':')
        if (idx <= 0) return null
        val key = actionText.substring(0, idx).trim().lowercase()
        val payload = actionText.substring(idx + 1).trim()
        if (payload.isEmpty()) return null

        return when (key) {
            "open_url" -> {
                if (payload.any { it.isWhitespace() || it.isISOControl() }) return null
                val hasDisallowedScheme = Regex("""^(?:javascript|data|file|content|intent|vbscript|tel|mailto):""", RegexOption.IGNORE_CASE).containsMatchIn(payload)
                if (hasDisallowedScheme) return null
                val url = when {
                    payload.startsWith("https://", ignoreCase = true) || payload.startsWith("http://", ignoreCase = true) -> payload
                    Regex("""^[a-zA-Z][a-zA-Z0-9+.-]*://""").containsMatchIn(payload) -> return null
                    else -> "https://$payload"
                }
                val parsed = runCatching { java.net.URI(url) }.getOrNull() ?: return null
                if (parsed.scheme?.lowercase() !in setOf("http", "https") ||
                    parsed.host.isNullOrBlank() ||
                    parsed.rawUserInfo != null
                ) return null
                DeepLinkSpec(uri = url)
            }
            else -> null
        }
    }
}
