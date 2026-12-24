package app.opensky.core

enum class SystemDialogKind {
    NONE,
    ANR,
    CRASH,
    PERMISSION_WALL
}

data class SystemDialogMatch(
    val kind: SystemDialogKind,
    val recommendedControl: NormalizedControl? = null,
    val summaryZh: String = ""
)

/**
 * Pure-JVM deterministic detector for Android/HyperOS system dialogs:
 *  - ANR ("无响应" / "isn't responding"): wait once on first occurrence, close app on repeat.
 *  - App Crash ("已停止运行" / "keeps stopping"): safely dismiss so the loop can relaunch.
 *  - Runtime Permission Wall (AOSP / Google / MIUI PermissionController): never auto-allow;
 *    surfaces a clean hint/boundary for least-privilege handling.
 */
object SystemDialogDetector {
    val PERMISSION_CONTROLLER_PACKAGES = setOf(
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller",
        "com.lbe.security.miui"
    )

    private val ANR_TEXT_REGEX = Regex(
        """(无响应|没有响应|isn['’]t\s+responding|not\s+responding)""",
        RegexOption.IGNORE_CASE
    )
    private val CRASH_TEXT_REGEX = Regex(
        """(屡次停止运行|已停止运行|停止运行|keeps\s+stopping|has\s+stopped)""",
        RegexOption.IGNORE_CASE
    )
    private val WAIT_BTN_REGEX = Regex("""^(?:等待|wait)$""", RegexOption.IGNORE_CASE)
    private val CLOSE_BTN_REGEX = Regex(
        """^(?:关闭应用|关闭|强制关闭|确定|close\s*app|close|ok)$""",
        RegexOption.IGNORE_CASE
    )
    private val PERMISSION_PROMPT_REGEX = Regex(
        """(允许.*访问|授予.*权限|仅在使用中允许|始终允许|allow\s+.+\s+to\s+access|while\s+using\s+the\s+app)""",
        RegexOption.IGNORE_CASE
    )

    fun detect(
        packageName: String,
        visibleText: String,
        controls: List<NormalizedControl>,
        priorAnrWaitCount: Int = 0
    ): SystemDialogMatch {
        val pkg = packageName.trim()
        val combinedText = buildString {
            append(visibleText)
            if (controls.isNotEmpty()) {
                append(' ')
                controls.forEach { append(it.name).append(' ') }
            }
        }

        if (pkg in PERMISSION_CONTROLLER_PACKAGES ||
            (pkg == "com.miui.securitycenter" && PERMISSION_PROMPT_REGEX.containsMatchIn(combinedText))
        ) {
            return SystemDialogMatch(
                kind = SystemDialogKind.PERMISSION_WALL,
                recommendedControl = null,
                summaryZh = "检测到系统权限申请弹窗（$pkg），请按最小权限原则向用户确认或谨慎处理，禁止盲目点击“允许”。"
            )
        }

        val isSystemHost = pkg == "android" || pkg == "com.android.systemui" || pkg == "com.miui.securitycenter" || pkg.isEmpty()
        if (isSystemHost && ANR_TEXT_REGEX.containsMatchIn(combinedText)) {
            val waitBtn = controls.firstOrNull { it.enabled && WAIT_BTN_REGEX.matches(it.name.trim()) }
            val closeBtn = controls.firstOrNull { it.enabled && CLOSE_BTN_REGEX.matches(it.name.trim()) }
            val chosen = if (priorAnrWaitCount == 0 && waitBtn != null) waitBtn else closeBtn ?: waitBtn
            val label = chosen?.name ?: if (priorAnrWaitCount == 0) "等待" else "关闭应用"
            return SystemDialogMatch(
                kind = SystemDialogKind.ANR,
                recommendedControl = chosen,
                summaryZh = "检测到应用无响应（ANR）弹窗，自动点击「$label」恢复"
            )
        }

        if (isSystemHost && CRASH_TEXT_REGEX.containsMatchIn(combinedText)) {
            val closeBtn = controls.firstOrNull { it.enabled && CLOSE_BTN_REGEX.matches(it.name.trim()) }
            return SystemDialogMatch(
                kind = SystemDialogKind.CRASH,
                recommendedControl = closeBtn,
                summaryZh = "检测到应用崩溃弹窗，自动关闭以便重试"
            )
        }

        return SystemDialogMatch(SystemDialogKind.NONE)
    }
}
