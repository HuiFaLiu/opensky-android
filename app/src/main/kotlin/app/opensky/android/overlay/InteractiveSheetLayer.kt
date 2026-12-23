package app.opensky.android.overlay

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import app.opensky.android.StepBadgeState
import app.opensky.android.ui.OpenskyTokens
import app.opensky.core.HumanPriorityArbiter

/**
 * Layer 3 (L3) Glassmorphic Mutually-Exclusive Bottom Sheet Layer (v3.0 polished).
 *
 * - Zero stock gray Android Buttons: all actions use gradient / tinted glass pill controls.
 * - Preserves `EditText` instance & typed draft across `uiState` updates in keyboard mode.
 * - Strictly vertical 2-zone VoiceInput layout (dual-color live subtitle above, CompactVoiceWaveView below).
 * - Proper horizontal margin (`min(screenW - 24dp, 440dp)`) and bottom gesture-bar clearance.
 */
class InteractiveSheetLayer(
    private val context: Context,
    private val host: OverlayWindowHost,
    private val arbiterProvider: () -> HumanPriorityArbiter,
    private val onSubmitText: (String) -> Unit,
    private val onToggleKeyboard: (Boolean) -> Unit,
    private val onDismissSheet: () -> Unit,
    private val onClarifySubmit: (String?) -> Unit,
    private val onApprovalDecide: (Boolean) -> Unit,
    private val onUndoSpeculative: () -> Unit = {},
    private val onFollowUpVoice: () -> Unit = {}
) {
    private val dp = context.resources.displayMetrics.density
    private val waveView = CompactVoiceWaveView(context)
    private var lastRenderedSheetType: String = ""
    private var lastSpeculativeLabel: String? = null
    private var keyboardEditText: EditText? = null
    private var voiceSubtitleView: TextView? = null
    private var voiceBadgeView: TextView? = null

    private val rootContainer = object : LinearLayout(context) {
        override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
            if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
                arbiterProvider().onOwnOverlayTouchDown(ev.downTime)
            }
            return super.dispatchTouchEvent(ev)
        }
    }.apply {
        orientation = LinearLayout.VERTICAL
        elevation = 14f * dp
        setPadding((16 * dp).toInt(), (14 * dp).toInt(), (16 * dp).toInt(), (14 * dp).toInt())
        background = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(0xF5192B52.toInt(), 0xFA0C152B.toInt())
        ).apply {
            cornerRadius = 24f * dp
            setStroke((1 * dp).toInt().coerceAtLeast(1), 0x4D66D7FF)
        }
    }

    fun updateAmplitude(normAmp: Float) {
        waveView.setLiveAmplitude(normAmp)
    }

    fun render(sheet: SheetContent) {
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            android.os.Handler(android.os.Looper.getMainLooper()).post { render(sheet) }
            return
        }
        if (sheet is SheetContent.None) {
            keyboardEditText?.let { edit ->
                val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.hideSoftInputFromWindow(edit.windowToken, 0)
            }
            waveView.stopWave()
            lastRenderedSheetType = ""
            keyboardEditText = null
            voiceSubtitleView = null
            voiceBadgeView = null
            host.removeLayer(OverlayWindowHost.Layer.L3_SHEET)
            return
        }

        // Fast incremental updates so keyboard drafts and voice waveforms never flicker or reset
        if (sheet is SheetContent.VoiceInput && sheet.keyboardMode && lastRenderedSheetType == "VOICE_KB" && keyboardEditText != null) {
            return
        }
        if (sheet is SheetContent.VoiceInput && !sheet.keyboardMode && lastRenderedSheetType == "VOICE_MIC" &&
            voiceSubtitleView != null && sheet.speculativeLabel == lastSpeculativeLabel
        ) {
            voiceSubtitleView?.text = buildDualColorSubtitle(sheet.stableText, sheet.tentativeText)
            voiceBadgeView?.text = sheet.transportBadge.ifBlank { "WSS" }
            return
        }
        if (sheet is SheetContent.VoiceInput) {
            lastSpeculativeLabel = sheet.speculativeLabel
        } else {
            lastSpeculativeLabel = null
        }

        rootContainer.removeAllViews()
        var needsKeyboardFocus = false

        when (sheet) {
            is SheetContent.VoiceInput -> {
                needsKeyboardFocus = sheet.keyboardMode
                lastRenderedSheetType = if (sheet.keyboardMode) "VOICE_KB" else "VOICE_MIC"
                if (!sheet.keyboardMode) waveView.startWave() else waveView.stopWave()
                renderVoiceInputSheet(sheet)
            }
            is SheetContent.Clarify -> {
                lastRenderedSheetType = "CLARIFY"
                waveView.stopWave()
                renderClarifySheet(sheet)
            }
            is SheetContent.Approval -> {
                lastRenderedSheetType = "APPROVAL"
                waveView.stopWave()
                renderApprovalSheet(sheet)
            }
            is SheetContent.TimelineDrawer -> {
                lastRenderedSheetType = "TIMELINE"
                waveView.stopWave()
                renderTimelineSheet(sheet)
            }
            is SheetContent.CompletionToast -> {
                lastRenderedSheetType = "COMPLETE"
                waveView.stopWave()
                renderCompletionSheet(sheet)
            }
            SheetContent.None -> Unit
        }

        val flags = if (needsKeyboardFocus) {
            // CRITICAL: Omit FLAG_LAYOUT_IN_SCREEN when IME is open so WindowManager shifts
            // the overlay cleanly ABOVE the soft keyboard instead of pinning it behind the IME!
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
        } else {
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
        }

        val screenW = context.resources.displayMetrics.widthPixels.coerceAtLeast((320 * dp).toInt())
        val sheetW = minOf(screenW - (24 * dp).toInt(), (440 * dp).toInt())
        val navBarH = getNavBarHeightPx()
        val lp = WindowManager.LayoutParams(
            sheetW,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            flags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = if (needsKeyboardFocus) (10 * dp).toInt() else navBarH + (14 * dp).toInt()
            if (needsKeyboardFocus) {
                softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                    WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE
            }
        }
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            if (needsKeyboardFocus) {
                rootContainer.setOnApplyWindowInsetsListener { v, insets ->
                    val imeBottom = insets.getInsets(android.view.WindowInsets.Type.ime()).bottom
                    val basePad = (14 * dp).toInt()
                    val extra = if (imeBottom > 0) (8 * dp).toInt() else 0
                    v.setPadding((16 * dp).toInt(), basePad, (16 * dp).toInt(), basePad + extra)
                    insets
                }
            } else {
                rootContainer.setOnApplyWindowInsetsListener(null)
                val basePad = (14 * dp).toInt()
                rootContainer.setPadding((16 * dp).toInt(), basePad, (16 * dp).toInt(), basePad)
            }
        }
        host.attachOrUpdate(OverlayWindowHost.Layer.L3_SHEET, rootContainer, lp, preferA11yOverlay = false)

        if (needsKeyboardFocus) {
            val edit = keyboardEditText
            edit?.post {
                if (lastRenderedSheetType == "VOICE_KB" && keyboardEditText === edit && edit.isAttachedToWindow) {
                    edit.requestFocus()
                    val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                    imm?.showSoftInput(edit, InputMethodManager.SHOW_IMPLICIT)
                }
            }
        }
    }

    private fun renderVoiceInputSheet(sheet: SheetContent.VoiceInput) {
        if (!sheet.speculativeLabel.isNullOrBlank()) {
            val undoPill = makeChip("⚡ 已预启动 ${sheet.speculativeLabel} · 撤销", OpenskyTokens.INT_ICE, 0x2966D7FF) {
                onUndoSpeculative()
            }
            rootContainer.addView(undoPill, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (8 * dp).toInt() })
        }

        if (sheet.keyboardMode) {
            val inputRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding((10 * dp).toInt(), (6 * dp).toInt(), (6 * dp).toInt(), (6 * dp).toInt())
                background = GradientDrawable().apply {
                    cornerRadius = 18f * dp
                    setColor(OpenskyTokens.INT_WELL)
                    setStroke((1 * dp).toInt().coerceAtLeast(1), 0x33FFFFFF)
                }
            }
            val edit = EditText(context).apply {
                hint = "输入给浮光的指令，例如「打开设置」"
                setTextColor(Color.WHITE)
                setHintTextColor(OpenskyTokens.INT_TEXT_HINT)
                textSize = 14.5f
                background = null
                setPadding((4 * dp).toInt(), (6 * dp).toInt(), (8 * dp).toInt(), (6 * dp).toInt())
                imeOptions = EditorInfo.IME_ACTION_SEND
                setSingleLine(true)
                setOnEditorActionListener { v, actionId, _ ->
                    if (actionId == EditorInfo.IME_ACTION_SEND) {
                        val txt = v.text?.toString()?.trim().orEmpty()
                        if (txt.isNotEmpty()) {
                            v.setText("")
                            onSubmitText(txt)
                        }
                        true
                    } else false
                }
            }
            keyboardEditText = edit

            val sendBtn = TextView(context).apply {
                text = "↑"
                setTextColor(Color.WHITE)
                textSize = 16f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                background = GradientDrawable(
                    GradientDrawable.Orientation.TL_BR,
                    intArrayOf(OpenskyTokens.INT_SKY, OpenskyTokens.INT_ACCENT)
                ).apply { cornerRadius = 99f * dp }
                setOnClickListener {
                    val txt = edit.text?.toString()?.trim().orEmpty()
                    if (txt.isNotEmpty()) {
                        edit.setText("")
                        onSubmitText(txt)
                    }
                }
            }
            inputRow.addView(edit, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            inputRow.addView(sendBtn, LinearLayout.LayoutParams((36 * dp).toInt(), (36 * dp).toInt()))
            rootContainer.addView(inputRow, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ))

            val footer = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, (10 * dp).toInt(), 0, 0)
            }
            val micSwitch = makeChip("🎙 切语音", OpenskyTokens.INT_ICE, 0x2266D7FF) { onToggleKeyboard(false) }
            val spacer = View(context)
            val closeBtn = makeChip("收起", OpenskyTokens.INT_TEXT_SECONDARY, 0x1AFFFFFF) { onDismissSheet() }
            footer.addView(micSwitch)
            footer.addView(spacer, LinearLayout.LayoutParams(0, 1, 1f))
            footer.addView(closeBtn)
            rootContainer.addView(footer)
        } else {
            val subtitleTv = TextView(context).apply {
                textSize = 15.5f
                setLineSpacing(3f * dp, 1f)
                maxLines = 3
                text = buildDualColorSubtitle(sheet.stableText, sheet.tentativeText)
            }
            voiceSubtitleView = subtitleTv
            val scroller = ScrollView(context).apply {
                addView(subtitleTv)
            }
            rootContainer.addView(
                scroller,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (64 * dp).toInt())
            )

            // Zone B (Bottom): [⌨] + CompactVoiceWaveView + latency badge pill + [✕]
            val bottomRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, (10 * dp).toInt(), 0, 0)
            }
            val kbBtn = makeIconPill("⌨", Color.WHITE, 0x24FFFFFF) { onToggleKeyboard(true) }
            val badgeTv = TextView(context).apply {
                text = sheet.transportBadge.ifBlank { "WSS" }
                textSize = 11f
                setTextColor(OpenskyTokens.INT_ICE)
                setPadding((8 * dp).toInt(), (3 * dp).toInt(), (8 * dp).toInt(), (3 * dp).toInt())
                background = GradientDrawable().apply {
                    cornerRadius = 99f * dp
                    setColor(0x2266D7FF)
                }
            }
            voiceBadgeView = badgeTv
            val closeBtn = makeIconPill("✕", OpenskyTokens.INT_STOP, 0x29FF8D85) { onDismissSheet() }

            (waveView.parent as? LinearLayout)?.removeView(waveView)
            bottomRow.addView(kbBtn, LinearLayout.LayoutParams((36 * dp).toInt(), (34 * dp).toInt()))
            bottomRow.addView(waveView, LinearLayout.LayoutParams(0, (32 * dp).toInt(), 1f).apply {
                marginStart = (8 * dp).toInt()
                marginEnd = (8 * dp).toInt()
            })
            bottomRow.addView(badgeTv)
            bottomRow.addView(closeBtn, LinearLayout.LayoutParams((36 * dp).toInt(), (34 * dp).toInt()).apply {
                marginStart = (8 * dp).toInt()
            })
            rootContainer.addView(bottomRow)
        }
    }

    private fun renderClarifySheet(sheet: SheetContent.Clarify) {
        val badge = makeBadge("需要补充 · 可直接说话回复", OpenskyTokens.INT_WARN, 0x29FFC861)
        val q = TextView(context).apply {
            text = sheet.question
            setTextColor(Color.WHITE)
            textSize = 15f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(0, (10 * dp).toInt(), 0, (12 * dp).toInt())
        }
        rootContainer.addView(badge)
        rootContainer.addView(q)
        sheet.options.take(4).forEachIndexed { idx, opt ->
            val pill = makeActionPill(
                text = opt,
                primary = idx == 0,
                danger = false
            ) { onClarifySubmit(opt) }
            rootContainer.addView(pill, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (42 * dp).toInt()
            ).apply { bottomMargin = (8 * dp).toInt() })
        }
        val cancelPill = makeActionPill("取消任务", primary = false, danger = false) { onClarifySubmit(null) }
        rootContainer.addView(cancelPill, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            (40 * dp).toInt()
        ))
    }

    private fun renderApprovalSheet(sheet: SheetContent.Approval) {
        val warnText = if (sheet.requireManualTap) "高危操作 · 强制手动点击确认" else "敏感操作确认 · 可语音说取消"
        val badge = makeBadge(warnText, OpenskyTokens.INT_STOP, 0x2EFF8D85)
        val titleTv = TextView(context).apply {
            text = sheet.title
            setTextColor(Color.WHITE)
            textSize = 15.5f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, (10 * dp).toInt(), 0, (4 * dp).toInt())
        }
        val detailTv = TextView(context).apply {
            text = sheet.detail
            setTextColor(OpenskyTokens.INT_TEXT_SECONDARY)
            textSize = 13.5f
            setPadding(0, 0, 0, (14 * dp).toInt())
        }
        val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        val deny = makeActionPill("拒绝", primary = false, danger = false) { onApprovalDecide(false) }
        val allow = makeActionPill("确认执行", primary = true, danger = sheet.requireManualTap) { onApprovalDecide(true) }
        row.addView(deny, LinearLayout.LayoutParams(0, (42 * dp).toInt(), 1f).apply { marginEnd = (10 * dp).toInt() })
        row.addView(allow, LinearLayout.LayoutParams(0, (42 * dp).toInt(), 1f))
        rootContainer.addView(badge)
        rootContainer.addView(titleTv)
        rootContainer.addView(detailTv)
        rootContainer.addView(row)
    }

    private fun renderTimelineSheet(sheet: SheetContent.TimelineDrawer) {
        val header = makeBadge("执行进度 ${sheet.currentStep}/${sheet.totalSteps}", OpenskyTokens.INT_ICE, 0x2666D7FF)
        rootContainer.addView(header)
        sheet.steps.takeLast(5).forEach { pill ->
            val prefix = when (pill.state) {
                StepBadgeState.DONE -> "✓"
                StepBadgeState.RUNNING -> "◌"
                StepBadgeState.BLOCKED -> "⏸"
                StepBadgeState.ERROR -> "!"
            }
            val color = when (pill.state) {
                StepBadgeState.DONE -> OpenskyTokens.INT_OK
                StepBadgeState.RUNNING -> OpenskyTokens.INT_ICE
                StepBadgeState.BLOCKED -> OpenskyTokens.INT_WARN
                StepBadgeState.ERROR -> OpenskyTokens.INT_STOP
            }
            val tv = TextView(context).apply {
                text = "$prefix  ${pill.label}"
                setTextColor(color)
                textSize = 13.5f
                setPadding(0, (6 * dp).toInt(), 0, 0)
            }
            rootContainer.addView(tv)
        }
    }

    private fun renderCompletionSheet(sheet: SheetContent.CompletionToast) {
        val card = sheet.card
        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val accent = if (card.isError) OpenskyTokens.INT_STOP else OpenskyTokens.INT_OK
        val badgeBg = if (card.isError) 0x29FF8D85 else 0x264FE0B0
        val titleTv = TextView(context).apply {
            text = card.title
            setTextColor(Color.WHITE)
            textSize = 15.5f
            typeface = Typeface.DEFAULT_BOLD
        }
        val latencySuffix = card.latencyMs?.takeIf { it > 0 }?.let { " · ${"%.1f".format(it / 1000f)}s" }.orEmpty()
        val routePill = makeBadge(
            card.routeBadge + latencySuffix,
            accent,
            badgeBg
        )
        topRow.addView(titleTv, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        topRow.addView(routePill)
        rootContainer.addView(topRow)

        if (card.traces.isNotEmpty()) {
            val hScroll = HorizontalScrollView(context).apply {
                isHorizontalScrollBarEnabled = false
                setPadding(0, (8 * dp).toInt(), 0, (4 * dp).toInt())
            }
            val traceRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            card.traces.takeLast(5).forEach { pill ->
                val isErr = pill.state == StepBadgeState.ERROR
                val c = if (isErr) OpenskyTokens.INT_STOP else OpenskyTokens.INT_ICE
                val bg = if (isErr) 0x26FF8D85 else 0x1F66D7FF
                val prefix = if (isErr) "✕ " else "✓ "
                val chip = makeChip("$prefix${pill.label.take(16)}", c, bg) {}
                traceRow.addView(chip, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = (6 * dp).toInt() })
            }
            hScroll.addView(traceRow)
            rootContainer.addView(hScroll)
        }

        val bodyTv = TextView(context).apply {
            text = card.body
            setTextColor(OpenskyTokens.INT_TEXT_SECONDARY)
            textSize = 14f
            setLineSpacing(2.5f * dp, 1f)
            setPadding(0, (8 * dp).toInt(), 0, (12 * dp).toInt())
        }
        rootContainer.addView(bodyTv)

        val btnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        val followUp = makeChip("🎙 追问", OpenskyTokens.INT_ICE, 0x2466D7FF) { onFollowUpVoice() }
        val dismiss = makeChip("收起", Color.WHITE, 0x24FFFFFF) { onDismissSheet() }
        btnRow.addView(followUp, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { marginEnd = (8 * dp).toInt() })
        btnRow.addView(dismiss)
        rootContainer.addView(btnRow)
    }

    private fun makeBadge(text: String, textColor: Int, bgColor: Int): TextView = TextView(context).apply {
        this.text = text
        setTextColor(textColor)
        textSize = 11.5f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setPadding((9 * dp).toInt(), (3.5f * dp).toInt(), (9 * dp).toInt(), (3.5f * dp).toInt())
        background = GradientDrawable().apply {
            cornerRadius = 99f * dp
            setColor(bgColor)
        }
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
    }

    private fun makeChip(text: String, textColor: Int, bgColor: Int, onClick: () -> Unit): TextView = TextView(context).apply {
        this.text = text
        setTextColor(textColor)
        textSize = 12.5f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setPadding((12 * dp).toInt(), (6 * dp).toInt(), (12 * dp).toInt(), (6 * dp).toInt())
        background = GradientDrawable().apply {
            cornerRadius = 99f * dp
            setColor(bgColor)
            setStroke((1 * dp).toInt().coerceAtLeast(1), 0x29FFFFFF)
        }
        setOnClickListener { onClick() }
    }

    private fun makeIconPill(symbol: String, textColor: Int, bgColor: Int, onClick: () -> Unit): TextView = TextView(context).apply {
        text = symbol
        setTextColor(textColor)
        textSize = 15f
        gravity = Gravity.CENTER
        background = GradientDrawable().apply {
            cornerRadius = 99f * dp
            setColor(bgColor)
        }
        setOnClickListener { onClick() }
    }

    private fun makeActionPill(text: String, primary: Boolean, danger: Boolean, onClick: () -> Unit): TextView = TextView(context).apply {
        this.text = text
        setTextColor(Color.WHITE)
        textSize = 14f
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        gravity = Gravity.CENTER
        background = when {
            danger -> GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(0xFFE11D48.toInt(), 0xFFFB7185.toInt())
            ).apply { cornerRadius = 14f * dp }
            primary -> GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(OpenskyTokens.INT_SKY, OpenskyTokens.INT_ACCENT)
            ).apply { cornerRadius = 14f * dp }
            else -> GradientDrawable().apply {
                cornerRadius = 14f * dp
                setColor(0x22FFFFFF)
                setStroke((1 * dp).toInt().coerceAtLeast(1), 0x33FFFFFF)
            }
        }
        setOnClickListener { onClick() }
    }

    private fun getNavBarHeightPx(): Int {
        val resId = context.resources.getIdentifier("navigation_bar_height", "dimen", "android")
        return if (resId > 0) context.resources.getDimensionPixelSize(resId) else (28 * dp).toInt()
    }

    companion object {
        fun splitStableAndTentative(previous: String, current: String): Pair<String, String> {
            val prev = previous.trim()
            val cur = current.trim()
            if (prev.isEmpty() || cur.isEmpty()) return "" to cur
            var common = 0
            val maxLen = minOf(prev.length, cur.length)
            while (common < maxLen && prev[common] == cur[common]) common++
            return cur.substring(0, common) to cur.substring(common)
        }

        fun buildDualColorSubtitle(stableText: String, tentativeText: String): SpannableStringBuilder {
            val sb = SpannableStringBuilder()
            if (stableText.isNotEmpty()) {
                val start = sb.length
                sb.append(stableText)
                sb.setSpan(ForegroundColorSpan(Color.WHITE), start, sb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            if (tentativeText.isNotEmpty()) {
                val start = sb.length
                sb.append(tentativeText)
                sb.setSpan(ForegroundColorSpan(Color.parseColor("#B866D7FF")), start, sb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            if (sb.isEmpty()) {
                sb.append("正在聆听，请直接说出指令…")
                sb.setSpan(ForegroundColorSpan(Color.parseColor("#B866D7FF")), 0, sb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            return sb
        }
    }
}
