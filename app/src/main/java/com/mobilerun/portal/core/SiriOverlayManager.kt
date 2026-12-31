package com.mobilerun.portal.core

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.TimeInterpolator
import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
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
import android.view.animation.LinearInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.mobilerun.portal.R
import com.mobilerun.portal.core.SiriLogic.WAVE_HEIGHT_DP
import com.mobilerun.portal.core.SiriLogic.WAVE_WIDTH_DP
import com.mobilerun.portal.service.ReverseConnectionService
import com.mobilerun.portal.ui.SiriInputActivity
import java.util.UUID
import kotlin.math.max
import kotlin.math.min

private const val COMPACT_WIDTH_DP = WAVE_WIDTH_DP + 16f
private const val COMPACT_HEIGHT_DP = WAVE_HEIGHT_DP + 28f

/** Three continuous, tapered paths. All geometry below is in dp relative to the centre. */
class WaveformView(context: Context, private val fail: (Throwable) -> Unit) : View(context) {
    private companion object {
        const val SEGMENTS = 80
        const val RADIUS = SiriLogic.MARBLE_RADIUS_DP
    }

    private val motion = SiriLogic.RibbonMotion()
    private val hidden: Boolean
        get() = isAttachedToWindow && (!isShown || windowVisibility != VISIBLE)

    var mode: SiriWaveMode
        get() = motion.mode
        set(value) {
            if (motion.mode == value) return
            motion.mode = value
            if (hidden) motion.settle()
            startLoop()
            invalidate()
        }

