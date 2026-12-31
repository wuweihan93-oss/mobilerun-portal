package com.mobilerun.portal.core

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.util.Log
import android.view.Choreographer
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.PathInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.mobilerun.portal.R
import com.mobilerun.portal.service.ReverseConnectionService
import com.mobilerun.portal.ui.SiriInputActivity
import java.util.UUID
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** Visual character of the waveform, mapped from ControlGate phases. */
enum class SiriWaveMode { WORKING, STALLED, PAUSED, STOPPED, DONE, ERROR }

/**
 * 23 rounded bars, multi-sine organic motion, dual-layer glow.
 * Paused/stopped freeze the exact current sample (compressed, greyed);
 * done converges to a short green line. Frame loop only runs while the
 * mode actually moves.
 */
class WaveformView(context: Context, private val fail: (Throwable) -> Unit) : View(context) {

    var mode: SiriWaveMode = SiriWaveMode.WORKING
        set(value) {
            if (field == value) return
            frozenHeights = null
            field = value
            when (value) {
                SiriWaveMode.PAUSED, SiriWaveMode.STOPPED -> freeze()
                SiriWaveMode.DONE -> startDone()
                SiriWaveMode.ERROR -> {
                    stopLoop(); invalidate()
                }
                else -> {
                    startLoop()
                }
            }
            invalidate()
        }

    private val density = resources.displayMetrics.density
    private fun dp(v: Float): Float = v * density

    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        style = Paint.Style.STROKE
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        style = Paint.Style.STROKE
    }

    private var phaseSec = 0.0
    private var lastFrameMs = 0L
    private var displayAmplitude = 1f
    private var pulse = 0f
    private var frozenHeights: FloatArray? = null
    private var freezeScale = 1f
    private var doneProgress = 0f
    private var looping = false
    private var freezeAnimator: ValueAnimator? = null
    private var doneAnimator: ValueAnimator? = null

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            runCatching { advance(frameTimeNanos) }.onFailure(fail)
        }

        private fun advance(frameTimeNanos: Long) {
            if (!looping) return
            val nowMs = frameTimeNanos / 1_000_000
            val dtMs = if (lastFrameMs == 0L) 16L else (nowMs - lastFrameMs).coerceIn(1, 100)
            lastFrameMs = nowMs
            val speed = when (mode) {
                SiriWaveMode.WORKING -> 1.0
                SiriWaveMode.STALLED -> 0.28
                else -> 0.0
            }
            phaseSec += dtMs / 1000.0 * speed
            // 55ms low-pass toward the mode amplitude.
            val target = targetAmplitude()
            val k = 1f - exp(-dtMs / 55f)
            displayAmplitude += (target - displayAmplitude) * k
            if (pulse > 0f) pulse = max(0f, pulse - dtMs / 180f)
            if (pulse < 0.01f) pulse = 0f
            invalidate()
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    private fun targetAmplitude(): Float = when (mode) {
        SiriWaveMode.WORKING -> 1f
        SiriWaveMode.STALLED -> 0.32f
        SiriWaveMode.ERROR -> 0.36f
        else -> 0.5f
    }

    /** Energy pulse when a fresh action arrives from shark. */
    fun pulse() {
        if (mode != SiriWaveMode.WORKING && mode != SiriWaveMode.STALLED) return
        pulse = 1f
        startLoop()
    }

    private fun freeze() {
        stopLoop()
        doneAnimator?.cancel()
        // Capture the exact current sample, then compress it to 50%.
        frozenHeights = FloatArray(SiriLogic.BAR_COUNT) { i ->
            SiriLogic.barHeightDp(i, phaseSec, displayAmplitude, pulse)
        }
        freezeAnimator?.cancel()
        freezeScale = 1f
        freezeAnimator = ValueAnimator.ofFloat(1f, 0.5f).apply {
            duration = 180
            interpolator = PathInterpolator(0.22f, 1f, 0.36f, 1f)
            addUpdateListener { anim ->
                runCatching { freezeScale = anim.animatedValue as Float; invalidate() }.onFailure(fail)
            }
            start()
        }
    }

    private fun startDone() {
        stopLoop()
        frozenHeights = null
        doneAnimator?.cancel()
        doneProgress = 0f
        doneAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 440
            interpolator = PathInterpolator(0.32f, 0f, 0.18f, 1f)
            addUpdateListener { anim ->
                runCatching { doneProgress = anim.animatedValue as Float; invalidate() }.onFailure(fail)
            }
            start()
        }
    }

    fun startLoop() {
        if (looping || !isAttachedToWindow || !isShown || !ValueAnimator.areAnimatorsEnabled()) return
        if (mode == SiriWaveMode.PAUSED || mode == SiriWaveMode.STOPPED ||
            mode == SiriWaveMode.DONE || mode == SiriWaveMode.ERROR
        ) return
        looping = true
        lastFrameMs = 0L
        Choreographer.getInstance().postFrameCallback(frameCallback)
    }

    fun stopLoop() {
        looping = false
        Choreographer.getInstance().removeFrameCallback(frameCallback)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        runCatching { startLoop() }.onFailure(fail)

    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        runCatching { if (isVisible) startLoop() else stopLoop() }.onFailure(fail)
    }

    override fun onDetachedFromWindow() {
        runCatching {
            stopLoop()
            freezeAnimator?.cancel()
            doneAnimator?.cancel()
        }.onFailure(fail)
        super.onDetachedFromWindow()
    }

    private fun barColor(index: Int): Int {
        val u = index / (SiriLogic.BAR_COUNT - 1f)
        val drift = (0.12 * sin(phaseSec * 2 * PI / 8.0)).toFloat()
        val spectrum = SiriLogic.spectrumColor(u, drift)
        val edgeDim = 0.62f + 0.38f * (1f - kotlin.math.abs(u - 0.5f) * 2f)
        val base = when (mode) {
            SiriWaveMode.WORKING -> spectrum
            SiriWaveMode.STALLED ->
                SiriLogic.mixColor(spectrum, 0xFFF2CA78.toInt(), 0.75f)
            SiriWaveMode.PAUSED, SiriWaveMode.STOPPED -> SiriLogic.mixColor(
                0xFFA0A3AF.toInt(), 0xFF777B88.toInt(), u,
            )
            SiriWaveMode.DONE -> SiriLogic.mixColor(
                0xFF82DDB3.toInt(), 0xFFB0EDCC.toInt(), u,
            )
            SiriWaveMode.ERROR -> SiriLogic.mixColor(
                0xFFF18D96.toInt(), 0xFFCF6674.toInt(), u,
            )
        }
        val alpha = (255 * edgeDim).toInt().coerceIn(0, 255)
        return (alpha shl 24) or (base and 0x00FFFFFF)
    }

    override fun onDraw(canvas: Canvas) {
        runCatching { drawContent(canvas) }.onFailure(fail)
    }

    private fun drawContent(canvas: Canvas) {
        super.onDraw(canvas)
        val totalWidth = dp(112f)
        val startX = (width - totalWidth) / 2f
        val centerY = height / 2f
        val step = totalWidth / SiriLogic.BAR_COUNT
        barPaint.strokeWidth = dp(3f)
        glowPaint.strokeWidth = dp(9f)

        if (mode == SiriWaveMode.DONE && doneProgress > 0.75f) {
            // Converged: one quiet 40x4dp green line.
            val lineW = dp(40f)
            val cx = startX + totalWidth / 2f
            barPaint.color = 0xFF82DDB3.toInt()
            barPaint.strokeWidth = dp(4f)
            glowPaint.color = 0x2482DDB3
            canvas.drawLine(cx - lineW / 2, centerY, cx + lineW / 2, centerY, glowPaint)
            canvas.drawLine(cx - lineW / 2, centerY, cx + lineW / 2, centerY, barPaint)
            return
        }

        for (i in 0 until SiriLogic.BAR_COUNT) {
            var hDp = frozenHeights?.get(i)?.let { 4f + (it - 4f) * freezeScale }
                ?: SiriLogic.barHeightDp(
                    i,
                    if (mode == SiriWaveMode.ERROR) 1.7 else phaseSec,
                    if (mode == SiriWaveMode.ERROR) targetAmplitude() else displayAmplitude,
                    pulse,
                )
            var x = startX + step * (i + 0.5f)
            if (mode == SiriWaveMode.DONE) {
                // Sides converge to centre, staggered by distance.
                val dist = kotlin.math.abs(i - 11) / 11f
                val local = SiriLogic.clamp01((doneProgress - dist * 0.35f) / 0.65f)
                val cx = startX + totalWidth / 2f
                x += (cx - x) * local
                hDp = 4f + (hDp - 4f) * (1f - local)
            }
            val half = dp(hDp) / 2f
            val color = barColor(i)
            glowPaint.color = (0x29 shl 24) or (color and 0x00FFFFFF)
            barPaint.color = color
            canvas.drawLine(x, centerY - half, x, centerY + half, glowPaint)
            canvas.drawLine(x, centerY - half, x, centerY + half, barPaint)
        }
    }
}

