package app.opensky.core

enum class IntentActionKind {
    VIEW,
    DIAL,
    SENDTO,
    SETTINGS
}

/**
 * Tier-1 standard URL DeepLink router & Tier-0 Safe Intent expansion.
 *
 * v2.3.0 Policy: Undocumented third-party app private URI schemes (taobao://, xhsdiscover://,
 * imeituan://, pinduoduo://, etc.) frequently land on broken H5 wrappers, login walls, or sibling
 * promo redirects on 2025-2026 Chinese Android app builds. Those are intentionally disabled so the
 * agent uses `open_app` + native in-app search boxes directly. Only standard http(s) URLs are routed
 * by [resolve], and only explicit allowlisted safe Android intents are routed by [resolveSafeIntent].
 */
object DeepLinkRouter {
    data class DeepLinkSpec(
        val uri: String,
        val preferredPackage: String? = null,
        val fallbackAppName: String? = null,
        val actionKind: IntentActionKind = IntentActionKind.VIEW,
        val settingsAction: String? = null
    )

    private val dangerousSchemeRegex = Regex(
        """^(?:javascript|data|file|content|intent|vbscript):""",
        RegexOption.IGNORE_CASE
    )
    private val phoneRegex = Regex("""^\+?[0-9]+$""")
    private val simpleEmailRegex = Regex("""^[^@\s<>]+@[^@\s<>]+\.[^@\s<>]+$""")
    private val cnDialRegex = Regex("""^(?:拨打|打电话给)\s*(\+?[0-9\s\-]+)$""")
    private val cnAmapNavRegex = Regex("""^(?:用)?(?:高德地图|高德|amap)\s*导航去\s*(.+)$""", RegexOption.IGNORE_CASE)
    private val cnNavRegex = Regex("""^导航去\s*(.+)$""")

    private val settingsActionMap = mapOf(
        "wifi" to "android.settings.WIFI_SETTINGS",
        "bluetooth" to "android.settings.BLUETOOTH_SETTINGS",
        "display" to "android.settings.DISPLAY_SETTINGS",
        "sound" to "android.settings.SOUND_SETTINGS",
        "location" to "android.settings.LOCATION_SOURCE_SETTINGS",
        "main" to "android.settings.SETTINGS"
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

    /**
     * Resolves safe Tier-0 Android intents (dialer, SMS, email, maps/navigation, system settings,
     * and safe `open_url:<url>` directives). Always rejects dangerous schemes and returns null for
     * ambiguous or unsupported inputs so the agent falls back to UI automation.
     */
    fun resolveSafeIntent(rawInput: String): DeepLinkSpec? {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) return null
        if (dangerousSchemeRegex.containsMatchIn(trimmed)) return null

        // Explicit colon directives
        val idx = trimmed.indexOf(':')
        if (idx > 0) {
            val key = trimmed.substring(0, idx).trim().lowercase()
            val payload = trimmed.substring(idx + 1).trim()
            if (payload.isNotEmpty() && dangerousSchemeRegex.containsMatchIn(payload)) return null

            when (key) {
                "open_url" -> return resolve(trimmed)
                "dial" -> return buildDialSpec(payload)
                "sms", "smsto" -> return buildSmsSpec(payload)
                "mailto" -> return buildMailtoSpec(payload)
                "geo", "nav" -> {
                    val hasAmap = payload.contains("高德") || payload.contains("amap", ignoreCase = true)
                    val dest = payload
                        .replace(Regex("""^(?:高德地图|高德|amap)\s*""", RegexOption.IGNORE_CASE), "")
                        .trim()
                    return buildGeoSpec(dest, preferAmap = hasAmap)
                }
                "settings" -> {
                    val action = settingsActionMap[payload.lowercase()] ?: return null
                    return DeepLinkSpec(
                        uri = "",
                        actionKind = IntentActionKind.SETTINGS,
                        settingsAction = action
                    )
                }
            }
        }

        // Natural-language triggers (Chinese/English)
        cnDialRegex.matchEntire(trimmed)?.let { match ->
            return buildDialSpec(match.groupValues[1])
        }

        cnAmapNavRegex.matchEntire(trimmed)?.let { match ->
            return buildGeoSpec(match.groupValues[1], preferAmap = true)
        }

        cnNavRegex.matchEntire(trimmed)?.let { match ->
            val dest = match.groupValues[1].trim()
            val hasAmap = dest.contains("高德") || dest.contains("amap", ignoreCase = true)
            return buildGeoSpec(dest, preferAmap = hasAmap)
        }

        val normalized = trimmed.replace(" ", "").lowercase()
        return when (normalized) {
            "打开wi-fi设置", "打开wifi设置" -> settingsSpec("wifi")
            "打开蓝牙设置" -> settingsSpec("bluetooth")
            "打开定位设置" -> settingsSpec("location")
            "打开声音设置" -> settingsSpec("sound")
            "打开显示设置" -> settingsSpec("display")
            else -> null
        }
    }

    /**
     * Validates that the resolved foreground package matches [spec.preferredPackage] when specified,
     * or is simply non-blank when no preferred package is required.
     */
    fun validateLandingPackage(spec: DeepLinkSpec, landedPackage: String?): Boolean {
        if (spec.preferredPackage.isNullOrBlank()) return !landedPackage.isNullOrBlank()
        return landedPackage.equals(spec.preferredPackage, ignoreCase = true)
    }

    private fun buildDialSpec(rawPhone: String): DeepLinkSpec? {
        val digits = rawPhone.replace(Regex("""[\s\-]"""), "")
        if (digits.isEmpty() || !phoneRegex.matches(digits)) return null
        return DeepLinkSpec(uri = "tel:$digits", actionKind = IntentActionKind.DIAL)
    }

    private fun buildSmsSpec(rawPhone: String): DeepLinkSpec? {
        val digits = rawPhone.replace(Regex("""[\s\-]"""), "")
        if (digits.isEmpty() || !phoneRegex.matches(digits)) return null
        return DeepLinkSpec(uri = "smsto:$digits", actionKind = IntentActionKind.SENDTO)
    }

    private fun buildMailtoSpec(rawAddr: String): DeepLinkSpec? {
        val addr = rawAddr.trim()
        if (addr.isEmpty() || addr.any { it.isWhitespace() || it.isISOControl() }) return null
        if (!simpleEmailRegex.matches(addr)) return null
        return DeepLinkSpec(uri = "mailto:$addr", actionKind = IntentActionKind.SENDTO)
    }

    private fun buildGeoSpec(rawDest: String, preferAmap: Boolean): DeepLinkSpec? {
        val dest = rawDest.trim()
        if (dest.isEmpty() || dangerousSchemeRegex.containsMatchIn(dest)) return null
        val encoded = java.net.URLEncoder.encode(dest, "UTF-8")
        return if (preferAmap) {
            DeepLinkSpec(
                uri = "geo:0,0?q=$encoded",
                preferredPackage = "com.autonavi.minimap",
                fallbackAppName = "高德地图",
                actionKind = IntentActionKind.VIEW
            )
        } else {
            DeepLinkSpec(
                uri = "geo:0,0?q=$encoded",
                actionKind = IntentActionKind.VIEW
            )
        }
    }

    private fun settingsSpec(key: String): DeepLinkSpec? {
        val action = settingsActionMap[key] ?: return null
        return DeepLinkSpec(
            uri = "",
            actionKind = IntentActionKind.SETTINGS,
            settingsAction = action
        )
    }
}
