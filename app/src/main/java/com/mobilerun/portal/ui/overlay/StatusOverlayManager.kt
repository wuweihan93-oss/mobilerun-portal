package com.mobilerun.portal.ui.overlay

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.OvershootInterpolator
import com.mobilerun.portal.core.ControlGate
import kotlin.math.abs
import kotlin.math.min

/**
 * Floating status ball: frosted dark-glass capsule, pig-shark pink accent,
 * spring expand/collapse, breathing halo while working, yellow pulse when
 * stalled (>5s no action), green check stroke animation when done, greyed
 * pause morph. Draggable with edge snap. Tap ball = recent-action log,
 * tap pause zone = pause/resume, long-press = stop (hard latch).
 */
class StatusOverlayManager(private val context: Context) {

    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val handler = Handler(Looper.getMainLooper())
    private var view: BallView? = null
    private var params: WindowManager.LayoutParams? = null

    private val listener: (ControlGate.Snapshot) -> Unit = { snap ->
        handler.post { runCatching { view?.onSnapshot(snap) } }
    }

    fun canShow(): Boolean = runCatching {
        Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context)
    }.getOrDefault(false)

    /** Returns false when the ball could not be shown (caller may disable it). */
    fun show(): Boolean {
        // Never let overlay failures take down the accessibility service.
        return runCatching { showInternal() }.getOrDefault(false)
    }

    private fun showInternal(): Boolean {
        if (view != null) return true
        if (!canShow()) return false
        val v = BallView(context)
        val p = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = (context.resources.displayMetrics.heightPixels * 0.35f).toInt()
        }
        v.onDrag = { dx, dy ->
            p.x += dx; p.y += dy
            runCatching { wm.updateViewLayout(v, p) }
        }
        v.onSnap = { snapToEdge(v, p) }
        var ok = false
        runCatching { wm.addView(v, p) }.onSuccess {
            view = v; params = p
            ControlGate.addListener(listener)
            runCatching { v.onSnapshot(ControlGate.snapshot()) }
            runCatching { v.startTicker() }
            ok = true
        }
        return ok
    }

    fun hide() {
        runCatching { hideInternal() }
    }

    private fun hideInternal() {
        ControlGate.removeListener(listener)
        view?.stopTicker()
        view?.let { runCatching { wm.removeView(it) } }
        view = null; params = null
    }

    private fun snapToEdge(v: BallView, p: WindowManager.LayoutParams) {
        val screenW = context.resources.displayMetrics.widthPixels
        val targetX = if (p.x + v.width / 2 < screenW / 2) 0 else screenW - v.width
        val startX = p.x
        ValueAnimator.ofInt(startX, targetX).apply {
            duration = 380
            interpolator = OvershootInterpolator(1.4f)
            addUpdateListener {
                p.x = it.animatedValue as Int
                runCatching { wm.updateViewLayout(v, p) }
            }
            start()
        }
    }

    private inner class BallView(ctx: Context) : View(ctx) {
        var onDrag: (Int, Int) -> Unit = { _, _ -> }
        var onSnap: () -> Unit = {}

        private val d = resources.displayMetrics.density
        private fun dp(v: Float) = v * d

        private var snap = ControlGate.snapshot()
        private var expanded = false          // status bar vs ball
        private var showLog = false
        private var expandFrac = 0f           // 0 ball, 1 bar (spring animated)
        private var checkFrac = 0f
        private var pulsePhase = 0f
        private var stalled = false
        private var animator: ValueAnimator? = null

        private val glass = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(205, 24, 24, 32)
            setShadowLayer(dp(10f), 0f, dp(4f), Color.argb(90, 0, 0, 0))
        }
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = dp(1f)
            color = Color.argb(70, 255, 255, 255)
        }
        private val accent = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = dp(3f); strokeCap = Paint.Cap.ROUND
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE; textSize = dp(14f)
        }
        private val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(200, 255, 255, 255); textSize = dp(12f)
        }
        private val pink = Color.rgb(255, 143, 171)
        private val green = Color.rgb(74, 222, 128)
        private val yellow = Color.rgb(250, 204, 21)
        private val red = Color.rgb(248, 113, 113)
        private val grey = Color.rgb(156, 163, 175)

        private val ticker = object : Runnable {
            override fun run() {
                runCatching { tick() }
                handler.postDelayed(this, 50)
            }
            private fun tick() {
                pulsePhase = (pulsePhase + 0.04f) % 1f
                val now = System.currentTimeMillis()
                val wasStalled = stalled
                stalled = snap.phase == ControlGate.Phase.WORKING &&
                    snap.lastActionAtMs > 0 && now - snap.lastActionAtMs > 5_000
                if (stalled != wasStalled) invalidate()
                if (snap.phase == ControlGate.Phase.WORKING || stalled) invalidate()
            }
        }
        fun startTicker() = handler.post(ticker)
        fun stopTicker() = handler.removeCallbacks(ticker)

        fun onSnapshot(s: ControlGate.Snapshot) {
            val prev = snap.phase
            snap = s
            when (s.phase) {
                ControlGate.Phase.WORKING, ControlGate.Phase.PAUSED,
                ControlGate.Phase.STOPPED, ControlGate.Phase.ERROR -> setExpanded(true)
                ControlGate.Phase.DONE -> {
                    setExpanded(true)
                    animateCheck()
                    handler.postDelayed({
                        if (snap.phase == ControlGate.Phase.DONE) setExpanded(false)
                    }, 3000)
                }
                ControlGate.Phase.IDLE -> if (prev != ControlGate.Phase.IDLE) setExpanded(false)
            }
            requestLayout(); invalidate()
        }

        private fun setExpanded(target: Boolean) {
            if (expanded == target && (expandFrac == 0f || expandFrac == 1f)) return
            expanded = target
            animator?.cancel()
            animator = ValueAnimator.ofFloat(expandFrac, if (target) 1f else 0f).apply {
                duration = 420
                interpolator = OvershootInterpolator(1.1f)
                addUpdateListener {
                    expandFrac = (it.animatedValue as Float).coerceIn(-0.05f, 1.05f)
                    requestLayout(); invalidate()
                }
                start()
            }
        }

        private fun animateCheck() {
            checkFrac = 0f
            ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 550
                addUpdateListener { checkFrac = it.animatedValue as Float; invalidate() }
                start()
            }
        }

        private fun labelText(): String = when {
            snap.phase == ControlGate.Phase.PAUSED -> "已暂停"
            snap.phase == ControlGate.Phase.STOPPED -> "已停止"
            stalled -> "连接卡顿…"
            snap.label.isNotEmpty() -> snap.label
            else -> "shark"
        }

        override fun onMeasure(wSpec: Int, hSpec: Int) {
            val ball = dp(52f)
            val barW = dp(52f) + textPaint.measureText(labelText()) + dp(64f)
            val w = ball + (barW - ball) * expandFrac.coerceIn(0f, 1f)
            var h = dp(52f)
            if (showLog && expandFrac > 0.5f) h += dp(20f) * min(snap.log.size, 8) + dp(12f)
            setMeasuredDimension(w.toInt(), h.toInt())
        }

        override fun onDraw(canvas: Canvas) {
            val r = dp(26f)
            val rect = RectF(dp(2f), dp(2f), width - dp(2f), dp(50f))
            // breathing halo while working
            if (snap.phase == ControlGate.Phase.WORKING) {
                val halo = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    strokeWidth = dp(2f)
                    color = if (stalled) yellow else pink
                    alpha = (90 + 80 * kotlin.math.sin(pulsePhase * 2 * Math.PI)).toInt().coerceIn(0, 255)
                }
                val grow = dp(3f) + dp(2f) * kotlin.math.sin(pulsePhase * 2 * Math.PI).toFloat()
                canvas.drawRoundRect(
                    RectF(rect.left - grow, rect.top - grow, rect.right + grow, rect.bottom + grow),
                    r + grow, r + grow, halo,
                )
            }
            canvas.drawRoundRect(rect, r, r, glass)
            canvas.drawRoundRect(rect, r, r, stroke)

            val cx = dp(27f); val cy = dp(26f)
            when (snap.phase) {
                ControlGate.Phase.DONE -> drawCheck(canvas, cx, cy)
                ControlGate.Phase.PAUSED, ControlGate.Phase.STOPPED -> drawPause(canvas, cx, cy)
                ControlGate.Phase.ERROR -> drawCross(canvas, cx, cy)
                ControlGate.Phase.WORKING -> drawRing(canvas, cx, cy)
                ControlGate.Phase.IDLE -> drawDot(canvas, cx, cy)
            }
            if (expandFrac > 0.35f) {
                val alpha = ((expandFrac - 0.35f) / 0.65f * 255).toInt().coerceIn(0, 255)
                textPaint.alpha = alpha
                canvas.drawText(labelText(), dp(52f), cy + dp(5f), textPaint)
                // pause/resume glyph at right end
                val px = width - dp(28f)
                accent.color = if (snap.phase == ControlGate.Phase.PAUSED ||
                    snap.phase == ControlGate.Phase.STOPPED) green else grey
                accent.alpha = alpha
                if (snap.phase == ControlGate.Phase.PAUSED ||
                    snap.phase == ControlGate.Phase.STOPPED) {
                    val path = Path().apply {
                        moveTo(px - dp(5f), cy - dp(8f)); lineTo(px - dp(5f), cy + dp(8f))
                        lineTo(px + dp(8f), cy); close()
                    }
                    val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = green; this.alpha = alpha
                    }
                    canvas.drawPath(path, fill)
                } else {
                    canvas.drawLine(px - dp(5f), cy - dp(8f), px - dp(5f), cy + dp(8f), accent)
                    canvas.drawLine(px + dp(5f), cy - dp(8f), px + dp(5f), cy + dp(8f), accent)
                }
            }
            if (showLog && expandFrac > 0.5f) {
                var y = dp(72f)
                snap.log.takeLast(8).forEach {
                    canvas.drawText("· $it", dp(20f), y, subPaint); y += dp(20f)
                }
            }
        }

        private fun drawDot(c: Canvas, cx: Float, cy: Float) {
            val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = pink; alpha = 200 }
            c.drawCircle(cx, cy, dp(9f), p)
            val eye = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
            c.drawCircle(cx - dp(3f), cy - dp(2f), dp(2f), eye)
            c.drawCircle(cx + dp(3f), cy - dp(2f), dp(2f), eye)
        }

        private fun drawRing(c: Canvas, cx: Float, cy: Float) {
            accent.color = if (stalled) yellow else pink
            accent.alpha = 255
            val start = pulsePhase * 360f
            c.drawArc(RectF(cx - dp(11f), cy - dp(11f), cx + dp(11f), cy + dp(11f)),
                start, 270f, false, accent)
            drawDot(c, cx, cy)
        }

        private fun drawCheck(c: Canvas, cx: Float, cy: Float) {
            accent.color = green; accent.alpha = 255
            val p1x = cx - dp(10f); val p1y = cy
            val p2x = cx - dp(3f); val p2y = cy + dp(8f)
            val p3x = cx + dp(11f); val p3y = cy - dp(9f)
            if (checkFrac < 0.4f) {
                val f = checkFrac / 0.4f
                c.drawLine(p1x, p1y, p1x + (p2x - p1x) * f, p1y + (p2y - p1y) * f, accent)
            } else {
                c.drawLine(p1x, p1y, p2x, p2y, accent)
                val f = (checkFrac - 0.4f) / 0.6f
                c.drawLine(p2x, p2y, p2x + (p3x - p2x) * f, p2y + (p3y - p2y) * f, accent)
            }
        }

        private fun drawPause(c: Canvas, cx: Float, cy: Float) {
            accent.color = grey; accent.alpha = 255
            c.drawLine(cx - dp(5f), cy - dp(9f), cx - dp(5f), cy + dp(9f), accent)
            c.drawLine(cx + dp(5f), cy - dp(9f), cx + dp(5f), cy + dp(9f), accent)
        }

        private fun drawCross(c: Canvas, cx: Float, cy: Float) {
            accent.color = red; accent.alpha = 255
            c.drawLine(cx - dp(8f), cy - dp(8f), cx + dp(8f), cy + dp(8f), accent)
            c.drawLine(cx + dp(8f), cy - dp(8f), cx - dp(8f), cy + dp(8f), accent)
        }

        private var downX = 0f; private var downY = 0f
        private var lastX = 0f; private var lastY = 0f
        private var dragging = false
        private var longPressed = false
        private val longPressRunnable = Runnable {
            longPressed = true
            ControlGate.stop()
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY; lastX = e.rawX; lastY = e.rawY
                    dragging = false; longPressed = false
                    handler.postDelayed(longPressRunnable, 650)
                }
                MotionEvent.ACTION_MOVE -> {
                    if (abs(e.rawX - downX) > dp(8f) || abs(e.rawY - downY) > dp(8f)) {
                        dragging = true
                        handler.removeCallbacks(longPressRunnable)
                    }
                    if (dragging) {
                        onDrag((e.rawX - lastX).toInt(), (e.rawY - lastY).toInt())
                    }
                    lastX = e.rawX; lastY = e.rawY
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    handler.removeCallbacks(longPressRunnable)
                    if (dragging) {
                        onSnap()
                    } else if (!longPressed && e.actionMasked == MotionEvent.ACTION_UP) {
                        val pauseZone = expanded && e.x > width - dp(56f)
                        if (pauseZone) {
                            ControlGate.togglePause()
                        } else {
                            showLog = !showLog
                            if (showLog) setExpanded(true)
                            requestLayout(); invalidate()
                        }
                    }
                }
            }
            return true
        }
    }
}