/** Dark gradient veil (design colour stops); never touchable. */
class VeilView(context: Context, private val fail: (Throwable) -> Unit) : View(context) {

    /** 0 = working alphas, 1 = chat alphas (deeper veil). */
    var chatBoost: Float = 0f
        set(value) { field = value.coerceIn(0f, 1f); invalidate() }

    private val paint = Paint()
    private var cachedHeight = -1
    private var cachedBoost = -1f

    override fun onDraw(canvas: Canvas) {
        runCatching { drawContent(canvas) }.onFailure(fail)
    }

    private fun drawContent(canvas: Canvas) {
        super.onDraw(canvas)
        if (width == 0 || height == 0) return
        val boostQ = (chatBoost * 20).toInt() / 20f
        if (height != cachedHeight || boostQ != cachedBoost) {
            cachedHeight = height
            cachedBoost = boostQ
            val positions = floatArrayOf(0f, 0.16f, 0.32f, 0.48f, 0.64f, 0.78f, 0.90f, 1f)
            val rgbs = intArrayOf(
                0x08090D, 0x0B0C11, 0x101117, 0x12131A,
                0x15161E, 0x171820, 0x191A22, 0x191A22,
            )
            val workA = floatArrayOf(0.98f, 0.96f, 0.91f, 0.80f, 0.57f, 0.30f, 0.10f, 0f)
            val chatA = floatArrayOf(1f, 0.99f, 0.98f, 0.94f, 0.80f, 0.47f, 0.17f, 0f)
            val colors = IntArray(positions.size) { i ->
                val a = workA[i] + (chatA[i] - workA[i]) * boostQ
                ((a * 255).toInt().coerceIn(0, 255) shl 24) or rgbs[i]
            }
            paint.shader = LinearGradient(
                0f, 0f, 0f, height.toFloat(), colors, positions, Shader.TileMode.CLAMP,
            )
        }
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
    }
}

