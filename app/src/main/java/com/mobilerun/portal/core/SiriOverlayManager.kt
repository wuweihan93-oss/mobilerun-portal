package com.mobilerun.portal.core

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.TimeInterpolator
import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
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
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewTreeObserver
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
import com.mobilerun.portal.core.SiriLogic.COMPACT_HEIGHT_DP
import com.mobilerun.portal.core.SiriLogic.COMPACT_WIDTH_DP
import com.mobilerun.portal.core.SiriLogic.STATUS_GAP_DP
import com.mobilerun.portal.core.SiriLogic.WAVE_HEIGHT_DP
import com.mobilerun.portal.core.SiriLogic.WAVE_WIDTH_DP
import com.mobilerun.portal.service.ReverseConnectionService
import com.mobilerun.portal.ui.SiriInputActivity
import java.util.UUID
import kotlin.math.max
import kotlin.math.min

/** Three continuous, tapered paths. All geometry below is in dp relative to the centre. */
class WaveformView(
    context: Context,
    private val fail: (Throwable) -> Unit,
    private val onExitAlpha: (Float) -> Unit,
) : View(context) {
    private companion object {
        const val SEGMENTS = 80
        const val MESH_COLUMNS = 48
        const val MESH_ROWS = 8
        const val TEXTURE_SIZE = 256
    }

    private val motion = SiriLogic.RibbonMotion()
    private val hidden: Boolean
        get() = isAttachedToWindow && (!isShown || windowVisibility != VISIBLE)

    val mode: SiriWaveMode get() = motion.mode

    fun retarget(value: SiriWaveMode, newCompletion: Boolean) {
        if (mode == value && !newCompletion) return
        // Never charge the time spent holding a check to the first frame of a new task.
        if (looping && (newCompletion || motion.holdRemainingMs > 0f || motion.restingBall)) stopLoop()
        if (newCompletion) motion.beginCompletion() else motion.mode = value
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
                val dt = ((frameTimeNanos - lastFrameNs) / 1_000_000f).coerceAtLeast(0f)
                // Every second / third / fourth vsync on 60 / 90 / 120 Hz panels.
                // Integrate the whole interval so the beat doesn't change with refresh rate.
                if (motion.restingBall && dt < 30f) {
                    Choreographer.getInstance().postFrameCallback(this)
                    return
                }
                lastFrameNs = frameTimeNanos
                val enabled = ValueAnimator.areAnimatorsEnabled()
                val previousExit = motion.exit
                if (enabled) {
                    motion.advance(if (mode == SiriWaveMode.DONE) dt else min(dt, 100f))
                } else {
                    motion.settle()
                }
                if (previousExit != motion.exit) onExitAlpha(1f - motion.exit)
                invalidate()
                when {
                    !enabled -> stopLoop()
                    motion.holdRemainingMs > 0f -> Choreographer.getInstance()
                        .postFrameCallbackDelayed(this, motion.holdRemainingMs.toLong())
                    // Skip early vsyncs on fast panels. Leave a frame of scheduling
                    // margin and let the timestamp check above select the actual vsync.
                    motion.restingBall -> Choreographer.getInstance().postFrameCallbackDelayed(this, 15L)
                    motion.needsFrame -> Choreographer.getInstance().postFrameCallback(this)
                    else -> stopLoop()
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
        lastFrameNs = System.nanoTime()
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
    private val samples = SiriLogic.RibbonSamples(SEGMENTS)
    private val outerGlow = Path()
    private val innerGlow = Path()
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
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG)
    private val shellPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val shellBounds = RectF()
    private val mesh = FloatArray(2 * (MESH_COLUMNS + 1) * (MESH_ROWS + 1))

    // Leave a texel of transparent padding for bilinear filtering at the silhouette.
    private val shell = Bitmap.createBitmap(TEXTURE_SIZE, TEXTURE_SIZE, Bitmap.Config.ARGB_8888).apply {
        val centre = TEXTURE_SIZE / 2f
        val radius = centre - 1f
        val canvas = Canvas(this)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
        paint.color = SiriLogic.MARBLE_INK
        canvas.drawCircle(centre, centre, radius, paint)
        paint.alpha = 255
        paint.shader = RadialGradient(
            centre, centre, radius, SiriLogic.rimColors(), SiriLogic.rimStops(), Shader.TileMode.CLAMP,
        )
        canvas.drawCircle(centre, centre, radius, paint)
    }
    private val errorHalo = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG).apply {
        shader = RadialGradient(
            0f, 0f, WAVE_HEIGHT_DP / 2f,
            intArrayOf(0x62920730, 0x50AC0530, 0x00AC0530),
            floatArrayOf(0f, 0.62f, 1f), Shader.TileMode.CLAMP,
        )
    }

    override fun onDraw(canvas: Canvas) {
        runCatching { drawContent(canvas) }.onFailure(fail)
    }

    private fun drawContent(canvas: Canvas) {
        super.onDraw(canvas)
        val opacity = motion.opacity
        if (opacity <= 0f || width == 0 || height == 0) return
        val save = canvas.save()
        canvas.translate(width / 2f, height / 2f)
        val scaleY = SiriLogic.drawingScaleY(width, height, density)
        val scaleX = SiriLogic.lerp(scaleY, min(density, width / COMPACT_WIDTH_DP), motion.twist.open)
        canvas.scale(scaleX, scaleY)
        canvas.translate(motion.errorShiftDp, -3f * motion.exit)
        val breath = motion.finishScale * (1f - 0.035f * motion.waitingBreath)
        canvas.scale(breath, breath)
        if (motion.twist.rim > 0f) drawShell(canvas, opacity)
        val error = motion.amount(SiriWaveMode.ERROR)
        if (error > 0f) {
            errorHalo.alpha = (255f * error * opacity).toInt()
            canvas.drawCircle(0f, 0f, WAVE_HEIGHT_DP / 2f, errorHalo)
        }

        if (motion.joined == 1f) {
            // The three opaque contours now coincide. Keep the front one through the exit.
            drawRibbon(canvas, SiriLogic.ribbons.lastIndex, opacity)
        } else {
            if (motion.twist.open > 0f) {
                for (i in samples.u.indices) samples.pulses[i] = motion.pulseAt(samples.u[i])
            }
            for (index in SiriLogic.ribbons.indices) drawRibbon(canvas, index, opacity)
        }
        canvas.restoreToCount(save)
    }

    private fun drawShell(canvas: Canvas, opacity: Float) {
        val twist = motion.twist
        val padding = TEXTURE_SIZE.toFloat() / (TEXTURE_SIZE - 2)
        shellPaint.alpha = (255f * opacity * twist.rim).toInt()
        if (twist.stretch == 0f) {
            // No mesh upload during the continuous ball animation.
            val w = twist.shellSpanDp * padding
            val h = twist.shellScaleY(0f) * padding
            shellBounds.set(-w, -h, w, h)
            canvas.drawBitmap(shell, null, shellBounds, shellPaint)
            return
        }
        for (column in 0..MESH_COLUMNS) {
            val u = (2f * column / MESH_COLUMNS - 1f) * padding
            val centre = twist.axisDp(u)
            val height = twist.shellScaleY(u)
            for (row in 0..MESH_ROWS) {
                val i = 2 * (row * (MESH_COLUMNS + 1) + column)
                mesh[i] = u * twist.shellSpanDp
                mesh[i + 1] = centre + height * (2f * row / MESH_ROWS - 1f) * padding
            }
        }
        // Only the collapsing rim loses density. The paths stay solid through the pull.
        canvas.drawBitmapMesh(shell, MESH_COLUMNS, MESH_ROWS, mesh, 0, null, 0, shellPaint)
    }

    private fun trace(path: Path, weight: Float, outsetDp: Float = 0f) {
        samples.trace(motion.twist, weight, outsetDp)
        val points = samples.points
        path.rewind()
        path.moveTo(points[0], points[1])
        for (i in 2 until points.size step 2) path.lineTo(points[i], points[i + 1])
        path.close()
    }

    private fun drawRibbon(canvas: Canvas, index: Int, opacity: Float) {
        samples.prepare(motion, index)
        val shape = samples.open
        trace(band, 1f)
        trace(middle, samples.middleWeight)
        trace(core, samples.coreWeight)

        val tint = motion.tint
        val tone = Color.alpha(tint) / 255f
        val drift = samples.drift
        val shaderWidth = samples.shaderWidth
        val bodyShader = bodyGradients[index]
        val coreShader = coreGradients[index]
        if (tone < 1f) {
            matrix.setScale(shaderWidth, 1f)
            matrix.postTranslate(-shaderWidth * (0.5f + drift), 0f)
            bodyShader.setLocalMatrix(matrix)
            coreShader.setLocalMatrix(matrix)
        }

        val front = index == SiriLogic.ribbons.lastIndex
        val alpha = opacity * samples.alpha
        // Taper the haze with the fabric. A constant-width stroke rounds the tips
        // and fills the small gaps between them.
        val haze = softness + 0.24f * motion.twist.torque + if (front) 0f else 0.12f
        val radiance = alpha * (1f - motion.amount(SiriWaveMode.STOPPED)) *
            (1f - motion.joined) * SiriLogic.lerp(0.6f, 1f, shape)
        if (radiance > 0f) {
            val middleColor = SiriLogic.spectrumColor(0.5f, drift, core = true)
            glow.color = SiriLogic.mixColor(middleColor, tint, tone)
            trace(outerGlow, 1f, 1.75f + 1.75f * shape + 3.5f * haze)
            trace(innerGlow, 1f, 0.75f + 1.4f * haze)
            glow.alpha = ((13f + 20f * haze) * radiance).toInt()
            canvas.drawPath(outerGlow, glow)
            glow.alpha = ((28f + 32f * haze) * radiance).toInt()
            canvas.drawPath(innerGlow, glow)
        }

        val focus = alpha * (1f - 0.74f * softness)
        val edgeTint = SiriLogic.mixColor(0xFF040619.toInt(), tint, 0.44f)
        drawLayer(canvas, band, bodyShader, focus, edgeTint, tone)
        drawLayer(canvas, middle, coreShader, focus * 0.46f, tint, tone)
        drawLayer(canvas, core, coreShader, focus * (1f - 0.8f * softness), tint, tone)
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
 * The veil and compact artwork are non-touchable from creation. Only a separate
 * transparent window receives compact taps. During an overlapping remote gesture
 * remove its input channel and clear both visual windows without detaching the
 * animation. In expanded mode the panel itself handles input.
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
    private var completionAtMs: Long? = null
    private var hideGeneration = 0L
    private var lastClickAtMs = 0L
    private var keyboardHeightPx = 0
    private var touchOwner: View? = null
    private val userTouching get() = touchOwner != null
    private val releaseTouch = Runnable { touchOwner = null }
    private var touchView: View? = null
    private val gestureWindow = SiriGestureWindow()
    private var handoff: GestureHandoff? = null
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

    private val listener: (ControlGate.Snapshot) -> Unit = { event ->
        handler.post {
            guarded {
                val latest = ControlGate.snapshot()
                // DONE and its trailing IDLE sometimes arrive in the same main-loop turn.
                val justFinished = event.phase == ControlGate.Phase.DONE &&
                    latest.phase == ControlGate.Phase.IDLE &&
                    latest.lastActionAtMs == event.lastActionAtMs &&
                    SiriLogic.ownsCompletion(latest, event.doneAtMs, lastReplyAtMs)
                render(if (justFinished) event else latest)
            }
        }
    }

    private val dismissReply = Runnable {
        guarded { if (mode == UiMode.REPLY) collapseExpanded() }
    }

    private val dismissCompletion = Runnable {
        guarded {
            val stamp = completionAtMs ?: return@guarded
            val snap = ControlGate.snapshot()
            if (mode == UiMode.COMPACT && SiriLogic.ownsCompletion(snap, stamp, lastReplyAtMs)) {
                // The check, label and veil have already exited together.
                teardownWindows()
            } else {
                render(snap)
            }
        }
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

        private const val FRAME_TIMEOUT_MS = 200L
        // Main thread only. Stay registered while the touch window is detached.
        private var activeInstance: SiriOverlayManager? = null

        internal fun prepareGesture(request: SiriGesture) {
            val manager = activeInstance
            when {
                SiriInputActivity.showing -> {
                    Log.d(TAG, "gesture=${request.traceId} sent=false reason=inputActivity")
                    request.refuse()
                }
                manager == null -> {
                    Log.d(TAG, "gesture=${request.traceId} no overlay")
                    request.dispatch()
                }
                else -> manager.routeGesture(request)
            }
        }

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

    // On S+ two overlapping application overlays (veil + opaque window) exceed the
    // combined obscuring-opacity limit even with FLAG_NOT_TOUCHABLE. The service's
    // accessibility windows are trusted. Keep the existing permission check and alpha.
    private fun overlayType(): Int = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
    } else {
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
    }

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
            // Preserve the existing veil opacity independently of window type.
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
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            android.graphics.PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = 0; y = statusBarHeightPx() + dp(2f)
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        }
        // Veil first so the artwork sits above it.
        windowManager.addView(veil, vParams)
        try {
            windowManager.addView(root, rParams)
        } catch (e: Throwable) {
            runCatching { windowManager.removeView(veil) }
            throw e
        }
        veilView = veil; veilParams = vParams
        rootView = root; rootParams = rParams
        activeInstance = this
    }

    private fun teardownWindows() {
        if (activeInstance === this) activeInstance = null
        handler.removeCallbacks(releaseTouch)
        touchOwner = null
        gestureWindow.cancel()
        runCatching { handoff?.artwork?.stopObserving() }
        runCatching { handoff?.veil?.stopObserving() }
        handoff = null
        runCatching { removeTouchWindow() }
        hideGeneration++
        handler.removeCallbacks(dismissCompletion)
        completionAtMs = null
        handler.removeCallbacks(typewriterTick)
        handler.removeCallbacks(dismissReply)
        runCatching { cancelMorph() }
        runCatching { veilAnimator?.cancel() }
        runCatching { presenceAnimator?.cancel() }
        presenceAnimator = null
        runCatching { replyText?.animate()?.cancel() }
        runCatching { statusText?.animate()?.cancel() }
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

    private inner class OverlayFrame : FrameLayout(this@SiriOverlayManager.context) {
        override fun dispatchDraw(canvas: Canvas) {
            runCatching { super.dispatchDraw(canvas) }.onFailure(::fuse)
        }

        private fun current() = this@SiriOverlayManager.rootView === this || touchView === this

        // Observe the whole stream even when an expanded child consumes the events.
        override fun dispatchTouchEvent(event: MotionEvent): Boolean = runCatching {
            if (!current()) return@runCatching false
            // The touch window is gone during the publication wait. If Android
            // still reports an outside DOWN to the artwork, yield without
            // consuming the event or inspecting its location.
            if (event.actionMasked == MotionEvent.ACTION_OUTSIDE && handoff != null) {
                if (gestureWindow.cancelBeforeFirstSend()) {
                    syncInputWindows()
                    Log.d(TAG, "outside DOWN cancelled pending gestures, restored compact window")
                }
                return@runCatching false
            }
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                this@SiriOverlayManager.handler.removeCallbacks(releaseTouch)
                touchOwner = this
                gestureWindow.cancelWaiting()
                if (!gestureWindow.passing && handoff != null) syncInputWindows()
                Log.d(TAG, "overlay DOWN mode=$mode compactTouch=${touchView === this} device=${event.deviceId}")
            }
            val handled = super.dispatchTouchEvent(event)
            if (touchOwner === this) {
                when (event.actionMasked) {
                    // View may post performClick(). Keep priority until that click can pause control.
                    MotionEvent.ACTION_UP -> this@SiriOverlayManager.handler.post(releaseTouch)
                    MotionEvent.ACTION_CANCEL -> touchOwner = null
                }
            }
            handled
        }.onFailure(::fuse).getOrDefault(false)

        override fun onWindowVisibilityChanged(visibility: Int) {
            if (visibility != View.VISIBLE && touchOwner === this) touchOwner = null
            runCatching { super.onWindowVisibilityChanged(visibility) }.onFailure(::fuse)
        }

        override fun onDetachedFromWindow() {
            if (touchOwner === this) touchOwner = null
            runCatching { super.onDetachedFromWindow() }.onFailure(::fuse)
        }
    }

    private fun buildRoot(): FrameLayout {
        val root = OverlayFrame()
        root.setBackgroundColor(Color.TRANSPARENT)

        val wave = WaveformView(context, ::fuse) { alpha ->
            if (completionAtMs != null) {
                statusText?.alpha = alpha
                veilView?.alpha = alpha
            }
        }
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
            // Share the fixed 92 dp hit area with the label, including at large font scales.
            addView(wave, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(
                status,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(STATUS_GAP_DP) },
            )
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

    // ------------------------------------------------------ gesture dispatch

    private fun compactMode() = mode == UiMode.COMPACT && expandedBox?.visibility == View.GONE

    private fun removeTouchWindow() {
        val touch = touchView ?: return
        windowManager.removeViewImmediate(touch)
        touchView = null
    }

    // FLAG_NOT_TOUCHABLE alone doesn't describe occlusion. Android S+ normally trusts
    // TYPE_ACCESSIBILITY_OVERLAY. Also make each non-touchable window fully transparent
    // to WM for the stroke. View.alpha and the pixels painted by the gradient are separate.
    private inner class HiddenWindow(
        private val view: View,
        private val params: WindowManager.LayoutParams,
    ) : ViewTreeObserver.OnPreDrawListener {
        private val visual = SiriWindowClearance.Visual(params.alpha)
        private val watchFlag = if (view === rootView) {
            WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH and params.flags.inv()
        } else 0
        val clear: Boolean get() = visual.clear(
            view.isAttachedToWindow, params.alpha,
            params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE != 0,
        )

        fun hide() {
            view.viewTreeObserver.addOnPreDrawListener(this)
            params.alpha = 0f
            params.flags = params.flags or watchFlag
            windowManager.updateViewLayout(view, params)
        }

        override fun onPreDraw(): Boolean {
            guarded {
                visual.traversed = true
                stopObserving()
            }
            return true
        }

        fun stopObserving() {
            view.viewTreeObserver.takeIf { it.isAlive }?.removeOnPreDrawListener(this)
        }

        fun restore() {
            stopObserving()
            // The veil can resize during the gesture. Restore only the fields we changed.
            params.alpha = visual.savedAlpha
            params.flags = params.flags and watchFlag.inv()
            windowManager.updateViewLayout(view, params)
        }
    }

    private inner class GestureHandoff(root: View) {
        val touch = touchView
        val artwork = HiddenWindow(root, checkNotNull(rootParams))
        val veil = HiddenWindow(checkNotNull(veilView), checkNotNull(veilParams))
        val clearance = SiriWindowClearance(SystemClock.uptimeMillis())
        val detached get() = touchView == null && touch?.parent == null && touch?.isAttachedToWindow != true

        fun begin() {
            removeTouchWindow()
            artwork.hide()
            veil.hide()
        }
    }

    private fun syncInputWindows() {
        val root = rootView ?: return
        val params = rootParams ?: return
        if (!gestureWindow.passing) {
            handoff?.let {
                it.artwork.restore()
                it.veil.restore()
                handoff = null
            }
        }
        val target = gestureWindow.target(visible, compactMode(), completionAtMs != null)
        if (target != SiriGestureWindow.Target.COMPACT) removeTouchWindow()

        // Restore the artwork alpha before copying these params into a new input window.
        val flag = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        val nextFlags = if (target == SiriGestureWindow.Target.PANEL) {
            params.flags and flag.inv()
        } else {
            params.flags or flag
        }
        if (params.flags != nextFlags) {
            params.flags = nextFlags
            windowManager.updateViewLayout(root, params)
        }
        if (target != SiriGestureWindow.Target.COMPACT || touchView != null) return

        // Same gravity, insets and dimensions as the compact artwork, without its transforms.
        val touchParams = WindowManager.LayoutParams().apply {
            copyFrom(params)
            flags = params.flags and flag.inv()
            title = "SiriCompactTouch"
        }
        val touch = OverlayFrame().apply {
            setBackgroundColor(Color.TRANSPARENT)
            contentDescription = context.getString(R.string.siri_compact_desc)
            setOnClickListener { if (touchView === this) onCompactTap() }
            setOnLongClickListener { touchView === this && onCompactLongPress() }
        }
        windowManager.addView(touch, touchParams)
        touchView = touch
    }

    private fun windowBounds(view: View): SiriGestureWindow.Bounds? {
        if (!view.isAttachedToWindow || !view.isLaidOut || view.isLayoutRequested) return null
        val screen = IntArray(2).also(view::getLocationOnScreen)
        val local = IntArray(2).also(view::getLocationInWindow)
        return SiriGestureWindow.Bounds(screen[0] - local[0], screen[1] - local[1], view.width, view.height)
    }

    private fun windowState(view: View?): String {
        if (view == null) return "{attached=false visible=false absent}"
        val lp = view.layoutParams as? WindowManager.LayoutParams
        val shown = view.isShown && view.windowVisibility == View.VISIBLE
        return "{attached=${view.isAttachedToWindow} visible=$shown alpha=${lp?.alpha} " +
            "viewAlpha=${view.alpha} flags=0x${lp?.flags?.toString(16)} type=${lp?.type}}"
    }

    // These are client-side window properties. Never log a View, its text or its description.
    private fun traceWindows(request: SiriGesture, stage: String) {
        Log.d(TAG, "gesture=${request.traceId} $stage mode=$mode touching=$userTouching " +
            "artwork=${windowState(rootView)} veil=${windowState(veilView)} " +
            "touch=${windowState(touchView ?: handoff?.touch)}")
    }

    private fun routeGesture(request: SiriGesture) {
        runCatching {
            val root = rootView ?: return request.refuse()
            val bounds = windowBounds(touchView ?: root)
            val compact = compactMode()
            // Err towards clearing the window at its edges, without enlarging the real hit area.
            val margin = if (compact) ViewConfiguration.get(context).scaledTouchSlop else 0
            val route = gestureWindow.route(request, bounds?.padded(margin), compact, userTouching)
            traceWindows(request, "points=${request.coordinates} route=$route bounds=$bounds margin=$margin")
            when (route) {
                SiriGestureWindow.Route.REFUSE -> request.refuse()
                SiriGestureWindow.Route.DIRECT -> request.dispatch()
                SiriGestureWindow.Route.DETACH -> detachForGesture(root, request)
            }
        }.onFailure { request.refuse(); fuse(it) }
    }

    private fun detachForGesture(root: View, request: SiriGesture) {
        val timeout = Runnable {
            guarded {
                if (rootView === root && gestureWindow.isWaiting(request)) {
                    val current = handoff
                    traceWindows(request, "timeout sent=false detached=${current?.detached} " +
                        "artworkClear=${current?.artwork?.clear} veilClear=${current?.veil?.clear}")
                    request.refuse()
                    finishPassthrough(request)
                }
            }
        }
        handler.postDelayed(timeout, FRAME_TIMEOUT_MS)
        // The input phase of the first frame runs before this callback. Keep the real
        // touch target until then so a queued finger DOWN can cancel waiting requests.
        val frames = Choreographer.getInstance()
        val check = object : Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                guarded {
                    if (rootView !== root || !gestureWindow.isWaiting(request)) {
                        handler.removeCallbacks(timeout)
                        return@guarded
                    }
                    if (!request.pending || userTouching || !compactMode() || SiriInputActivity.showing) {
                        handler.removeCallbacks(timeout)
                        traceWindows(request, "cancelledBeforeSend sent=false")
                        request.refuse()
                        finishPassthrough(request)
                        return@guarded
                    }
                    // A second gesture must wait on the original removed View and both
                    // original relayouts. Never snapshot zero as the restore alpha.
                    val current = handoff ?: GestureHandoff(root).also {
                        handoff = it
                        it.begin()
                        traceWindows(request, "clearing detached=${it.detached}")
                    }
                    val now = SystemClock.uptimeMillis()
                    if (!current.clearance.ready(now, current.detached, current.artwork.clear, current.veil.clear)) {
                        frames.postFrameCallback(this)
                        return@guarded
                    }
                    handler.removeCallbacks(timeout)
                    traceWindows(request, "beforeSend detached=${current.detached} " +
                        "clearMs=${now - current.clearance.startedAtMs}")
                    injectAfterRemoval(request, current)
                }
            }
        }
        frames.postFrameCallback(check)
    }

    private fun injectAfterRemoval(request: SiriGesture, current: GestureHandoff) {
        val watchdog = Runnable {
            guarded {
                Log.w(TAG, "gesture=${request.traceId} callback=missing")
                finishPassthrough(request)
            }
        }
        val sent = gestureWindow.dispatchDetached(
            request, current.detached, compactMode() && !SiriInputActivity.showing, userTouching,
        ) {
            handler.removeCallbacks(watchdog)
            guarded { finishPassthrough(request) }
        }
        traceWindows(request, "afterSend detached=${current.detached} sent=$sent")
        if (sent) handler.postDelayed(watchdog, request.callbackTimeoutMs)
        else finishPassthrough(request)
    }

    private fun finishPassthrough(request: SiriGesture) {
        if (!gestureWindow.finish(request)) {
            Log.d(TAG, "gesture=${request.traceId} restore=false passing=${gestureWindow.passing}")
            return
        }
        val elapsed = handoff?.let { SystemClock.uptimeMillis() - it.clearance.startedAtMs }
        syncInputWindows()
        traceWindows(request, "restore=true maskedMs=$elapsed")
        // addView returns before the new View necessarily has a ViewRoot.
        touchView?.let { touch ->
            touch.post {
                guarded { if (touchView === touch) traceWindows(request, "restored") }
            }
        }
    }

    // ---------------------------------------------------------------- render

    private fun setCompletionWindow(stamp: Long?) {
        if (rootView == null || rootParams == null) return
        completionAtMs = stamp
        handler.removeCallbacks(dismissCompletion)
        val finishing = stamp != null
        compactBox?.isEnabled = !finishing
        if (finishing) {
            compactBox?.cancelPendingInputEvents()
            // Use a single uptime deadline, independent of the 500 ms status poll,
            // frame delivery and the system animation scale.
            handler.postDelayed(dismissCompletion, SiriLogic.DONE_MS)
        } else {
            // A new task or reply interrupted the shared exit.
            statusText?.alpha = 1f
            veilView?.let { veil ->
                if (veil.alpha < 1f) {
                    veil.animate().alpha(1f).setDuration(180).setInterpolator(boundedSpring).start()
                }
            }
        }
        syncInputWindows()
    }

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
        // A pause or stop must restore local control even if Android has not yet
        // acknowledged an earlier stroke. Its late callback no longer owns the UI.
        if (gestureWindow.passing &&
            (snap.phase == ControlGate.Phase.PAUSED || snap.phase == ControlGate.Phase.STOPPED)
        ) {
            gestureWindow.cancel()
            syncInputWindows()
        }
        completionAtMs?.let { stamp ->
            if (mode == UiMode.COMPACT && SiriLogic.ownsCompletion(snap, stamp, lastReplyAtMs)) return
            setCompletionWindow(null)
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
        val completing = mode == UiMode.COMPACT && waveMode == SiriWaveMode.DONE
        if (completing) setCompletionWindow(snap.doneAtMs)
        waveform?.retarget(waveMode, completing)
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
                tv.translationY = -dpF(STATUS_GAP_DP)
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
        syncInputWindows()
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
        syncInputWindows()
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
        gestureWindow.cancel()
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
        syncInputWindows()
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
                        syncInputWindows()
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
