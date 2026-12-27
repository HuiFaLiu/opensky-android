package app.opensky.android.overlay

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.PathInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.core.widget.ImageViewCompat
import app.opensky.android.R
import app.opensky.android.StepBadgeState
import app.opensky.android.ui.OpenskyTokens
import app.opensky.android.ui.OverlayPalette
import app.opensky.core.HumanPriorityArbiter
import java.util.concurrent.atomic.AtomicInteger

/**
 * Layer 3 (L3) Minimalist Adaptive Mutually-Exclusive Bottom Sheet Layer (v3.6.0).
 *
 * - Unified zero-layout-jump Voice/Keyboard capsule: fixed 64dp `contentSlot` smoothly crossfades
 *   rolling dual-color captions and the keyboard `EditText` while keeping `controlBar` pixel-stable.
 * - 100% crisp VectorDrawable `ImageView` icons (zero emoji glyphs).
 * - Adaptive Light/Dark `OverlayPalette` matching system theme.
 * - Hardened HyperOS / MIUI IME focus, Back-key handling, WindowInsets clearance, and teardown safety.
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
    private val onFollowUpVoice: () -> Unit = {},
    private val onToggleCompletionExpand: () -> Unit = {}
) {
    private val dp = context.resources.displayMetrics.density
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lifecycleEpoch = AtomicInteger(0)
    private val easeOut = PathInterpolator(0.22f, 1f, 0.36f, 1f)

    private val waveView = CompactVoiceWaveView(context)
    private var currentPalette: OverlayPalette = OpenskyTokens.resolveOverlayPalette(context)
    private var lastRenderedSheetType: String = ""
    private var toastDismissRunnable: Runnable? = null
    private var pendingImeRunnable: Runnable? = null
    private var voiceAnimEpoch: Int = 0

    private fun cancelToastAutoDismiss() {
        toastDismissRunnable?.let { mainHandler.removeCallbacks(it) }
        toastDismissRunnable = null
    }

    private fun cancelPendingIme() {
        pendingImeRunnable?.let {
            mainHandler.removeCallbacks(it)
            keyboardEditText?.removeCallbacks(it)
        }
        pendingImeRunnable = null
    }

    private class MaxHeightScrollView(context: Context, private val maxHeightPx: Int) : ScrollView(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val capped = MeasureSpec.makeMeasureSpec(maxHeightPx, MeasureSpec.AT_MOST)
            super.onMeasure(widthMeasureSpec, capped)
        }
    }

    private data class WindowGeometry(
        val width: Int,
        val height: Int,
        val insetLeft: Int,
        val insetRight: Int,
        val insetBottom: Int
    ) {
        val isLandscape: Boolean get() = width > height
    }

    private fun currentWindowGeometry(): WindowGeometry {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && wm != null) {
            val metrics = runCatching { wm.currentWindowMetrics }.getOrNull()
            if (metrics != null) {
                val b = metrics.bounds
                val ins = metrics.windowInsets.getInsetsIgnoringVisibility(
                    android.view.WindowInsets.Type.navigationBars() or android.view.WindowInsets.Type.displayCutout()
                )
                return WindowGeometry(
                    width = b.width().coerceAtLeast((320 * dp).toInt()),
                    height = b.height().coerceAtLeast((320 * dp).toInt()),
                    insetLeft = ins.left,
                    insetRight = ins.right,
                    insetBottom = ins.bottom
                )
            }
        }
        val dm = context.resources.displayMetrics
        return WindowGeometry(
            width = dm.widthPixels.coerceAtLeast((320 * dp).toInt()),
            height = dm.heightPixels.coerceAtLeast((320 * dp).toInt()),
            insetLeft = 0,
            insetRight = 0,
            insetBottom = getNavBarHeightPx()
        )
    }
    private var lastKeyboardMode: Boolean = false
    private var lastSpeculativeLabel: String? = null
    private var isKeyboardFocusActive: Boolean = false

    // Persistent unified Voice/Keyboard capsule views (zero layout jump on mode toggle)
    private var voiceCapsuleRoot: LinearLayout? = null
    private var speculativeSlot: FrameLayout? = null
    private var voiceScroller: ScrollView? = null
    private var voiceSubtitleView: TextView? = null
    private var keyboardInputRow: LinearLayout? = null
    private var keyboardEditText: EditText? = null
    private var modeToggleBtn: ImageView? = null
    private var voiceBadgeView: TextView? = null
    private var closeIconBtn: ImageView? = null
    private var sendIconBtn: ImageView? = null

    private val rootBgDrawable = GradientDrawable(
        GradientDrawable.Orientation.TOP_BOTTOM,
        intArrayOf(currentPalette.sheetBgTop, currentPalette.sheetBgBottom)
    ).apply {
        cornerRadius = 24f * dp
        setStroke((0.5f * dp).toInt().coerceAtLeast(1), currentPalette.sheetStroke)
    }

    private val rootContainer = object : LinearLayout(context) {
        override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
            if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
                arbiterProvider().onOwnOverlayTouchDown(ev.downTime)
            }
            return super.dispatchTouchEvent(ev)
        }

        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
            if (isKeyboardFocusActive && event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                onDismissSheet()
                return true
            }
            return super.dispatchKeyEvent(event)
        }

        override fun onDetachedFromWindow() {
            cancelToastAutoDismiss()
            cancelPendingIme()
            cancelVoiceAnimations()
            animate().cancel()
            alpha = 1f
            translationY = 0f
            waveView.stopWave()
            super.onDetachedFromWindow()
        }
    }.apply {
        orientation = LinearLayout.VERTICAL
        elevation = 14f * dp
        setPadding((16 * dp).toInt(), (14 * dp).toInt(), (16 * dp).toInt(), (14 * dp).toInt())
        background = rootBgDrawable
    }

    fun updateAmplitude(normAmp: Float) {
        waveView.setLiveAmplitude(normAmp)
    }

    private fun cancelVoiceAnimations() {
        voiceAnimEpoch++
        voiceScroller?.animate()?.cancel()
        keyboardInputRow?.animate()?.cancel()
        waveView.animate().cancel()
        speculativeSlot?.animate()?.cancel()
    }

    private fun hideImeSafely(edit: EditText?) {
        if (edit == null) return
        edit.clearFocus()
        val token = edit.windowToken ?: return
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(token, 0)
    }

    private fun clearVoiceCapsuleRefs() {
        cancelPendingIme()
        cancelVoiceAnimations()
        voiceCapsuleRoot = null
        speculativeSlot = null
        voiceScroller = null
        voiceSubtitleView = null
        keyboardInputRow = null
        keyboardEditText = null
        modeToggleBtn = null
        voiceBadgeView = null
        closeIconBtn = null
        sendIconBtn = null
        lastKeyboardMode = false
        lastSpeculativeLabel = null
    }

    private fun applyRootPalette(p: OverlayPalette) {
        currentPalette = p
        rootBgDrawable.colors = intArrayOf(p.sheetBgTop, p.sheetBgBottom)
        rootBgDrawable.setStroke((0.5f * dp).toInt().coerceAtLeast(1), p.sheetStroke)
    }

    fun render(
        sheet: SheetContent,
        config: android.content.res.Configuration = context.resources.configuration
    ) {
        val epoch = lifecycleEpoch.get()
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post {
                if (epoch == lifecycleEpoch.get()) render(sheet, config)
            }
            return
        }

        if (sheet is SheetContent.None) {
            lifecycleEpoch.incrementAndGet()
            cancelToastAutoDismiss()
            cancelPendingIme()
            rootContainer.animate().cancel()
            rootContainer.setOnTouchListener(null)
            rootContainer.setOnClickListener(null)
            rootContainer.isClickable = false
            hideImeSafely(keyboardEditText)
            isKeyboardFocusActive = false
            waveView.stopWave()
            lastRenderedSheetType = ""
            rootContainer.minimumHeight = 0
            clearVoiceCapsuleRefs()
            host.removeLayer(OverlayWindowHost.Layer.L3_SHEET)
            return
        }

        val wasAttached = host.isAttached(OverlayWindowHost.Layer.L3_SHEET)
        val p = OpenskyTokens.resolveOverlayPalette(context, config)
        val paletteChanged = p.isDark != currentPalette.isDark
        applyRootPalette(p)
        waveView.applyTheme(p.isDark)

        // Guard against stale cache if host tore down L3 externally (e.g. security barrier)
        if (!host.isAttached(OverlayWindowHost.Layer.L3_SHEET) || paletteChanged) {
            lastRenderedSheetType = ""
            clearVoiceCapsuleRefs()
        }

        // Fast incremental path for unified Voice/Keyboard capsule (zero view-tree rebuild & zero jump)
        if (sheet is SheetContent.VoiceInput && lastRenderedSheetType == "VOICE_UNIFIED" && voiceCapsuleRoot != null) {
            val modeChanged = sheet.keyboardMode != lastKeyboardMode
            updateUnifiedVoiceCapsule(sheet, p, animateModeToggle = modeChanged)
            if (modeChanged) {
                isKeyboardFocusActive = sheet.keyboardMode
                updateWindowParamsAndIme(needsKeyboardFocus = sheet.keyboardMode)
            }
            return
        }

        rootContainer.setOnTouchListener(null)
        rootContainer.setOnClickListener(null)
        rootContainer.isClickable = false
        rootContainer.removeAllViews()
        clearVoiceCapsuleRefs()
        var needsKeyboardFocus = false

        when (sheet) {
            is SheetContent.VoiceInput -> {
                needsKeyboardFocus = sheet.keyboardMode
                lastRenderedSheetType = "VOICE_UNIFIED"
                val geom = currentWindowGeometry()
                rootContainer.minimumHeight = if (geom.isLandscape) 0 else (136 * dp).toInt()
                buildUnifiedVoiceCapsule(sheet, p, geom.isLandscape)
            }
            is SheetContent.Clarify -> {
                lastRenderedSheetType = "CLARIFY"
                rootContainer.minimumHeight = 0
                waveView.stopWave()
                renderClarifySheet(sheet, p)
            }
            is SheetContent.Approval -> {
                lastRenderedSheetType = "APPROVAL"
                rootContainer.minimumHeight = 0
                waveView.stopWave()
                renderApprovalSheet(sheet, p)
            }
            is SheetContent.TimelineDrawer -> {
                lastRenderedSheetType = "TIMELINE"
                rootContainer.minimumHeight = 0
                waveView.stopWave()
                renderTimelineSheet(sheet, p)
            }
            is SheetContent.CompletionToast -> {
                lastRenderedSheetType = "COMPLETION"
                rootContainer.minimumHeight = 0
                waveView.stopWave()
                renderCompletionSheet(sheet, p)
            }
            SheetContent.None -> Unit
        }

        isKeyboardFocusActive = needsKeyboardFocus
        val isToast = sheet is SheetContent.CompletionToast
        val isToastExpanded = (sheet as? SheetContent.CompletionToast)?.expanded == true
        updateWindowParamsAndIme(needsKeyboardFocus, isToast, isToastExpanded)
        if (!wasAttached && !OverlayMotion.isReducedMotion(context)) {
            rootContainer.animate().cancel()
            rootContainer.alpha = if (isToast) 0f else 1f
            rootContainer.scaleX = 0.98f
            rootContainer.scaleY = 0.98f
            rootContainer.translationY = if (isToast) (-10f * dp) else (16f * dp)
            rootContainer.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .translationY(0f)
                .setDuration(if (isToast) 180L else 140L)
                .setInterpolator(OverlayMotion.emphasizedDecelerate())
                .withLayer()
                .start()
        } else {
            rootContainer.alpha = 1f
            rootContainer.scaleX = 1f
            rootContainer.scaleY = 1f
            rootContainer.translationY = 0f
        }
    }

    private fun updateWindowParamsAndIme(
        needsKeyboardFocus: Boolean,
        isCompletionToast: Boolean = false,
        isCompletionExpanded: Boolean = false
    ) {
        if (!needsKeyboardFocus) {
            hideImeSafely(keyboardEditText)
        }
        if (!isCompletionToast) cancelToastAutoDismiss()
        val flags = if (needsKeyboardFocus) {
            // Omit FLAG_LAYOUT_IN_SCREEN when IME is open so WindowManager lifts L3 above the keyboard
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
        } else {
            val baseFlags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
            if (isCompletionToast) {
                (baseFlags or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH) and
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            } else {
                baseFlags
            }
        }

        val geom = currentWindowGeometry()
        val usableW = (geom.width - geom.insetLeft - geom.insetRight).coerceAtLeast((280 * dp).toInt())
        val sheetW = if (isCompletionToast && !isCompletionExpanded) {
            minOf(usableW - (32 * dp).toInt(), (380 * dp).toInt())
        } else {
            minOf(usableW - (24 * dp).toInt(), (440 * dp).toInt())
        }
        val navBarH = geom.insetBottom
        val lp = WindowManager.LayoutParams(
            sheetW,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            flags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = when {
                needsKeyboardFocus -> (10 * dp).toInt()
                else -> navBarH + (14 * dp).toInt()
            }
            @Suppress("DEPRECATION")
            softInputMode = if (needsKeyboardFocus) {
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                    WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE
            } else {
                WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (needsKeyboardFocus) {
                rootContainer.setOnApplyWindowInsetsListener { v, insets ->
                    val imeBottom = insets.getInsets(android.view.WindowInsets.Type.ime()).bottom
                    val navBarBottom = insets.getInsets(android.view.WindowInsets.Type.navigationBars()).bottom
                    val bottomClearance = maxOf(imeBottom, navBarBottom)
                    val basePad = (14 * dp).toInt()
                    val extra = if (bottomClearance > 0) (8 * dp).toInt() else 0
                    v.setPadding((16 * dp).toInt(), basePad, (16 * dp).toInt(), basePad + extra)
                    insets
                }
            } else {
                rootContainer.setOnApplyWindowInsetsListener(null)
                val basePad = (14 * dp).toInt()
                rootContainer.setPadding((16 * dp).toInt(), basePad, (16 * dp).toInt(), basePad)
            }
        }
        host.attachOrUpdate(OverlayWindowHost.Layer.L3_SHEET, rootContainer, lp, preferA11yOverlay = true)

        cancelPendingIme()
        if (needsKeyboardFocus) {
            val edit = keyboardEditText ?: return
            val focusEpoch = lifecycleEpoch.get()
            val showImeTask = Runnable {
                if (focusEpoch == lifecycleEpoch.get() && lastRenderedSheetType == "VOICE_UNIFIED" &&
                    lastKeyboardMode && keyboardEditText === edit && edit.isAttachedToWindow
                ) {
                    edit.requestFocus()
                    val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                    imm?.showSoftInput(edit, InputMethodManager.SHOW_IMPLICIT)
                }
            }
            pendingImeRunnable = showImeTask
            edit.post(showImeTask)
            // HyperOS / MIUI sometimes drops first-frame showSoftInput before window focus settles
            mainHandler.postDelayed(showImeTask, 90L)
        }
    }

    private fun buildUnifiedVoiceCapsule(sheet: SheetContent.VoiceInput, p: OverlayPalette, isLandscape: Boolean = false) {
        val capsule = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            minimumHeight = if (isLandscape) 0 else (108 * dp).toInt()
        }

        // Optional speculative pre-launch undo banner
        val specSlot = FrameLayout(context).apply {
            visibility = View.GONE
        }
        speculativeSlot = specSlot
        capsule.addView(specSlot, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = (8 * dp).toInt() })

        // Fixed-height 64dp contentSlot prevents any vertical jump between Voice & Keyboard modes
        val contentSlot = FrameLayout(context)

        val subtitleTv = TextView(context).apply {
            textSize = 15.5f
            setLineSpacing(3f * dp, 1f)
            maxLines = 3
        }
        voiceSubtitleView = subtitleTv
        val scroller = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            addView(subtitleTv, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            ))
        }
        voiceScroller = scroller

        val inputRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            setPadding((12 * dp).toInt(), (6 * dp).toInt(), (6 * dp).toInt(), (6 * dp).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 18f * dp
                setColor(p.inputWellBg)
                setStroke((0.5f * dp).toInt().coerceAtLeast(1), p.inputWellStroke)
            }
        }
        val edit = EditText(context).apply {
            hint = "输入给 Sora 的指令，例如「打开设置」"
            setTextColor(p.textPrimary)
            setHintTextColor(p.textHint)
            textSize = 14.5f
            background = null
            setPadding((4 * dp).toInt(), (6 * dp).toInt(), (8 * dp).toInt(), (6 * dp).toInt())
            isSingleLine = false
            minLines = 1
            maxLines = if (isLandscape) 2 else 4
            setHorizontallyScrolling(false)
            isVerticalScrollBarEnabled = true
            setRawInputType(
                android.text.InputType.TYPE_CLASS_TEXT or
                    android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            )
            imeOptions = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            setOnTouchListener { v, ev ->
                if (v.canScrollVertically(-1) || v.canScrollVertically(1)) {
                    v.parent?.requestDisallowInterceptTouchEvent(
                        ev.actionMasked != MotionEvent.ACTION_UP && ev.actionMasked != MotionEvent.ACTION_CANCEL
                    )
                }
                false
            }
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

        val sendBtn = makeVectorIconPill(
            iconRes = R.drawable.ic_sora_arrow_up,
            tintColor = p.onAccent,
            bgColor = p.accent,
            contentDesc = "发送指令"
        ) {
            val txt = edit.text?.toString()?.trim().orEmpty()
            if (txt.isNotEmpty()) {
                edit.setText("")
                onSubmitText(txt)
            }
        }
        sendIconBtn = sendBtn
        inputRow.addView(edit, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        inputRow.addView(sendBtn, LinearLayout.LayoutParams((48 * dp).toInt(), (48 * dp).toInt()))
        keyboardInputRow = inputRow

        contentSlot.addView(scroller, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))
        contentSlot.addView(inputRow, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM
        ))
        contentSlot.minimumHeight = if (isLandscape) (48 * dp).toInt() else (64 * dp).toInt()
        capsule.addView(contentSlot, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))

        // Pixel-stable controlBar: [modeToggle] + [waveSlot] + [badge] + [close]
        val controlBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val toggleBtn = makeVectorIconPill(
            iconRes = if (sheet.keyboardMode) R.drawable.ic_sora_mic else R.drawable.ic_sora_keyboard,
            tintColor = p.textPrimary,
            bgColor = p.iconPillBg,
            contentDesc = if (sheet.keyboardMode) "切换语音输入" else "切换键盘输入"
        ) { onToggleKeyboard(!lastKeyboardMode) }
        modeToggleBtn = toggleBtn

        val waveSlot = FrameLayout(context)
        (waveView.parent as? ViewGroup)?.removeView(waveView)
        waveSlot.addView(waveView, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            (32 * dp).toInt(),
            Gravity.CENTER_VERTICAL
        ))

        val badgeTv = TextView(context).apply {
            visibility = View.GONE
            textSize = 10.5f
            setTextColor(p.textSecondary)
        }
        voiceBadgeView = badgeTv

        val closeBtn = makeVectorIconPill(
            iconRes = R.drawable.ic_sora_close,
            tintColor = p.stop,
            bgColor = p.stopSoftBg,
            contentDesc = "收起面板"
        ) { onDismissSheet() }
        closeIconBtn = closeBtn

        controlBar.addView(toggleBtn, LinearLayout.LayoutParams((48 * dp).toInt(), (48 * dp).toInt()))
        controlBar.addView(waveSlot, LinearLayout.LayoutParams(0, (32 * dp).toInt(), 1f).apply {
            marginStart = (8 * dp).toInt()
            marginEnd = (8 * dp).toInt()
        })
        controlBar.addView(badgeTv)
        controlBar.addView(closeBtn, LinearLayout.LayoutParams((48 * dp).toInt(), (48 * dp).toInt()).apply {
            marginStart = (8 * dp).toInt()
        })
        capsule.addView(controlBar, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            (48 * dp).toInt()
        ).apply { topMargin = (8 * dp).toInt() })

        voiceCapsuleRoot = capsule
        rootContainer.addView(capsule, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))

        updateUnifiedVoiceCapsule(sheet, p, animateModeToggle = false)
    }

    private fun updateUnifiedVoiceCapsule(
        sheet: SheetContent.VoiceInput,
        p: OverlayPalette,
        animateModeToggle: Boolean
    ) {
        lastKeyboardMode = sheet.keyboardMode
        if (sheet.speculativeLabel != lastSpeculativeLabel) {
            lastSpeculativeLabel = sheet.speculativeLabel
            val slot = speculativeSlot
            if (slot != null) {
                slot.removeAllViews()
                if (!sheet.speculativeLabel.isNullOrBlank()) {
                    val undoChip = makeVectorChip(
                        iconRes = R.drawable.ic_sora_bolt,
                        text = "已预启动 ${sheet.speculativeLabel} · 撤销",
                        tintAndTextColor = p.accent,
                        bgColor = p.accentSoftBg,
                        strokeColor = p.chipStroke
                    ) { onUndoSpeculative() }
                    slot.addView(undoChip, FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                        FrameLayout.LayoutParams.WRAP_CONTENT
                    ))
                    slot.visibility = View.VISIBLE
                } else {
                    slot.visibility = View.GONE
                }
            }
        }

        if (!sheet.keyboardMode) {
            voiceSubtitleView?.text = buildDualColorSubtitle(sheet.stableText, sheet.tentativeText, p)
            voiceScroller?.post { voiceScroller?.fullScroll(View.FOCUS_DOWN) }
            voiceBadgeView?.text = sheet.transportBadge.ifBlank { "WSS" }
            waveView.startWave()
        } else {
            waveView.stopWave()
        }

        modeToggleBtn?.apply {
            setImageResource(if (sheet.keyboardMode) R.drawable.ic_sora_mic else R.drawable.ic_sora_keyboard)
            contentDescription = if (sheet.keyboardMode) "切换语音输入" else "切换键盘输入"
        }

        val scroller = voiceScroller ?: return
        val kbRow = keyboardInputRow ?: return
        cancelVoiceAnimations()

        if (!animateModeToggle || OverlayMotion.isReducedMotion(context)) {
            scroller.visibility = if (sheet.keyboardMode) View.INVISIBLE else View.VISIBLE
            scroller.alpha = if (sheet.keyboardMode) 0f else 1f
            scroller.translationY = 0f
            kbRow.visibility = if (sheet.keyboardMode) View.VISIBLE else View.INVISIBLE
            kbRow.alpha = if (sheet.keyboardMode) 1f else 0f
            kbRow.translationY = 0f
            waveView.alpha = if (sheet.keyboardMode) 0f else 1f
            return
        }

        val animEpoch = voiceAnimEpoch
        val shift = 6f * dp
        if (sheet.keyboardMode) {
            kbRow.visibility = View.VISIBLE
            kbRow.alpha = 0f
            kbRow.translationY = shift
            kbRow.animate().alpha(1f).translationY(0f).setDuration(180L).setInterpolator(easeOut).start()
            scroller.animate().alpha(0f).translationY(-shift).setDuration(150L).setInterpolator(easeOut)
                .withEndAction { if (animEpoch == voiceAnimEpoch && lastKeyboardMode) scroller.visibility = View.INVISIBLE }
                .start()
            waveView.animate().alpha(0f).setDuration(150L).setInterpolator(easeOut).start()
        } else {
            scroller.visibility = View.VISIBLE
            scroller.alpha = 0f
            scroller.translationY = -shift
            scroller.animate().alpha(1f).translationY(0f).setDuration(180L).setInterpolator(easeOut).start()
            kbRow.animate().alpha(0f).translationY(shift).setDuration(150L).setInterpolator(easeOut)
                .withEndAction { if (animEpoch == voiceAnimEpoch && !lastKeyboardMode) kbRow.visibility = View.INVISIBLE }
                .start()
            waveView.animate().alpha(1f).setDuration(180L).setInterpolator(easeOut).start()
        }
    }

    private fun renderClarifySheet(sheet: SheetContent.Clarify, p: OverlayPalette) {
        val geom = currentWindowGeometry()
        val maxBodyH = (geom.height * if (geom.isLandscape) 0.50f else 0.58f).toInt().coerceAtLeast((120 * dp).toInt())
        val badge = makeBadge("需要补充", p.warn, p.warnSoftBg)
        val scrollBody = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val q = TextView(context).apply {
            text = sheet.question
            setTextColor(p.textPrimary)
            textSize = 15f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(0, (10 * dp).toInt(), 0, (12 * dp).toInt())
        }
        scrollBody.addView(q)
        sheet.options.take(4).forEachIndexed { idx, opt ->
            val pill = makeActionPill(
                text = opt,
                primary = idx == 0,
                danger = false,
                p = p
            ) { onClarifySubmit(opt) }.apply {
                minimumHeight = (48 * dp).toInt()
            }
            scrollBody.addView(pill, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (8 * dp).toInt() })
        }
        val scroller = MaxHeightScrollView(context, maxBodyH).apply {
            isVerticalScrollBarEnabled = true
            addView(scrollBody, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            ))
        }
        val cancelPill = makeActionPill("取消任务", primary = false, danger = false, p = p) { onClarifySubmit(null) }.apply {
            minimumHeight = (48 * dp).toInt()
        }
        rootContainer.addView(badge)
        rootContainer.addView(scroller, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        rootContainer.addView(cancelPill, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))
    }

    private fun renderApprovalSheet(sheet: SheetContent.Approval, p: OverlayPalette) {
        val geom = currentWindowGeometry()
        val maxBodyH = (geom.height * if (geom.isLandscape) 0.48f else 0.56f).toInt().coerceAtLeast((100 * dp).toInt())
        val warnText = if (sheet.requireManualTap) "高危确认" else "操作确认"
        val badge = makeBadge(warnText, p.stop, p.stopSoftBg)
        val bodyCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val titleTv = TextView(context).apply {
            text = sheet.title
            setTextColor(p.textPrimary)
            textSize = 15.5f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, (10 * dp).toInt(), 0, (4 * dp).toInt())
        }
        val detailTv = TextView(context).apply {
            text = sheet.detail
            setTextColor(p.textSecondary)
            textSize = 13.5f
            setPadding(0, 0, 0, (14 * dp).toInt())
        }
        bodyCol.addView(titleTv)
        bodyCol.addView(detailTv)
        val scroller = MaxHeightScrollView(context, maxBodyH).apply {
            isVerticalScrollBarEnabled = true
            addView(bodyCol, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            ))
        }
        val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        val deny = makeActionPill("拒绝", primary = false, danger = false, p = p) { onApprovalDecide(false) }
        val allow = makeActionPill("确认执行", primary = true, danger = sheet.requireManualTap, p = p) { onApprovalDecide(true) }
        row.addView(deny, LinearLayout.LayoutParams(0, (48 * dp).toInt(), 1f).apply { marginEnd = (10 * dp).toInt() })
        row.addView(allow, LinearLayout.LayoutParams(0, (48 * dp).toInt(), 1f))
        rootContainer.addView(badge)
        rootContainer.addView(scroller, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        rootContainer.addView(row)
    }

    private fun renderTimelineSheet(sheet: SheetContent.TimelineDrawer, p: OverlayPalette) {
        val geom = currentWindowGeometry()
        val maxBodyH = (geom.height * if (geom.isLandscape) 0.50f else 0.58f).toInt().coerceAtLeast((100 * dp).toInt())
        val header = makeBadge("执行进度 ${sheet.currentStep}/${sheet.totalSteps}", p.accent, p.accentSoftBg)
        rootContainer.addView(header)
        val listCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        sheet.steps.takeLast(5).forEach { pill ->
            val (iconRes, color) = when (pill.state) {
                StepBadgeState.DONE -> R.drawable.ic_sora_check to p.ok
                StepBadgeState.RUNNING -> R.drawable.ic_sora_loader to p.accent
                StepBadgeState.BLOCKED -> R.drawable.ic_sora_pause to p.warn
                StepBadgeState.ERROR -> R.drawable.ic_sora_alert_circle to p.stop
            }
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, (7 * dp).toInt(), 0, 0)
            }
            val icon = ImageView(context).apply {
                setImageResource(iconRes)
                ImageViewCompat.setImageTintList(this, ColorStateList.valueOf(color))
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
            val tv = TextView(context).apply {
                text = pill.label
                setTextColor(color)
                textSize = 13.5f
            }
            row.addView(icon, LinearLayout.LayoutParams((14 * dp).toInt(), (14 * dp).toInt()).apply {
                marginEnd = (8 * dp).toInt()
            })
            row.addView(tv)
            listCol.addView(row)
        }
        val scroller = MaxHeightScrollView(context, maxBodyH).apply {
            isVerticalScrollBarEnabled = true
            addView(listCol, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            ))
        }
        rootContainer.addView(scroller, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))
    }

    private fun copyTextToClipboard(label: String, text: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
    }

    private fun renderCompletionSheet(sheet: SheetContent.CompletionToast, p: OverlayPalette) {
        val card = sheet.card
        val accent = if (card.isError) p.stop else p.ok
        val fullText = card.body.ifBlank { card.title }
        val hasDistinctBody = card.body.isNotBlank() && card.body != card.title
        val canExpand = CompletionResultPresentationPolicy.shouldShowExpandAffordance(card.body)
        val epoch = lifecycleEpoch.get()
        rootContainer.minimumHeight = 0

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val dot = View(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(accent)
            }
        }
        val latencySuffix = card.latencyMs?.takeIf { it > 0 }?.let { " · ${"%.1f".format(it / 1000f)}s" }.orEmpty()
        val titleTv = TextView(context).apply {
            text = card.title + latencySuffix
            setTextColor(p.textPrimary)
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val micBtn = makeVectorIconPill(
            iconRes = R.drawable.ic_sora_mic,
            tintColor = p.accent,
            bgColor = p.accentSoftBg,
            contentDesc = "追问"
        ) {
            cancelToastAutoDismiss()
            onFollowUpVoice()
        }
        val closeBtn = makeVectorIconPill(
            iconRes = R.drawable.ic_sora_close,
            tintColor = p.textSecondary,
            bgColor = p.chipBg,
            contentDesc = "关闭"
        ) {
            cancelToastAutoDismiss()
            onDismissSheet()
        }
        header.addView(dot, LinearLayout.LayoutParams((7 * dp).toInt(), (7 * dp).toInt()).apply { marginEnd = (8 * dp).toInt() })
        header.addView(titleTv, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        header.minimumHeight = (48 * dp).toInt()
        header.addView(micBtn, LinearLayout.LayoutParams((48 * dp).toInt(), (48 * dp).toInt()).apply { marginEnd = (4 * dp).toInt() })
        header.addView(closeBtn, LinearLayout.LayoutParams((48 * dp).toInt(), (48 * dp).toInt()))
        rootContainer.addView(header)

        if (sheet.expanded) {
            cancelToastAutoDismiss()
            rootContainer.setOnClickListener(null)
            rootContainer.isClickable = false

            val geom = currentWindowGeometry()
            val maxBodyH = (geom.height * 0.55f).toInt().coerceAtLeast((160 * dp).toInt())
            val bodyTv = TextView(context).apply {
                text = fullText
                setTextColor(p.textPrimary)
                textSize = 14f
                setLineSpacing(3.5f * dp, 1f)
                setTextIsSelectable(true)
                setPadding(0, (6 * dp).toInt(), 0, (4 * dp).toInt())
                setOnTouchListener { v, ev ->
                    if (v.canScrollVertically(-1) || v.canScrollVertically(1)) {
                        v.parent?.requestDisallowInterceptTouchEvent(
                            ev.actionMasked != MotionEvent.ACTION_UP && ev.actionMasked != MotionEvent.ACTION_CANCEL
                        )
                    }
                    false
                }
            }
            val scroller = MaxHeightScrollView(context, maxBodyH).apply {
                isVerticalScrollBarEnabled = true
                isFillViewport = false
                addView(bodyTv, FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT
                ))
            }
            rootContainer.addView(scroller, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ))

            val actionRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            lateinit var copyAllBtn: TextView
            copyAllBtn = makeActionPill("复制全文", primary = true, danger = false, p = p) {
                cancelToastAutoDismiss()
                copyTextToClipboard(card.title, fullText)
                copyAllBtn.text = "已复制"
                copyAllBtn.postDelayed({
                    if (epoch == lifecycleEpoch.get() && lastRenderedSheetType == "COMPLETION") {
                        copyAllBtn.text = "复制全文"
                    }
                }, 1_500L)
            }
            val collapseBtn = makeActionPill("收起", primary = false, danger = false, p = p) {
                onToggleCompletionExpand()
            }
            val dismissBtn = makeActionPill("关闭", primary = false, danger = false, p = p) {
                cancelToastAutoDismiss()
                onDismissSheet()
            }
            actionRow.addView(copyAllBtn, LinearLayout.LayoutParams(0, (44 * dp).toInt(), 1.2f).apply {
                marginEnd = (8 * dp).toInt()
            })
            actionRow.addView(collapseBtn, LinearLayout.LayoutParams(0, (44 * dp).toInt(), 1f).apply {
                marginEnd = (8 * dp).toInt()
            })
            actionRow.addView(dismissBtn, LinearLayout.LayoutParams(0, (44 * dp).toInt(), 1f))
            rootContainer.addView(actionRow, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (12 * dp).toInt() })
        } else {
            if (hasDistinctBody) {
                val bodyTv = TextView(context).apply {
                    text = card.body
                    setTextColor(p.textPrimary)
                    textSize = 13.5f
                    maxLines = 3
                    ellipsize = TextUtils.TruncateAt.END
                    setLineSpacing(2f * dp, 1f)
                    setPadding(0, (6 * dp).toInt(), 0, 0)
                }
                rootContainer.addView(bodyTv)
            }

            val actionRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            if (canExpand) {
                val expandChip = makeChip(
                    text = "展开全文",
                    textColor = p.accent,
                    bgColor = p.accentSoftBg,
                    strokeColor = p.chipStroke
                ) {
                    cancelToastAutoDismiss()
                    onToggleCompletionExpand()
                }
                actionRow.addView(expandChip, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = (8 * dp).toInt() })
            }
            lateinit var copyChip: TextView
            copyChip = makeChip(
                text = "复制",
                textColor = p.textPrimary,
                bgColor = p.chipBg,
                strokeColor = p.chipStroke
            ) {
                cancelToastAutoDismiss()
                copyTextToClipboard(card.title, fullText)
                copyChip.text = "已复制"
                copyChip.postDelayed({
                    if (epoch == lifecycleEpoch.get() && lastRenderedSheetType == "COMPLETION") {
                        copyChip.text = "复制"
                    }
                }, 1_500L)
            }
            val closeChip = makeChip(
                text = "关闭",
                textColor = p.textSecondary,
                bgColor = p.chipBg,
                strokeColor = p.chipStroke
            ) {
                cancelToastAutoDismiss()
                onDismissSheet()
            }
            actionRow.addView(copyChip, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = (8 * dp).toInt() })
            actionRow.addView(closeChip, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ))
            rootContainer.addView(actionRow, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (10 * dp).toInt() })

            rootContainer.setOnClickListener {
                cancelToastAutoDismiss()
                onToggleCompletionExpand()
            }
        }

        rootContainer.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_OUTSIDE -> {
                    cancelToastAutoDismiss()
                    onDismissSheet()
                    true
                }
                MotionEvent.ACTION_DOWN -> {
                    cancelToastAutoDismiss()
                    false
                }
                else -> false
            }
        }

        cancelToastAutoDismiss()
        if (!sheet.expanded && sheet.autoDismissMs > 0L) {
            val dismissMs = sheet.autoDismissMs.coerceAtLeast(1_500L)
            val r = Runnable {
                if (epoch == lifecycleEpoch.get() && lastRenderedSheetType == "COMPLETION") {
                    onDismissSheet()
                }
            }
            toastDismissRunnable = r
            mainHandler.postDelayed(r, dismissMs)
        }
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

    private fun makeChip(
        text: String,
        textColor: Int,
        bgColor: Int,
        strokeColor: Int,
        onClick: () -> Unit
    ): TextView = TextView(context).apply {
        this.text = text
        setTextColor(textColor)
        textSize = 12.5f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setPadding((12 * dp).toInt(), (6 * dp).toInt(), (12 * dp).toInt(), (6 * dp).toInt())
        background = GradientDrawable().apply {
            cornerRadius = 99f * dp
            setColor(bgColor)
            setStroke((0.5f * dp).toInt().coerceAtLeast(1), strokeColor)
        }
        setOnClickListener { onClick() }
    }

    private fun makeVectorChip(
        @DrawableRes iconRes: Int,
        text: String,
        tintAndTextColor: Int,
        bgColor: Int,
        strokeColor: Int,
        onClick: () -> Unit
    ): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = (48 * dp).toInt()
        setPadding((12 * dp).toInt(), (8 * dp).toInt(), (14 * dp).toInt(), (8 * dp).toInt())
        background = GradientDrawable().apply {
            cornerRadius = 99f * dp
            setColor(bgColor)
            setStroke((0.5f * dp).toInt().coerceAtLeast(1), strokeColor)
        }
        val icon = ImageView(context).apply {
            setImageResource(iconRes)
            ImageViewCompat.setImageTintList(this, ColorStateList.valueOf(tintAndTextColor))
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        val tv = TextView(context).apply {
            this.text = text
            setTextColor(tintAndTextColor)
            textSize = 12.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        addView(icon, LinearLayout.LayoutParams((13 * dp).toInt(), (13 * dp).toInt()).apply {
            marginEnd = (6 * dp).toInt()
        })
        addView(tv)
        setOnClickListener { onClick() }
    }

    private fun makeVectorIconPill(
        @DrawableRes iconRes: Int,
        tintColor: Int,
        bgColor: Int,
        contentDesc: String,
        onClick: () -> Unit
    ): ImageView = ImageView(context).apply {
        setImageResource(iconRes)
        ImageViewCompat.setImageTintList(this, ColorStateList.valueOf(tintColor))
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        val pad = (12 * dp).toInt()
        setPadding(pad, pad, pad, pad)
        contentDescription = contentDesc
        background = GradientDrawable().apply {
            cornerRadius = 99f * dp
            setColor(bgColor)
        }
        setOnClickListener { onClick() }
    }

    private fun makeActionPill(
        text: String,
        primary: Boolean,
        danger: Boolean,
        p: OverlayPalette,
        onClick: () -> Unit
    ): TextView = TextView(context).apply {
        this.text = text
        setTextColor(if (primary || danger) p.onAccent else p.textPrimary)
        textSize = 14f
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        gravity = Gravity.CENTER
        background = when {
            danger -> GradientDrawable().apply {
                cornerRadius = 14f * dp
                setColor(p.stop)
            }
            primary -> GradientDrawable().apply {
                cornerRadius = 14f * dp
                setColor(p.accent)
            }
            else -> GradientDrawable().apply {
                cornerRadius = 14f * dp
                setColor(p.chipBg)
                setStroke((0.5f * dp).toInt().coerceAtLeast(1), p.chipStroke)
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

        fun buildDualColorSubtitle(
            stableText: String,
            tentativeText: String,
            palette: OverlayPalette = OpenskyTokens.OVERLAY_DARK
        ): SpannableStringBuilder {
            val sb = SpannableStringBuilder()
            if (stableText.isNotEmpty()) {
                val start = sb.length
                sb.append(stableText)
                sb.setSpan(ForegroundColorSpan(palette.textPrimary), start, sb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            if (tentativeText.isNotEmpty()) {
                val start = sb.length
                sb.append(tentativeText)
                sb.setSpan(ForegroundColorSpan(palette.tentativeText), start, sb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            if (sb.isEmpty()) {
                sb.append("正在聆听，请直接说出指令…")
                sb.setSpan(ForegroundColorSpan(palette.tentativeText), 0, sb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            return sb
        }
    }
}