/**
 * Siri-style top overlay: gradient veil + waveform + borderless input.
 *
 * Touch pass-through design (two windows):
 *  - Veil window: full width, top strip only, FLAG_NOT_TOUCHABLE — it can
 *    never intercept a touch, so the app underneath keeps working.
 *  - Interactive window: only as big as the current hot zone (168x88dp
 *    compact, full-width strip when expanded) with FLAG_NOT_TOUCH_MODAL.
 *    Everything outside that rectangle reaches the app below untouched.
 * This avoids relying on per-pixel alpha touch pass-through, which Android
 * does not support for overlay windows.
 *
 * Fuse rule (learned the hard way): every window operation is runCatching;
 * any failure disables the siri_enabled pref, tears down, and never retries
 * — the accessibility service must not die because of this overlay.
 */
class SiriOverlayManager(private val context: Context) {

    private enum class UiMode { COMPACT, INPUT, REPLY }

    private val handler = Handler(Looper.getMainLooper())
    private val windowManager =
        context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val density = context.resources.displayMetrics.density
    private fun dp(v: Float): Int = (v * density).toInt()
    private fun dpF(v: Float): Float = v * density

    private var started = false
    private val breaker = SiriFuse(::disableOverlay)
    private var visible = false
    private var mode = UiMode.COMPACT
    private var lastActionAtMs = 0L
    private var lastReplyAtMs = 0L
    private var lastStatusText = ""
    private var hideGeneration = 0L
    private var lastClickAtMs = 0L
    private var keyboardHeightPx = 0
    private var typewriterFull = ""
    private var typewriterShown = 0

    private var veilView: VeilView? = null
    private var veilParams: WindowManager.LayoutParams? = null
    private var rootView: FrameLayout? = null
    private var rootParams: WindowManager.LayoutParams? = null
    private var compactBox: LinearLayout? = null
    private var expandedBox: LinearLayout? = null
    private var waveform: WaveformView? = null
    private var statusText: TextView? = null
    private var headerText: TextView? = null
    private var continueBtn: TextView? = null
    private var stopBtn: TextView? = null
    private var replyText: TextView? = null
    private var errorText: TextView? = null
    private var inputRowView: LinearLayout? = null
    private var inputEdit: EditText? = null
    private var sendBtn: TextView? = null

    private var morphAnimator: ValueAnimator? = null
    private var veilAnimator: ValueAnimator? = null
    private fun guarded(block: () -> Unit) {
        if (started) breaker.guard(block)
    }

    private fun cancelMorph() {
        morphAnimator?.removeAllListeners()
        morphAnimator?.cancel()
        morphAnimator = null
    }

    private val listener: (ControlGate.Snapshot) -> Unit = {
        handler.post { guarded { render(ControlGate.snapshot()) } }
    }

    private val dismissReply = Runnable {
        guarded { if (mode == UiMode.REPLY) collapseExpanded() }
    }

    private val ticker = object : Runnable {
        override fun run() {
            if (!started) return
            runCatching {
                // Self-heal visibility: pref toggled / permission granted
                // while running, and stall colour flips after 5s idle.
                render(ControlGate.snapshot())
            }.onFailure { fuse(it) }
            guarded { handler.postDelayed(this, 500) }
        }
    }

    private val typewriterTick = object : Runnable {
        override fun run() {
            guarded { advance() }
        }

        private fun advance() {
            val full = typewriterFull
            if (typewriterShown >= full.length) {
                handler.postDelayed(dismissReply, 10_000)
                return
            }
            typewriterShown = SiriLogic.nextEnd(full, typewriterShown)
            replyText?.text = full.substring(0, typewriterShown)
            handler.postDelayed(this, 24)
        }
    }

    // ------------------------------------------------------------------ API

    fun start() {
        if (started) {
            guarded { render(ControlGate.snapshot()) }
            return
        }
        if (breaker.tripped) return
        started = true
        runCatching {
            lastReplyAtMs = ControlGate.snapshot().replyAtMs
            ControlGate.addListener(listener)
            handler.post(ticker)
            render(ControlGate.snapshot())
        }.onFailure { fuse(it) }
    }

    fun stop() {
        if (!started && rootView == null) return
        started = false
        runCatching { ControlGate.removeListener(listener) }
        runCatching { handler.removeCallbacksAndMessages(null) }
        runCatching { teardownWindows() }
    }

    fun isFused(): Boolean = breaker.tripped