    private var looping = false
    private var lastFrameNs = 0L
    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            runCatching {
                if (!looping) return
                val dt = if (lastFrameNs == 0L) 0f else {
                    ((frameTimeNanos - lastFrameNs) / 1_000_000f).coerceIn(0f, 100f)
                }
                lastFrameNs = frameTimeNanos
                val enabled = ValueAnimator.areAnimatorsEnabled()
                if (enabled) motion.advance(dt) else motion.settle()
                invalidate()
                if (enabled && motion.needsFrame) {
                    Choreographer.getInstance().postFrameCallback(this)
                } else {
                    stopLoop()
                }
            }.onFailure(fail)
        }
    }

    fun pulse() {
        if (hidden) return
        motion.pulse()
        startLoop()
    }

    fun startLoop() {
        if (looping || !isAttachedToWindow || hidden) return
        if (!ValueAnimator.areAnimatorsEnabled()) {
            motion.settle()
            invalidate()
            return
        }
        if (!motion.needsFrame) return
        looping = true
        lastFrameNs = 0L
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
        runCatching {
            if (isVisible) {
                startLoop()
            } else {
                stopLoop()
                // Compact is hidden partway through the input transition. Don't reveal a half-fold.
                motion.settle()
                invalidate()
            }
        }.onFailure(fail)
    }

    override fun onDetachedFromWindow() {
        runCatching { stopLoop() }.onFailure(fail)
        super.onDetachedFromWindow()
    }

    /** Increased during window and panel transitions, independently of the motion clock. */
    var softness = 0f
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    private val density = resources.displayMetrics.density
    private val sampleX = FloatArray(SEGMENTS + 1) { 2f * it / SEGMENTS - 1f }
    private val taper = FloatArray(sampleX.size) { SiriLogic.spindle(sampleX[it]) }
    private val pulseSamples = FloatArray(sampleX.size)
    private val centres = FloatArray(sampleX.size)
    private val band = Path()
    private val middle = Path()
    private val core = Path()
    private val matrix = Matrix()
    private fun gradients(core: Boolean) = Array(SiriLogic.ribbons.size) {
        LinearGradient(0f, 0f, 1f, 0f, SiriLogic.spectrumStops(core), null, Shader.TileMode.CLAMP)
    }
    private val bodyGradients = gradients(core = false)
    private val coreGradients = gradients(core = true)
    private val silk = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL_AND_STROKE
        strokeJoin = Paint.Join.ROUND
    }
    private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val sweep = LinearGradient(
        -1f, 0f, 1f, 0f,
        intArrayOf(0x003096FF, 0x632794FF, 0xD050DFEC.toInt(), 0x557646F9, 0x007646F9),
        null, Shader.TileMode.CLAMP,
    )
    private val sweepPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { shader = sweep }

    private fun halo(inner: Int, outer: Int) = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG).apply {
        shader = RadialGradient(
            0f, 0f, WAVE_HEIGHT_DP / 2f,
            intArrayOf(inner, outer, outer and 0xFFFFFF),
            floatArrayOf(0f, 0.62f, 1f), Shader.TileMode.CLAMP,
        )
    }

    private val openingHalo = halo(0x1428206F, 0x603D4EDD)
    private val completionHalo = halo(0x242CE890, 0x9A0ACC87.toInt())
    private val errorHalo = halo(0x62920730, 0x50AC0530)

    override fun onDraw(canvas: Canvas) {
        runCatching { drawContent(canvas) }.onFailure(fail)
    }

    private fun drawContent(canvas: Canvas) {
        super.onDraw(canvas)
        val opacity = motion.opacity
        if (opacity <= 0f || width == 0 || height == 0) return
        val save = canvas.save()
        canvas.translate(width / 2f, height / 2f)
        val scale = min(density, min(width / COMPACT_WIDTH_DP, height / WAVE_HEIGHT_DP))
        canvas.scale(scale, scale)
        canvas.translate(motion.errorShiftDp, 0f)
        val travel = motion.transition
        val breath = 1f + 0.042f * travel - 0.035f * motion.waitingBreath
        canvas.scale(breath, breath)
        drawAtmosphere(canvas, opacity, travel)

        for (i in sampleX.indices) pulseSamples[i] = motion.pulseAt(sampleX[i])
        for (index in SiriLogic.ribbons.indices) drawRibbon(canvas, index, opacity, travel)
        canvas.restoreToCount(save)
    }

    private fun drawAtmosphere(canvas: Canvas, opacity: Float, travel: Float) {
        val p = SiriLogic.clamp01(motion.progress)
        val shell = (1f - SiriLogic.ease(p / 0.42f)) * opacity
        if (shell > 0f) {
            // Uniform translucent depth and a single faint contour. Nothing specular.
            val radius = RADIUS + 6f * SiriLogic.ease(p / 0.52f)
            fill.color = 0xFF0A1025.toInt()
            fill.alpha = (64f * shell).toInt()
            canvas.drawCircle(0f, 0f, radius, fill)
            ring(canvas, radius, 0xFF92A0BB.toInt(), 0.23f * shell, 0.7f)
        }
        if (travel > 0f) {
            val light = travel * opacity
            drawHalo(canvas, openingHalo, light)
            ring(canvas, 22f + 8f * p, 0xFF627EFF.toInt(), 0.32f * light, 1.25f - 0.75f * p)
        }
        val error = motion.amount(SiriWaveMode.ERROR)
        if (error > 0f) drawHalo(canvas, errorHalo, error * opacity)
        if (motion.bloom > 0f) drawHalo(canvas, completionHalo, opacity * motion.bloom)
        if (motion.ringAlpha > 0f) {
            val wave = motion.ringProgress
            val radius = 17f + 14f * wave
            val light = motion.ringAlpha * opacity
            ring(canvas, radius, 0xFF1DEA9D.toInt(), 0.18f * light, 4f)
            ring(canvas, radius, 0xFFF0C769.toInt(), 0.64f * light, 1.35f - 0.88f * wave)
        }
    }

    private fun drawHalo(canvas: Canvas, paint: Paint, alpha: Float) {
        paint.alpha = (255f * alpha).toInt()
        canvas.drawCircle(0f, 0f, WAVE_HEIGHT_DP / 2f, paint)
    }

    private fun ring(canvas: Canvas, radius: Float, color: Int, alpha: Float, width: Float) {
        outline.color = color
        outline.alpha = (255f * alpha).toInt()
        outline.strokeWidth = width
        canvas.drawCircle(0f, 0f, radius, outline)
    }

    private fun trace(path: Path, span: Float, halfWidth: Float) {
        path.rewind()
        path.moveTo(-span, centres[0])
        for (i in 1..SEGMENTS) path.lineTo(sampleX[i] * span, centres[i] - taper[i] * halfWidth)
        for (i in SEGMENTS - 1 downTo 0) path.lineTo(sampleX[i] * span, centres[i] + taper[i] * halfWidth)
        path.close()
    }

    private fun drawRibbon(canvas: Canvas, index: Int, opacity: Float, travel: Float) {
        val ribbon = SiriLogic.ribbons[index]
        val open = SiriLogic.ribbonProgress(motion.progress, index)
        val span = SiriLogic.halfSpanDp(ribbon, open)
        val width = SiriLogic.halfWidthDp(ribbon, open)
        // Allow the span to overshoot. Keep vertical excursions inside the drawing area.
        val shape = SiriLogic.clamp01(open)
        for (i in sampleX.indices) {
            centres[i] = SiriLogic.ribbonYDp(
                ribbon, sampleX[i], shape, motion.phaseSec, motion.speed, pulseSamples[i],
            )
        }
        trace(band, span, width)
        trace(middle, span, 0.66f * width)
        trace(core, span, 0.29f * width)

        val drift = SiriLogic.colorDrift(ribbon, motion.colorSec)
        val shaderWidth = 3f * span
        matrix.setScale(shaderWidth, 1f)
        matrix.postTranslate(-shaderWidth * (0.5f + drift), 0f)
        val bodyShader = bodyGradients[index]
        val coreShader = coreGradients[index]
        bodyShader.setLocalMatrix(matrix)
        coreShader.setLocalMatrix(matrix)

        val front = index == SiriLogic.ribbons.lastIndex
        val alpha = opacity * if (front) 1f else 0.78f
        val tint = motion.tint
        val tone = Color.alpha(tint) / 255f
        val middleColor = SiriLogic.spectrumColor(0.5f, drift, core = true)
        glow.color = SiriLogic.mixColor(middleColor, tint, tone)
        // Two translucent widths give the out-of-focus silhouette without a blur pass.
        val haze = softness + 0.45f * travel + if (front) 0f else 0.12f
        val radiance = alpha * (1f - motion.amount(SiriWaveMode.STOPPED))
        glow.alpha = ((13f + 20f * haze) * radiance).toInt()
        glow.strokeWidth = 3.5f + 3.5f * shape + 7f * haze
        canvas.drawPath(band, glow)
        glow.alpha = ((28f + 32f * haze) * radiance).toInt()
        glow.strokeWidth = 1.5f + 2.8f * haze
        canvas.drawPath(band, glow)

        val flash = travel * alpha * (1f - 0.65f * tone)
        if (flash > 0f) {
            val shift = 0.82f * travel
            val save = canvas.save()
            canvas.translate(-0.5f * shift, -shift)
            fill.color = 0xFF2446FF.toInt()
            fill.alpha = (94f * flash).toInt()
            canvas.drawPath(band, fill)
            canvas.translate(shift, 2f * shift)
            fill.color = 0xFFDD1645.toInt()
            fill.alpha = (76f * flash).toInt()
            canvas.drawPath(band, fill)
            canvas.restoreToCount(save)
        }

        val focus = alpha * (1f - 0.74f * softness)
        val edgeTint = SiriLogic.mixColor(0xFF040619.toInt(), tint, 0.44f)
        drawLayer(canvas, band, bodyShader, focus, edgeTint, tone)
        drawLayer(canvas, middle, coreShader, focus * 0.46f, tint, tone)
        drawLayer(canvas, core, coreShader, focus * (1f - 0.8f * softness), tint, tone)
        if (flash > 0f) {
            matrix.setScale(0.44f * span, 1f)
            matrix.postTranslate((shape - 0.5f) * 2.9f * span, 0f)
            sweep.setLocalMatrix(matrix)
            sweepPaint.alpha = (178f * flash).toInt()
            canvas.drawPath(band, sweepPaint)
        }
    }

    private fun drawLayer(
        canvas: Canvas, path: Path, shader: Shader, alpha: Float, tint: Int, tone: Float,
    ) {
        // Compensate for SRC_OVER so the two draws have the same total opacity throughout.
        val overlay = alpha * tone
        if (tone < 1f) {
            silk.shader = shader
            silk.alpha = (255f * (alpha - overlay) / (1f - overlay)).toInt()
            canvas.drawPath(path, silk)
        }
        if (overlay > 0f) {
            fill.color = tint
            fill.alpha = (255f * overlay).toInt()
            canvas.drawPath(path, fill)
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
 *  - Interactive window: only as big as the current hot zone (256x92dp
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
    private var presenceAnimator: ValueAnimator? = null
    private val linear = LinearInterpolator()
    private val panelSpring = TimeInterpolator { t -> SiriLogic.springFraction(t * t) }
    private val boundedSpring = TimeInterpolator { t -> SiriLogic.clamp01(panelSpring.getInterpolation(t)) }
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

    private fun compactWidthPx(): Int = min(dp(COMPACT_WIDTH_DP), screenWidthPx())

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
            compactWidthPx(), dp(COMPACT_HEIGHT_DP),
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
        runCatching { presenceAnimator?.cancel() }
        presenceAnimator = null
        runCatching { replyText?.animate()?.cancel() }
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

        // The entire compact window is the tap/long-press target.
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
            addView(
                wave,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(WAVE_HEIGHT_DP)),
            )
            addView(
                status,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(4f) },
            )
            setOnClickListener { onCompactTap() }
            setOnLongClickListener { onCompactLongPress() }
        }
        compactBox = compact
        root.addView(
            compact,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                dp(COMPACT_HEIGHT_DP),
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
        // Retarget before the pulse, including the first action after a pause or stall.
        updateCompact(snap)
        if (snap.lastActionAtMs > lastActionAtMs) {
            lastActionAtMs = snap.lastActionAtMs
            if (waveform?.mode == SiriWaveMode.WORKING) waveform?.pulse()
        }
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
        val waveMode = waveModeFor(snap)
        waveform?.mode = waveMode
        val text = when {
            waveMode == SiriWaveMode.STALLED -> context.getString(R.string.siri_stalled)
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
                tv.animate().alpha(1f).translationY(0f).setDuration(240)
                    .setInterpolator(boundedSpring).start()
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

    private fun updateSoftness() {
        waveform?.softness = 1f - (rootView?.alpha ?: 1f) * (compactBox?.alpha ?: 1f)
    }

    private fun animatePresence(root: View, entering: Boolean) {
        presenceAnimator?.cancel()
        val fromAlpha = root.alpha
        val fromScale = root.scaleX
        val fromY = root.translationY
        val toScale = if (entering) 1f else 0.85f
        val toY = if (entering) 0f else -dpF(5f)
        presenceAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = if (entering) 480 else 320
            interpolator = linear
            addUpdateListener { anim ->
                guarded {
                    val t = anim.animatedFraction
                    val spring = SiriLogic.springFraction(if (entering) t else t * t)
                    val fade = SiriLogic.ease(if (entering) t * 1.65f else t * 1.12f)
                    root.alpha = SiriLogic.lerp(fromAlpha, if (entering) 1f else 0f, fade)
                    root.scaleX = SiriLogic.lerp(fromScale, toScale, spring)
                    root.scaleY = root.scaleX
                    root.translationY = SiriLogic.lerp(fromY, toY, spring)
                    updateSoftness()
                }
            }
            start()
        }
    }

    private fun showWindows() {
        // A new action may arrive during the short IDLE fade. Keep the live spring and its velocity.
        val returning = rootView != null && !visible && mode == UiMode.COMPACT &&
            expandedBox?.visibility == View.GONE && compactBox?.visibility == View.VISIBLE
        if (returning) {
            hideGeneration++
            veilView?.animate()?.cancel()
            compactBox?.isEnabled = true
        } else if (rootView != null && !visible) {
            teardownWindows()
        }
        ensureWindows()
        visible = true
        val veil = veilView ?: return
        val root = rootView ?: return
        if (!returning) {
            veil.alpha = 0f
            root.alpha = 0f
            root.translationY = -dpF(7f)
            root.scaleX = 0.82f
            root.scaleY = 0.82f
        }
        veil.animate().alpha(1f).setDuration(380).setInterpolator(boundedSpring).start()
        animatePresence(root, entering = true)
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
        animatePresence(root, entering = false)
        veil.animate().alpha(0f).setDuration(360)
            .setInterpolator(boundedSpring)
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
            duration = 380
            interpolator = boundedSpring
            addUpdateListener { anim ->
                guarded {
                    val f = anim.animatedFraction
                    val height = (fromH + (targetHeight - fromH) * f).toInt()
                    veil.chatBoost = fromBoost + (chat - fromBoost) * f
                    if (height != params.height) {
                        params.height = height
                        windowManager.updateViewLayout(veil, params)
                    }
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

    private fun updatePanelBounds(
        root: View, params: WindowManager.LayoutParams, width: Int, height: Int, y: Int,
    ) {
        // During spring settling, transforms still change after the hot zone has reached its bounds.
        if (params.width == width && params.height == height && params.y == y) return
        params.width = width
        params.height = height
        params.y = y
        windowManager.updateViewLayout(root, params)
    }

    private fun morphToExpanded(onDone: () -> Unit = {}) {
        ensureWindows()
        if (!visible) showWindows()
        val root = rootView ?: return
        val params = rootParams ?: return
        val compact = compactBox ?: return
        val expanded = expandedBox ?: return
        if (expanded.visibility != View.VISIBLE) {
            expanded.alpha = 0f
            expanded.translationY = dpF(9f)
            expanded.scaleX = 0.90f
            expanded.scaleY = 0.90f
        }
        expanded.visibility = View.VISIBLE
        val panelAlpha = expanded.alpha
        val panelY = expanded.translationY
        val panelScale = expanded.scaleX
        val compactAlpha = compact.alpha
        val compactScale = compact.scaleX
        val waveScale = waveform?.scaleY ?: 1f
        val waveY = waveform?.translationY ?: 0f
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
            duration = 480
            interpolator = panelSpring
            addUpdateListener { anim ->
                guarded {
                    val spring = anim.animatedFraction
                    // Only the visual transforms rebound. Never grow the interactive window past its target.
                    val f = SiriLogic.clamp01(spring)
                    compact.alpha = compactAlpha * (1f - f)
                    compact.scaleX = SiriLogic.lerp(compactScale, toW / dpF(WAVE_WIDTH_DP), f)
                    // Preserve the old 3.2 dp fold and its centre at y = 44 dp.
                    waveform?.scaleY = SiriLogic.lerp(waveScale, 3.2f / WAVE_HEIGHT_DP, f * f)
                    waveform?.translationY = SiriLogic.lerp(waveY, dpF(44f - WAVE_HEIGHT_DP / 2f), f)
                    updateSoftness()
                    expanded.alpha = SiriLogic.lerp(panelAlpha, 1f, f)
                    expanded.translationY = panelY * (1f - spring)
                    expanded.scaleX = SiriLogic.lerp(panelScale, 1f, spring)
                    expanded.scaleY = expanded.scaleX
                    updatePanelBounds(
                        root, params, (fromW + (toW - fromW) * f).toInt(),
                        (fromH + (toH - fromH) * f).toInt(), (fromY + (toY - fromY) * f).toInt(),
                    )
                }
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    guarded {
                        compact.visibility = View.GONE
                        compact.alpha = 1f
                        compact.scaleX = 1f
                        compact.scaleY = 1f
                        expanded.alpha = 1f
                        expanded.translationY = 0f
                        expanded.scaleX = 1f
                        expanded.scaleY = 1f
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
        if (compact.visibility != View.VISIBLE) {
            compact.alpha = 0f
            compact.scaleX = 0.9f
            compact.scaleY = 0.9f
            waveform?.scaleY = 1f
            waveform?.translationY = 0f
            compact.visibility = View.VISIBLE
        }
        val compactAlpha = compact.alpha
        val compactX = compact.scaleX
        val compactY = compact.scaleY
        val waveScale = waveform?.scaleY ?: 1f
        val waveY = waveform?.translationY ?: 0f
        val panelAlpha = expanded.alpha
        val panelScale = expanded.scaleX
        val panelY = expanded.translationY
        animateVeil(veilHeightFor(ControlGate.snapshot()), chat = 0f)
        val fromW = params.width
        val fromH = if (params.height < 0) root.height else params.height
        val fromY = params.y
        val toW = compactWidthPx()
        val toH = dp(COMPACT_HEIGHT_DP)
        val toY = statusBarHeightPx() + dp(2f)
        cancelMorph()
        morphAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 380
            interpolator = panelSpring
            addUpdateListener { anim ->
                guarded {
                    val spring = anim.animatedFraction
                    val f = SiriLogic.clamp01(spring)
                    expanded.alpha = panelAlpha * (1f - f)
                    expanded.scaleX = SiriLogic.lerp(panelScale, 0.94f, spring)
                    expanded.scaleY = expanded.scaleX
                    expanded.translationY = SiriLogic.lerp(panelY, dpF(6f), spring)
                    compact.alpha = SiriLogic.lerp(compactAlpha, 1f, f)
                    compact.scaleX = SiriLogic.lerp(compactX, 1f, spring)
                    compact.scaleY = SiriLogic.lerp(compactY, 1f, spring)
                    waveform?.scaleY = SiriLogic.lerp(waveScale, 1f, f)
                    waveform?.translationY = waveY * (1f - f)
                    updateSoftness()
                    updatePanelBounds(
                        root, params, (fromW + (toW - fromW) * f).toInt(),
                        (fromH + (toH - fromH) * f).toInt(), (fromY + (toY - fromY) * f).toInt(),
                    )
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
            // A reply inside an already open panel has no parent transition of its own.
            replyText?.let { reply ->
                reply.animate().cancel()
                reply.translationY = dpF(7f)
                reply.scaleX = 0.96f
                reply.scaleY = 0.96f
                reply.animate().translationY(0f).scaleX(1f).scaleY(1f)
                    .setInterpolator(panelSpring).setDuration(440).start()
            }
            resizeExpanded()
        }
        updateExpandedHeader(ControlGate.snapshot())
        handler.postDelayed(typewriterTick, 120)
    }
}
