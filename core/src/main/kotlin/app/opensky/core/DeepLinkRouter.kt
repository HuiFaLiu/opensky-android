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
                val url = if (payload.startsWith("http://") || payload.startsWith("https://")) payload else "https://$payload"
                DeepLinkSpec(uri = url)
            }
            else -> null
        }
    }
}