    /** Fallback input path (transparent Activity); not used by default. */
    fun openInputViaActivity() {
        runCatching {
            context.startActivity(
                Intent(context, SiriInputActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }.onFailure(::fuse)
    }

    companion object {
        private const val TAG = "SiriOverlay"
        const val PREFS = "portal_prefs"
        const val PREF_ENABLED = "siri_enabled"
        const val PREF_INPUT_ACTIVITY = "siri_input_activity"

        fun isEnabled(context: Context): Boolean =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(PREF_ENABLED, true)

        /** Siri is actually on screen duty: pref on + overlay permission. */
        fun isActive(context: Context): Boolean =
            isEnabled(context) && Settings.canDrawOverlays(context)
    }

    // ------------------------------------------------------------- lifecycle

    private fun fuse(error: Throwable) = breaker.trip(error)

    private fun disableOverlay(error: Throwable) {
        Log.w(TAG, "siri overlay fused off after failure", error)
        started = false
        runCatching {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(PREF_ENABLED, false).apply()
        }
        runCatching { ControlGate.removeListener(listener) }
        runCatching { handler.removeCallbacksAndMessages(null) }
        runCatching { teardownWindows() }
    }

    private fun statusBarHeightPx(): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return windowManager.currentWindowMetrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout(),
            ).top
        }
        val id = context.resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (id > 0) context.resources.getDimensionPixelSize(id) else dp(24f)
    }

    private fun screenWidthPx(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            windowManager.currentWindowMetrics.bounds.width()
        } else {
            @Suppress("DEPRECATION")
            context.resources.displayMetrics.widthPixels
        }

    private fun screenHeightPx(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            windowManager.currentWindowMetrics.bounds.height()
        } else {
            context.resources.displayMetrics.heightPixels
        }

    private fun overlayType(): Int = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY

    private fun ensureWindows() {
        if (rootView != null) return
        val veil = VeilView(context, ::fuse)
        val vParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            statusBarHeightPx() + dp(136f),
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            android.graphics.PixelFormat.TRANSLUCENT,
        ).apply {
            // Android 12+ checks the window opacity, even for transparent pixels.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                alpha = min(0.79f, context.getSystemService(android.hardware.input.InputManager::class.java)
                    ?.maximumObscuringOpacityForTouch ?: 0.79f)
            }
            gravity = Gravity.TOP or Gravity.START
            x = 0; y = 0
        }
        val root = buildRoot()
        val rParams = WindowManager.LayoutParams(
            dp(168f), dp(88f),
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            android.graphics.PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = 0; y = statusBarHeightPx() + dp(2f)
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        }
        // Veil first so the interactive window sits above it.
        windowManager.addView(veil, vParams)
        try {
            windowManager.addView(root, rParams)
        } catch (e: Throwable) {
            runCatching { windowManager.removeView(veil) }
            throw e
        }
        veilView = veil; veilParams = vParams
        rootView = root; rootParams = rParams
    }

    private fun teardownWindows() {
        hideGeneration++
        handler.removeCallbacks(typewriterTick)
        handler.removeCallbacks(dismissReply)
        runCatching { cancelMorph() }
        runCatching { veilAnimator?.cancel() }
        runCatching { waveform?.stopLoop() }
        runCatching { rootView?.animate()?.cancel() }
        runCatching { veilView?.animate()?.cancel() }
        lastStatusText = ""
        keyboardHeightPx = 0
        typewriterFull = ""
        rootView?.let { v -> runCatching { windowManager.removeView(v) } }
        veilView?.let { v -> runCatching { windowManager.removeView(v) } }
        rootView = null; veilView = null; rootParams = null; veilParams = null
        compactBox = null; expandedBox = null; waveform = null
        statusText = null; headerText = null; continueBtn = null; stopBtn = null
        inputEdit = null; inputRowView = null; sendBtn = null; errorText = null; replyText = null
        visible = false
        mode = UiMode.COMPACT
    }

    // ------------------------------------------------------------------ view

    private fun textView(sizeSp: Float, color: Int, medium: Boolean = false): TextView =
        TextView(context).apply {
            textSize = sizeSp
            setTextColor(color)
            if (medium) typeface = android.graphics.Typeface.create(
                "sans-serif-medium", android.graphics.Typeface.NORMAL,
            )
            includeFontPadding = false
        }

    private fun buildRoot(): FrameLayout {
        val root = object : FrameLayout(context) {
            override fun dispatchDraw(canvas: Canvas) {
                runCatching { super.dispatchDraw(canvas) }.onFailure(::fuse)
            }

            override fun dispatchTouchEvent(event: android.view.MotionEvent): Boolean =
                runCatching { super.dispatchTouchEvent(event) }.onFailure(::fuse).getOrDefault(false)
        }
        root.setBackgroundColor(Color.TRANSPARENT)

        // --- compact: waveform + status, the 168x88 hot zone
        val wave = WaveformView(context, ::fuse)
        waveform = wave
        val status = textView(13f, 0xFFBCBDC7.toInt(), medium = true).apply {
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        statusText = status
        val compact = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            contentDescription = context.getString(R.string.siri_compact_desc)
            addView(wave, LinearLayout.LayoutParams(dp(168f), dp(40f)))
            addView(
                status,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(6f) },
            )
            setOnClickListener { onCompactTap() }
            setOnLongClickListener { onCompactLongPress() }
        }
        compactBox = compact
        root.addView(
            compact,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL,
            ),
        )

        // --- expanded: header / reply / input
        val header = textView(13f, 0xFF92939F.toInt())
        headerText = header
        val stop = textView(13f, 0xFF92939F.toInt()).apply {
            text = context.getString(R.string.siri_stop)
            setPadding(dp(12f), dp(10f), dp(4f), dp(10f))
            setOnClickListener { onStopTap() }
        }
        stopBtn = stop
        val cont = textView(14f, 0xFFFFE3E8.toInt(), medium = true).apply {
            text = context.getString(R.string.siri_continue)
            setPadding(dp(12f), dp(10f), dp(4f), dp(10f))
            setOnClickListener { onContinueTap() }
        }
        continueBtn = cont
        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(
                header,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
            )
            addView(stop)
            addView(cont)
        }

        val reply = textView(16f, 0xFFECECF1.toInt()).apply {
            visibility = View.GONE
            maxLines = 6
            ellipsize = TextUtils.TruncateAt.END
            setLineSpacing(0f, 1.35f)
            setOnClickListener { guarded { if (mode == UiMode.REPLY) collapseExpanded() } }
        }
        replyText = reply

        val error = textView(13f, 0xFFF18D96.toInt()).apply { visibility = View.GONE }
        errorText = error

        val edit = EditText(context).apply {
            background = null
            setTextColor(0xFFF5F5F7.toInt())
            setHintTextColor(0xFF92939F.toInt())
            hint = context.getString(R.string.siri_placeholder)
            textSize = 19f
            includeFontPadding = false
            setPadding(0, dp(8f), dp(8f), dp(8f))
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE
            filters = arrayOf(android.text.InputFilter.LengthFilter(4000))
            maxLines = 3
            imeOptions = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                runCatching { setTextCursorDrawable(R.drawable.siri_cursor) }
            }
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) { onSendTap(); true } else false
            }
            setOnKeyListener { _, keyCode, event ->
                if (keyCode == KeyEvent.KEYCODE_BACK &&
                    event.action == KeyEvent.ACTION_UP
                ) {
                    guarded { if (keyboardHeightPx > 0) hideKeyboard() else collapseExpanded() }
                    true
                } else {
                    false
                }
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    guarded { sendBtn?.alpha = if (s.isNullOrBlank()) 0.24f else 1f }
                }
            })
        }
        inputEdit = edit

        val send = TextView(context).apply {
            text = "↑"
            textSize = 17f
            gravity = Gravity.CENTER
            setTextColor(0xFF17171A.toInt())
            alpha = 0.24f
            contentDescription = context.getString(R.string.siri_send)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xFFFFE3E8.toInt())
            }
            setOnClickListener { onSendTap() }
        }
        sendBtn = send
        val inputRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(
                edit,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
            )
            send.background = android.graphics.drawable.InsetDrawable(send.background, dp(8f))
            addView(send, LinearLayout.LayoutParams(dp(48f), dp(48f)))
        }

        inputRowView = inputRow
        val expanded = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4f), 0, dp(4f))
            visibility = View.GONE
            alpha = 0f
            addView(headerRow)
            addView(error, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(6f) })
            addView(inputRow, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(4f) })
            addView(reply, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8f) })
        }
        expandedBox = expanded
        root.addView(
            expanded,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP,
            ),
        )

        root.setOnApplyWindowInsetsListener { _, insets ->
            guarded {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    keyboardHeightPx = insets.getInsets(WindowInsets.Type.ime()).bottom
                } else {
                    @Suppress("DEPRECATION")
                    keyboardHeightPx = insets.systemWindowInsetBottom
                }
            }
            insets
        }
        return root
    }

    // ---------------------------------------------------------------- render

    private fun render(snap: ControlGate.Snapshot) {
        if (!started || breaker.tripped) return
        if (SiriInputActivity.showing) {
            if (rootView != null) teardownWindows()
            return
        }
        if (!isActive(context)) {
            lastReplyAtMs = snap.replyAtMs
            if (rootView != null) teardownWindows()
            return
        }
        // Fresh reply from shark (status state="reply").
        if (snap.replyAtMs > lastReplyAtMs && snap.reply.isNotEmpty()) {
            lastReplyAtMs = snap.replyAtMs
            onReply(snap.reply)
            return
        }
        if (mode == UiMode.INPUT && snap.phase != ControlGate.Phase.PAUSED) {
            collapseExpanded()
            return
        }
        val shouldShow = mode != UiMode.COMPACT ||
            (snap.phase != ControlGate.Phase.IDLE && !SiriLogic.doneExpired(snap, System.currentTimeMillis()))
        if (!shouldShow) {
            if (visible) hideWindows()
            return
        }
        if (!visible) showWindows()
        if (snap.lastActionAtMs > lastActionAtMs) {
            lastActionAtMs = snap.lastActionAtMs
            if (snap.phase == ControlGate.Phase.WORKING) waveform?.pulse()
        }
        updateCompact(snap)
        updateExpandedHeader(snap)
    }

    private fun waveModeFor(snap: ControlGate.Snapshot): SiriWaveMode = when (snap.phase) {
        ControlGate.Phase.WORKING ->
            if (SiriLogic.isStalled(snap.phase, snap.lastActionAtMs, System.currentTimeMillis())) {
                SiriWaveMode.STALLED
            } else {
                SiriWaveMode.WORKING
            }
        ControlGate.Phase.PAUSED -> SiriWaveMode.PAUSED
        ControlGate.Phase.STOPPED -> SiriWaveMode.STOPPED
        ControlGate.Phase.DONE -> SiriWaveMode.DONE
        ControlGate.Phase.ERROR -> SiriWaveMode.ERROR
        ControlGate.Phase.IDLE -> SiriWaveMode.PAUSED
    }

    private fun updateCompact(snap: ControlGate.Snapshot) {
        waveform?.mode = waveModeFor(snap)
        val stalled = SiriLogic.isStalled(
            snap.phase, snap.lastActionAtMs, System.currentTimeMillis(),
        )
        val text = when {
            stalled -> context.getString(R.string.siri_stalled)
            snap.phase == ControlGate.Phase.PAUSED ->
                context.getString(R.string.siri_paused_status)
            snap.phase == ControlGate.Phase.STOPPED ->
                context.getString(R.string.siri_stopped_status)
            snap.phase == ControlGate.Phase.DONE ->
                snap.label.ifEmpty { context.getString(R.string.siri_done) }
            snap.phase == ControlGate.Phase.ERROR ->
                snap.label.ifEmpty { context.getString(R.string.siri_error) }
            snap.label.isNotEmpty() -> snap.label
            else -> context.getString(R.string.siri_working)
        }
        if (text != lastStatusText) {
            lastStatusText = text
            statusText?.let { tv ->
                tv.text = text
                tv.animate().cancel()
                tv.alpha = 0.3f
                tv.translationY = dpF(3f)
                tv.animate().alpha(1f).translationY(0f).setDuration(140).start()
            }
        }
        if (mode == UiMode.COMPACT) animateVeil(veilHeightFor(snap), chat = 0f)
    }

    private fun updateExpandedHeader(snap: ControlGate.Snapshot) {
        if (mode == UiMode.COMPACT) return
        headerText?.text = when (snap.phase) {
            ControlGate.Phase.PAUSED -> context.getString(R.string.siri_header_paused)
            ControlGate.Phase.STOPPED -> context.getString(R.string.siri_header_stopped)
            ControlGate.Phase.DONE -> context.getString(R.string.siri_done)
            ControlGate.Phase.ERROR ->
                snap.label.ifEmpty { context.getString(R.string.siri_error) }
            ControlGate.Phase.WORKING -> context.getString(R.string.siri_header_working)
            ControlGate.Phase.IDLE -> "shark"
        }
        val canResume = snap.phase == ControlGate.Phase.PAUSED ||
            snap.phase == ControlGate.Phase.STOPPED
        continueBtn?.text = context.getString(
            if (canResume) R.string.siri_continue else R.string.siri_close,
        )
        stopBtn?.visibility =
            if (snap.phase == ControlGate.Phase.STOPPED) View.GONE else View.VISIBLE
    }

    private fun veilHeightFor(snap: ControlGate.Snapshot): Int {
        val extra = when {
            mode != UiMode.COMPACT -> 216f + replyExtraDp()
            snap.phase == ControlGate.Phase.DONE -> 112f
            snap.phase == ControlGate.Phase.ERROR -> 168f
            snap.phase == ControlGate.Phase.PAUSED ||
                snap.phase == ControlGate.Phase.STOPPED -> 144f
            else -> 136f
        }
        return statusBarHeightPx() + dp(extra)
    }

    private fun replyExtraDp(): Float {
        val len = typewriterFull.length
        if (len == 0 || replyText?.visibility != View.VISIBLE) return 0f
        val lines = min(6, max(1, (len + 21) / 22))
        return lines * 22f
    }

    private fun expandedHeightPx(): Int {
        val width = max(dp(168f), screenWidthPx() - dp(48f))
        val cap = max(dp(100f), screenHeightPx() - statusBarHeightPx() - keyboardHeightPx)
        val box = expandedBox ?: return dp(112f)
        box.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(cap, View.MeasureSpec.AT_MOST),
        )
        return box.measuredHeight
    }

    // ------------------------------------------------------------ show / hide

    private fun showWindows() {
        if (rootView != null && !visible) teardownWindows()
        ensureWindows()
        visible = true
        val veil = veilView ?: return
        val root = rootView ?: return
        veil.alpha = 0f
        root.alpha = 0f
        root.translationY = -dpF(8f)
        root.scaleX = if (mode == UiMode.COMPACT) 0.68f else 1f
        veil.animate().alpha(1f).setDuration(280)
            .setInterpolator(PathInterpolator(0.22f, 1f, 0.36f, 1f)).start()
        root.animate().alpha(1f).translationY(0f).scaleX(1f).setDuration(320)
            .setInterpolator(PathInterpolator(0.22f, 1f, 0.36f, 1f)).start()
        waveform?.startLoop()
    }

    private fun hideWindows() {
        if (!visible) return
        hideKeyboard()
        handler.removeCallbacks(typewriterTick)
        val generation = ++hideGeneration
        val finish = {
            guarded { if (generation == hideGeneration) teardownWindows() }
        }
        visible = false
        cancelMorph()
        val root = rootView
        val veil = veilView
        if (root == null || veil == null) {
            finish()
            return
        }
        compactBox?.isEnabled = false
        root.animate().alpha(0f).translationY(-dpF(4f)).setDuration(220)
            .setInterpolator(PathInterpolator(0.4f, 0f, 1f, 1f)).start()
        veil.animate().alpha(0f).setDuration(320)
            .setInterpolator(PathInterpolator(0.4f, 0f, 1f, 1f))
            .withEndAction { finish() }.start()
        // Safety: never leave a ghost window if the animator is interrupted.
        handler.postDelayed({ if (!visible) finish() }, 450)
    }

    private fun animateVeil(targetHeight: Int, chat: Float) {
        val veil = veilView ?: return
        val params = veilParams ?: return
        val fromH = params.height
        val fromBoost = veil.chatBoost
        if (fromH == targetHeight && fromBoost == chat) return
        veilAnimator?.cancel()
        veilAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 300
            interpolator = PathInterpolator(0.22f, 1f, 0.36f, 1f)
            addUpdateListener { anim ->
                guarded {
                    val f = anim.animatedValue as Float
                    params.height = (fromH + (targetHeight - fromH) * f).toInt()
                    veil.chatBoost = fromBoost + (chat - fromBoost) * f
                    windowManager.updateViewLayout(veil, params)
                }
            }
            start()
        }
    }

    // ------------------------------------------------------------ interaction

    private fun debounced(): Boolean {
        val now = SystemClock.uptimeMillis()
        if (now - lastClickAtMs < 280) return true
        lastClickAtMs = now
        return false
    }

    private fun onCompactTap() {
        guarded {
            if (debounced()) return@guarded
            compactBox?.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            val phase = ControlGate.snapshot().phase
            if (mode != UiMode.COMPACT || morphAnimator?.isRunning == true) return@guarded
            if (phase == ControlGate.Phase.PAUSED || phase == ControlGate.Phase.STOPPED) {
                ControlGate.resumeLocally()
                return@guarded
            }
            ControlGate.pause()
            if (ControlGate.snapshot().phase != ControlGate.Phase.PAUSED) return@guarded
            expandToInput()
        }
    }

    private fun onCompactLongPress(): Boolean {
        runCatching {
            compactBox?.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            ControlGate.stop()
            render(ControlGate.snapshot())
        }.onFailure { fuse(it) }
        return true
    }

    private fun onStopTap() {
        guarded {
            if (debounced()) return@guarded
            stopBtn?.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            ControlGate.stop()
            collapseExpanded()
        }
    }

    private fun onContinueTap() {
        guarded {
            if (debounced()) return@guarded
            continueBtn?.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            val phase = ControlGate.snapshot().phase
            // Only the user on this device clears pause/stop.
            if (phase == ControlGate.Phase.PAUSED || phase == ControlGate.Phase.STOPPED) {
                ControlGate.resumeLocally()
            }
            collapseExpanded()
        }
    }

    private fun expandToInput() {
        val useActivity = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(PREF_INPUT_ACTIVITY, false)
        if (useActivity) {
            openInputViaActivity()
            return
        }
        mode = UiMode.INPUT
        inputRowView?.visibility = View.VISIBLE
        replyText?.visibility = View.GONE
        errorText?.visibility = View.GONE
        morphToExpanded {
            focusInput()
        }
        updateExpandedHeader(ControlGate.snapshot())
    }

    private fun morphToExpanded(onDone: () -> Unit = {}) {
        ensureWindows()
        if (!visible) showWindows()
        val root = rootView ?: return
        val params = rootParams ?: return
        val compact = compactBox ?: return
        val expanded = expandedBox ?: return
        expanded.visibility = View.VISIBLE
        expanded.alpha = 0f
        expanded.translationY = dpF(6f)
        compact.visibility = View.VISIBLE
        animateVeil(veilHeightFor(ControlGate.snapshot()), chat = 1f)

        val fromW = params.width
        val fromH = if (params.height < 0) root.height else params.height
        val fromY = params.y
        val toW = max(dp(168f), screenWidthPx() - dp(48f))
        val toH = expandedHeightPx()
        val toY = statusBarHeightPx()
        cancelMorph()
        morphAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 420
            interpolator = PathInterpolator(0.65f, 0f, 0.35f, 1f)
            addUpdateListener { anim ->
                guarded {
                    val f = anim.animatedValue as Float
                    params.width = (fromW + (toW - fromW) * f).toInt()
                    params.height = (fromH + (toH - fromH) * f).toInt()
                    params.y = (fromY + (toY - fromY) * f).toInt()
                    compact.alpha = 1f - f
                    compact.scaleX = 1f + f * (toW / dpF(112f) - 1f)
                    waveform?.scaleY = max(0.08f, 1f - 2f * f)
                    waveform?.translationY = dpF(24f) * f
                    expanded.alpha = f
                    expanded.translationY = dpF(6f) * (1f - f)
                    windowManager.updateViewLayout(root, params)
                }
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    guarded {
                        compact.visibility = View.GONE
                        compact.alpha = 1f
                        compact.scaleX = 1f
                        expanded.alpha = 1f
                        expanded.translationY = 0f
                        onDone()
                        resizeExpanded()
                    }
                }
            })
            start()
        }
    }

    private fun collapseExpanded() {
        if (mode == UiMode.COMPACT) {
            render(ControlGate.snapshot())
            return
        }
        mode = UiMode.COMPACT
        handler.removeCallbacks(dismissReply)
        hideKeyboard()
        handler.removeCallbacks(typewriterTick)
        val root = rootView ?: return
        val params = rootParams ?: return
        val compact = compactBox ?: return
        val expanded = expandedBox ?: return
        compact.visibility = View.VISIBLE
        compact.alpha = 0f
        compact.scaleX = 1f
        waveform?.scaleY = 1f
        waveform?.translationY = 0f
        animateVeil(veilHeightFor(ControlGate.snapshot()), chat = 0f)
        val fromW = params.width
        val fromH = if (params.height < 0) root.height else params.height
        val fromY = params.y
        val toW = dp(168f)
        val toH = dp(88f)
        val toY = statusBarHeightPx() + dp(2f)
        cancelMorph()
        morphAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 320
            interpolator = PathInterpolator(0.4f, 0f, 1f, 1f)
            addUpdateListener { anim ->
                guarded {
                    val f = anim.animatedValue as Float
                    params.width = (fromW + (toW - fromW) * f).toInt()
                    params.height = (fromH + (toH - fromH) * f).toInt()
                    params.y = (fromY + (toY - fromY) * f).toInt()
                    expanded.alpha = 1f - f
                    compact.alpha = f
                    windowManager.updateViewLayout(root, params)
                }
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    guarded {
                        expanded.visibility = View.GONE
                        expanded.alpha = 0f
                        compact.alpha = 1f
                        setFocusable(false)
                        render(ControlGate.snapshot())
                    }
                }
            })
            start()
        }
    }

    // Let WindowManager track actual line wrapping, font scale and IME resizing.
    private fun resizeExpanded() {
        val root = rootView ?: return
        val params = rootParams ?: return
        if (mode == UiMode.COMPACT) return
        animateVeil(veilHeightFor(ControlGate.snapshot()), chat = 1f)
        if (compactBox?.visibility == View.GONE) {
            params.height = WindowManager.LayoutParams.WRAP_CONTENT
            windowManager.updateViewLayout(root, params)
        }
    }

    // ------------------------------------------------------------------ input

    private fun setFocusable(focusable: Boolean) {
        val root = rootView ?: return
        val params = rootParams ?: return
        params.flags = if (focusable) {
            params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
        } else {
            params.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        }
        params.softInputMode = if (focusable) {
            WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE or
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        } else {
            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        }
        windowManager.updateViewLayout(root, params)
    }

    private fun focusInput() {
        runCatching {
            setFocusable(true)
            val edit = inputEdit ?: return
            edit.requestFocus()
            handler.postDelayed({
                runCatching {
                    if (!started || mode != UiMode.INPUT || inputEdit !== edit) return@postDelayed
                    val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE)
                        as InputMethodManager
                    val shown = imm.showSoftInput(edit, InputMethodManager.SHOW_IMPLICIT)
                    if (!shown) {
                        errorText?.text = context.getString(R.string.siri_keyboard_failed)
                        errorText?.visibility = View.VISIBLE
                        resizeExpanded()
                    }
                }.onFailure(::fuse)
            }, 80)
        }.onFailure { fuse(it) }
    }

    private fun hideKeyboard() {
        runCatching {
            val edit = inputEdit ?: return
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE)
                as InputMethodManager
            imm.hideSoftInputFromWindow(edit.windowToken, 0)
            edit.clearFocus()
        }
    }

    private fun onSendTap() = guarded { sendInput() }

    private fun sendInput() {
        if (mode != UiMode.INPUT) return
        val edit = inputEdit ?: return
        val text = edit.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) return
        runCatching {
            sendBtn?.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            val json = SiriLogic.userMessageJson(
                UUID.randomUUID().toString(), text, System.currentTimeMillis(),
            )
            val sent = runCatching { ReverseConnectionService.getInstance()?.sendText(json) == true }.getOrDefault(false)
            if (!sent) {
                errorText?.text = context.getString(R.string.siri_send_failed)
                errorText?.visibility = View.VISIBLE
                resizeExpanded()
                return
            }
            errorText?.visibility = View.GONE
            edit.setText("")
            collapseExpanded()
        }.onFailure { fuse(it) }
    }

    // ------------------------------------------------------------------ reply

    private fun onReply(rawText: String) {
        val text = SiriLogic.truncateReply(rawText)
        if (text.isEmpty()) return
        if (!visible) showWindows()
        handler.removeCallbacks(dismissReply)
        if (mode != UiMode.INPUT) inputRowView?.visibility = View.GONE
        errorText?.visibility = View.GONE
        typewriterFull = text
        typewriterShown = 0
        replyText?.maxLines = if (mode == UiMode.INPUT) 2 else 6
        replyText?.text = ""
        replyText?.visibility = View.VISIBLE
        handler.removeCallbacks(typewriterTick)
        if (mode == UiMode.COMPACT) {
            mode = UiMode.REPLY
            morphToExpanded()
        } else {
            resizeExpanded()
        }
        updateExpandedHeader(ControlGate.snapshot())
        handler.postDelayed(typewriterTick, 120)
    }
}
