package com.mobilerun.portal.core

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

internal class SiriFuse(private val disable: (Throwable) -> Unit) {
    var tripped = false
        private set

    fun trip(error: Throwable) {
        if (tripped) return
        tripped = true
        runCatching { disable(error) }
    }

    fun guard(block: () -> Unit) {
        if (!tripped) runCatching(block).onFailure(::trip)
    }
}

enum class SiriWaveMode { WORKING, STALLED, PAUSED, STOPPED, DONE, ERROR }

/** Overlay geometry, motion and messaging. No Android types (colours are ARGB ints). */
object SiriLogic {

    const val STALL_MS = 5000L
    const val REPLY_MAX_CHARS = 600

    const val SURGE_END_MS = 160f
    const val KNOT_END_MS = 320f
    const val STRETCH_END_MS = 620f
    const val MORPH_MS = 760f
    const val JOIN_START_MS = 220f
    const val JOIN_END_MS = 520f
    const val CHECK_START_MS = 480f
    const val CHECK_END_MS = 840f
    const val CHECK_SETTLED_MS = 940f
    const val EXIT_START_MS = 1520f
    const val DONE_MS = 1720L
    const val CHECK_GREEN = 0xFF25E77E.toInt()
    private const val DONE_HALF_SPAN_DP = 17f
    private const val CHECK_RADIUS_DP = 4.3f
    const val MARBLE_RADIUS_DP = 36f
    const val RIM_WIDTH_DP = MARBLE_RADIUS_DP / 6f
    const val MARBLE_INK = 0xDE101635.toInt()
    const val WAVE_WIDTH_DP = 240f
    const val WAVE_HEIGHT_DP = 2f * MARBLE_RADIUS_DP + 2f
    const val COMPACT_WIDTH_DP = WAVE_WIDTH_DP + 16f
    const val COMPACT_HEIGHT_DP = 92f
    const val STATUS_GAP_DP = 2f
    const val POLE_GAP_DP = 1.2f
    const val PULSE_MS = 620f
    private const val FOLLOW_MS = 240f
    private const val PULSE_END_MS = PULSE_MS + FOLLOW_MS

    // The ink is underneath the rim. Only the outer sixth adds any shading.
    fun rimStops() = floatArrayOf(
        0f, 1f - RIM_WIDTH_DP / MARBLE_RADIUS_DP, 1f - 0.5f * RIM_WIDTH_DP / MARBLE_RADIUS_DP, 1f,
    )

    fun rimColors() = intArrayOf(0x00020512, 0x00020512, 0x61020512, 0xF0020512.toInt())

    /** Signed wave number sets the direction of travel independently of the beat. */
    class Ribbon(
        val widthDp: Float,
        val laneDp: Float,
        val phase: Double,
        val frequency: Double,
        val waveNumber: Double,
        val hueOffset: Float,
        val poleDp: Float,
        val archDp: Float,
        val skewDp: Float,
        private val rollBias: Float,
    ) {
        // A material coordinate, independent of the animation clock. Stagger the
        // edge-on sections but keep -270°, 0° and +270° at the tips and belly.
        fun twistRadians(x: Float): Float =
            (1.5 * PI).toFloat() * x * (1f + rollBias * (1f - x * x))
    }

    // Back to front. Phase in radians, angular frequency in radians/second.
    val ribbons = listOf(
        Ribbon(
            4.2f, -7.8f, 0.35, 5.45, 5.5, -0.13f,
            poleDp = -POLE_GAP_DP, archDp = -16f, skewDp = 4f, rollBias = 0.05f,
        ),
        Ribbon(
            3.6f, 7.8f, 2.64, 4.13, -6.1, 0.13f,
            poleDp = POLE_GAP_DP, archDp = 16f, skewDp = 6f, rollBias = -0.20f,
        ),
        Ribbon(
            5.6f, 0f, 4.82, 6.27, 7.0, 0f,
            poleDp = 0f, archDp = 0.4f, skewDp = -12f, rollBias = -0.45f,
        ),
    )

    fun clamp01(v: Float): Float = v.coerceIn(0f, 1f)

    fun ease(progress: Float): Float {
        val p = clamp01(progress)
        return p * p * (3f - 2f * p)
    }

    fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t

    // The label gets its measured line height first. A small remaining height
    // scales the whole marble but only the amplitude of a fully open wave.
    fun drawingScaleY(widthPx: Int, heightPx: Int, density: Float): Float =
        min(density, min(widthPx / COMPACT_WIDTH_DP, heightPx / WAVE_HEIGHT_DP))

    private fun between(ms: Float, start: Float, end: Float) = ease((ms - start) / (end - start))

    fun openTarget(mode: SiriWaveMode): Float = when (mode) {
        SiriWaveMode.WORKING, SiriWaveMode.STALLED -> 1f
        SiriWaveMode.PAUSED, SiriWaveMode.STOPPED, SiriWaveMode.DONE, SiriWaveMode.ERROR -> 0f
    }

    // Closed form of a damped spring. Time and velocity are in units of one transition.
    // The first rebound is exp(-PI * DECAY / OMEGA), about 2% of the travel.
    private const val DECAY = 6.6
    private const val OMEGA = 5.3

    /** Rest-to-rest version for window transforms and the horizontal pull. */
    fun springFraction(time: Float): Float {
        if (time <= 0f) return 0f
        if (time >= 1f) return 1f
        val angle = OMEGA * time
        return (1.0 - exp(-DECAY * time) * (cos(angle) + DECAY / OMEGA * sin(angle))).toFloat()
    }

    // Offset the inner part of the stroke. Keep the spring's slope through both endpoints.
    fun ribbonProgress(progress: Float, index: Int): Float {
        val lag = 0.32f * index / (ribbons.size - 1)
        return progress - lag * progress * (1f - progress)
    }

    // Signed horizontal coordinate x runs from -1 to 1 in both shapes.
    fun spindle(x: Float): Float {
        val arch = clamp01(1f - x * x)
        return arch * (0.6f + 0.4f * arch)
    }

    fun envelope(x: Float): Float {
        val arch = clamp01(1f - x * x)
        return arch * arch
    }

    fun halfSpanDp(reach: Float): Float =
        lerp(MARBLE_RADIUS_DP - 4f, WAVE_WIDTH_DP / 2f, reach)

    fun halfWidthDp(ribbon: Ribbon, open: Float): Float =
        ribbon.widthDp * lerp(1.72f, 0.82f, open)

    /** A smooth, finite crest reaches the tips 280 ms after leaving the centre. */
    fun pulseAt(x: Float, ageMs: Float): Float {
        val t = (ageMs - abs(x) * 280f) / (PULSE_MS - 280f)
        return if (t <= 0f || t >= 1f) 0f else envelope(2f * t - 1f)
    }

    private fun ballBreath(time: Double, phase: Double) = 4.0 + 0.85 * sin(2.1 * time + 0.25 * phase)
    private fun carrierShift(time: Double, phase: Double) = 0.58 * sin(1.71 * time + phase)

    /** Displacement relative to the pole offsets. Both the arch and the beat die at the tips. */
    fun ribbonBendDp(
        ribbon: Ribbon, x: Float, open: Float, time: Double, speed: Float, pulse: Float,
        breath: Double = ballBreath(time, ribbon.phase),
        shift: Double = carrierShift(time, ribbon.phase),
    ): Float {
        val phase = ribbon.phase
        val beat = ribbon.frequency * time + phase
        val marble = if (open == 1f) 0f else {
            // Same clock as the open carrier. A shorter span carries fewer crests.
            val arch = (1f - x * x) * (ribbon.archDp + ribbon.skewDp * x)
            val sway = 0.78 * sin(beat + 0.56 * ribbon.waveNumber * x) +
                0.22 * sin(1.7 * beat - 4.1 * x)
            arch + envelope(x) * (breath * sway).toFloat()
        }
        if (open == 0f) return marble
        val carrier = sin(beat + ribbon.waveNumber * x + shift)
        val wave = 0.68 * carrier + 0.22 * sin(1.63 * beat - 8.2 * x) +
            0.10 * sin(2.18 * time + phase + 3.7 * x)
        val spread = envelope(x) * (0.34f * ribbon.laneDp + (12f + 8f * speed) * wave.toFloat() - 6f * pulse)
        return lerp(marble, spread, open)
    }

    /** One reversible clock for the three paths and the ink surrounding them. */
    class Twist {
        var surge = 0f
            private set
        var phase = 0f
            private set
        var knot = 0f
            private set
        var stretch = 0f
            private set
        var reach = 0f
            private set
        var open = 0f
            private set
        var rim = 1f
            private set
        var torque = 0f
            private set

        val squeeze: Float get() = 1f - 0.055f * surge - 0.24f * knot
        var shellSpanDp = MARBLE_RADIUS_DP
            private set

        fun sample(ms: Float, joined: Float = 0f, completion: Float = 0f) {
            // A completion unwinds straight into the spindle, skipping the returning ripples.
            val wind = lerp(between(ms, SURGE_END_MS, KNOT_END_MS), 1f, completion)
            surge = ease(ms / SURGE_END_MS) * (1f - wind) * (1f - joined)
            phase = 6.6f * ease(ms / KNOT_END_MS)
            stretch = between(ms, KNOT_END_MS, STRETCH_END_MS)
            knot = wind * (1f - stretch) * (1f - joined)
            torque = 4f * stretch * (1f - stretch)

            // Only the horizontal distance overshoots. Keep the winding, profile and
            // release monotone so the edge can't reappear during the small rebound.
            val pull = clamp01((ms - KNOT_END_MS) / (MORPH_MS - KNOT_END_MS))
            val release = between(ms, STRETCH_END_MS, MORPH_MS)
            reach = lerp(springFraction(pull * pull), 1f, release)
            open = ease(pull)
            rim = (1f - release) * (1f - joined)
            val span = lerp(MARBLE_RADIUS_DP, WAVE_WIDTH_DP / 2f, reach)
            shellSpanDp = lerp(span, DONE_HALF_SPAN_DP, joined)
        }

        // Signed shear and pinched flanks turn the whole cross-section, including the rim.
        fun axisDp(u: Float) = 18f * torque * u * (1f - u * u)

        private fun profile(u: Float) = lerp(MARBLE_RADIUS_DP, 18f, stretch) *
            (1f - 0.94f * stretch * u * u)

        fun shellScaleY(u: Float) = rim * profile(u)

        fun twistYDp(x: Float, y: Float): Float {
            if (stretch == 0f || rim == 0f) return y
            val u = x / shellSpanDp
            val flank = sqrt(clamp01(1f - stretch * u * u))
            val scale = lerp(1f, flank * profile(u) / MARBLE_RADIUS_DP, rim)
            return axisDp(u) + y * scale
        }
    }

    /**
     * Destination of each vertex of the closed ribbon. The pen runs from (-20, 0)
     * through (-6, 14) to (20, -12). Store the centre and a unit normal separately
     * so all three colour bands follow concentric round caps and the same elbow.
     */
    private class CheckContour(segments: Int) {
        val centre = FloatArray(4 * segments)
        val normal = FloatArray(centre.size)
        val delay = FloatArray(segments + 1) { ease((it.toFloat() / segments - 0.32f) / 0.58f) }

        init {
            val diagonal = sqrt(0.5f)
            val bend = 5.5f
            val inset = bend * diagonal
            val cornerY = 14f - 2f * inset
            for (j in 0 until 2 * segments) {
                val upper = j <= segments
                val t = (if (upper) j else 2 * segments - j).toFloat() / segments
                val side = if (upper) -1f else 1f
                val k = 2 * j
                when {
                    t < 0.10f -> {
                        val a = (-0.75f - side * 0.5f * t / 0.10f) * PI
                        centre[k] = -20f
                        normal[k] = cos(a).toFloat()
                        normal[k + 1] = sin(a).toFloat()
                    }
                    t < 0.325f -> {
                        val d = (14f - inset) * (t - 0.10f) / 0.225f
                        centre[k] = -20f + d
                        centre[k + 1] = d
                        normal[k] = -side * diagonal
                        normal[k + 1] = side * diagonal
                    }
                    t < 0.475f -> {
                        val a = (0.75f - 0.5f * (t - 0.325f) / 0.15f) * PI
                        val x = cos(a).toFloat()
                        val y = sin(a).toFloat()
                        centre[k] = -6f + bend * x
                        centre[k + 1] = cornerY + bend * y
                        normal[k] = side * x
                        normal[k + 1] = side * y
                    }
                    t < 0.90f -> {
                        val d = lerp(inset, 26f, (t - 0.475f) / 0.425f)
                        centre[k] = -6f + d
                        centre[k + 1] = 14f - d
                        normal[k] = side * diagonal
                        normal[k + 1] = side * diagonal
                    }
                    else -> {
                        val a = (-0.25f + side * 0.5f * (1f - t) / 0.10f) * PI
                        centre[k] = 20f
                        centre[k + 1] = -12f
                        normal[k] = cos(a).toFloat()
                        normal[k + 1] = sin(a).toFloat()
                    }
                }
            }
        }
    }

    // The projected width and signed depth are independent of the moving centreline.
    private class Section(size: Int) {
        val profile = FloatArray(size)
        val coreOffset = FloatArray(size)

        fun project(i: Int, taper: Float, angle: Float) {
            val face = cos(angle)
            val side = 0.26f * sin(angle)
            profile[i] = taper * sqrt(face * face + side * side)
            coreOffset[i] = taper * side * 0.8f
        }
    }

    /**
     * Scratch space for one ribbon. The edges of its body and both inner bands pass
     * through the same vortex. Rotating just the centreline would tear the tight turns.
     */
    class RibbonSamples(val segments: Int) {
        val u = FloatArray(segments + 1) { 2f * it / segments - 1f }
        val pulses = FloatArray(u.size)
        private val taper = FloatArray(u.size) { spindle(u[it]) }
        private val tipWeight = FloatArray(u.size) {
            val xx = u[it] * u[it]
            xx * xx
        }
        private val centreX = FloatArray(u.size)
        private val centreY = FloatArray(u.size)
        private val poleOffsets = FloatArray(u.size)
        // Cache both end poses. Only an in-flight turn needs sin/cos for the roll.
        private val rolled = Array(ribbons.size) { index ->
            Section(u.size).apply {
                for (i in u.indices) project(i, taper[i], ribbons[index].twistRadians(u[i]))
            }
        }
        private val flat = Section(u.size).apply { taper.copyInto(profile) }
        private val turning = Section(u.size)
        private var section = flat
        private var width = 0f
        private val checkContour = CheckContour(segments)
        private val checkMix = FloatArray(u.size)
        private var check = 0f
        val points = FloatArray(4 * segments)
        var span = 0f
            private set
        var open = 0f
            private set
        var drift = 0f
            private set
        var alpha = 1f
            private set
        val coreWeight: Float get() = lerp(lerp(0.40f, 0.29f, open), 0.76f, check)
        val middleWeight: Float get() = lerp(0.66f, 0.87f, check)
        val shaderWidth: Float get() = lerp(2.2f, 3f, open) * span

        fun prepare(motion: RibbonMotion, index: Int) {
            val ribbon = ribbons[index]
            val twist = motion.twist
            open = ribbonProgress(twist.open, index)
            check = ease(motion.check)
            // A wider slice of the spectrum over nearly opaque ink inside the ball.
            // Pull the cyan end through the spindle on the way to green.
            drift = colorDrift(ribbon, motion.colorSec, open) - 0.9f * motion.amount(SiriWaveMode.DONE)
            alpha = if (index == ribbons.lastIndex) 1f else lerp(0.98f, 0.78f, open)
            val squeeze = twist.squeeze
            // Preserve each carrier's spacing in the middle. Extend only the flanks
            // to the shared poles, including through the stagger and spring rebound.
            span = lerp(halfSpanDp(twist.reach) * squeeze, DONE_HALF_SPAN_DP, motion.joined)
            val reach = ribbonProgress(twist.reach, index)
            val bodySpan = lerp(
                (halfSpanDp(reach) - abs(ribbon.laneDp) * reach) * squeeze, DONE_HALF_SPAN_DP, motion.joined,
            )
            width = lerp(halfWidthDp(ribbon, open) * squeeze, CHECK_RADIUS_DP, motion.joined)
            val winding = (1f - open) * (1f - motion.joined)
            section = when (winding) {
                1f -> rolled[index]
                0f -> flat
                else -> turning
            }
            val time = motion.phaseSec
            val breath = if (open < 1f) ballBreath(time, ribbon.phase) else 0.0
            val shift = if (open > 0f) carrierShift(time, ribbon.phase) else 0.0
            for (i in u.indices) {
                val x = u[i]
                centreX[i] = x * lerp(bodySpan, span, tipWeight[i])
                val y = if (motion.joined == 1f) 0f else {
                    ribbonBendDp(ribbon, x, open, time, motion.speed, pulses[i], breath, shift)
                }
                val ripple = if (twist.surge == 0f) 0f else {
                    5.5f * twist.surge * taper[i] * sin(6.6 * x + ribbon.phase + twist.phase).toFloat()
                }
                centreY[i] = (y + ripple) * squeeze * (1f - motion.joined)
                // Offset after the vortex and flank pinch. Only DONE closes the last gap.
                poleOffsets[i] = ribbon.poleDp * tipWeight[i] * (1f - motion.joined)
                if (section === turning) {
                    turning.project(i, taper[i], ribbon.twistRadians(x) * winding)
                }
                if (check > 0f) {
                    // Set the short arm down first. The far tip follows by up to 94 ms.
                    checkMix[i] = ease((motion.check - 0.26f * checkContour.delay[i]) / 0.74f)
                }
            }
        }

        /** Walk the upper edge to the right tip, then the lower edge back to the left. */
        fun trace(twist: Twist, weight: Float, outsetDp: Float = 0f) {
            val radius = MARBLE_RADIUS_DP * twist.squeeze
            val radiusSq = radius * radius
            val halfWidth = width * weight + outsetDp
            val inset = width * (1f - weight)
            val profile = section.profile
            val coreOffset = section.coreOffset
            for (j in 0 until 2 * segments) {
                val top = j <= segments
                val i = if (top) j else 2 * segments - j
                var x = centreX[i]
                var y = centreY[i] + coreOffset[i] * inset + profile[i] * (if (top) -halfWidth else halfWidth)
                if (twist.knot > 0f) {
                    val radial = clamp01(1f - (x * x + y * y) / radiusSq)
                    val angle = 4.5f * twist.knot * radial * radial
                    val c = cos(angle)
                    val s = sin(angle)
                    val rotated = x * c - y * s
                    y = x * s + y * c
                    x = rotated
                }
                y = twist.twistYDp(x, y) + poleOffsets[i]
                val k = 2 * j
                if (check > 0f) {
                    val mix = checkMix[i]
                    val radiusDp = CHECK_RADIUS_DP * weight + outsetDp
                    x = lerp(x, checkContour.centre[k] + checkContour.normal[k] * radiusDp, mix)
                    y = lerp(y, checkContour.centre[k + 1] + checkContour.normal[k + 1] * radiusDp, mix)
                }
                points[k] = x
                points[k + 1] = y
            }
        }
    }

    /** Mix two ARGB colours; [f]=0 -> [a], [f]=1 -> [b]. */
    fun mixColor(a: Int, b: Int, f: Float): Int {
        val t = clamp01(f)
        fun ch(shift: Int): Int {
            val ca = (a ushr shift) and 0xFF
            val cb = (b ushr shift) and 0xFF
            return (ca + (cb - ca) * t).toInt().coerceIn(0, 255)
        }
        return (ch(24) shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }

    // Aligned colour stops: a low-luminance body and a narrow, saturated emissive core.
    private val spectrum = intArrayOf(
        0xFF004957.toInt(), 0xFF02236B.toInt(), 0xFF180871.toInt(),
        0xFF410468.toInt(), 0xFF680041.toInt(),
    )
    private val coreSpectrum = intArrayOf(
        0xFF05D8C7.toInt(), 0xFF138EFF.toInt(), 0xFF7164FF.toInt(),
        0xFFAE47FC.toInt(), 0xFFF01C88.toInt(),
    )

    fun colorDrift(ribbon: Ribbon, time: Double, open: Float = 1f): Float =
        ribbon.hueOffset + lerp(0.105f, 0.14f, open) * sin(0.55 * time + 0.38 * ribbon.phase).toFloat()

    fun spectrumColor(u: Float, drift: Float = 0f, core: Boolean = false): Int {
        val stops = if (core) coreSpectrum else spectrum
        val x = clamp01(u + drift) * stops.lastIndex
        val i = min(x.toInt(), stops.lastIndex - 1)
        return mixColor(stops[i], stops[i + 1], x - i)
    }

    fun spectrumStops(core: Boolean = false): IntArray =
        (if (core) coreSpectrum else spectrum).copyOf()

    private fun speedFor(mode: SiriWaveMode): Float = when (mode) {
        SiriWaveMode.WORKING -> 1f
        SiriWaveMode.PAUSED -> 0.48f
        SiriWaveMode.STALLED -> 0.26f
        SiriWaveMode.STOPPED, SiriWaveMode.DONE, SiriWaveMode.ERROR -> 0f
    }

    private fun tintFor(mode: SiriWaveMode): Int = when (mode) {
        SiriWaveMode.WORKING, SiriWaveMode.PAUSED -> 0
        SiriWaveMode.STALLED -> 0xEFFFCA47.toInt()
        SiriWaveMode.STOPPED -> 0xEC6476D6.toInt()
        SiriWaveMode.DONE -> CHECK_GREEN
        SiriWaveMode.ERROR -> 0xF6EE174E.toInt()
    }

    /** A retarget never resets position, phase or the currently visible tint. */
    class RibbonMotion {
        val twist = Twist()
        private var positionMs = 0f
        val progress: Float get() = positionMs / MORPH_MS
        var velocity = 0f
            private set
        var phaseSec = 0.0
            private set
        var colorSec = 0.0
            private set
        private var doneMs = 0f
        val doneProgress: Float get() = doneMs / DONE_MS
        var joined = 0f
            private set
        var check = 0f
            private set
        private var rebound = 0f
        var exit = 0f
            private set
        val finishScale: Float get() = 1f + 0.055f * rebound - 0.14f * exit
        private var fromJoined = 0f
        private var fromCheck = 0f
        private var fromRebound = 0f
        private var fromExit = 0f
        var speed = speedFor(SiriWaveMode.PAUSED)
            private set
        var tint = 0
            private set
        private var fromSpeed = speed
        private var fromTint = tint
        private var blend = 1f
        private val weights = FloatArray(SiriWaveMode.values().size).apply {
            this[SiriWaveMode.PAUSED.ordinal] = 1f
        }
        private val fromWeights = FloatArray(weights.size)
        private var fromShift = 0f
        var errorShiftDp = 0f
            private set
        private val pulseAges = FloatArray(3) { PULSE_END_MS }

        var mode = SiriWaveMode.PAUSED
            set(value) {
                if (value == field) return
                field = value
                beginBlend()
            }

        /** Two distinct terminal events can arrive without a rendered WORKING frame. */
        fun beginCompletion() {
            if (mode == SiriWaveMode.DONE) beginBlend() else mode = SiriWaveMode.DONE
        }

        private fun beginBlend() {
            fromSpeed = speed
            fromTint = tint
            fromShift = errorShiftDp
            fromJoined = joined
            fromCheck = check
            fromRebound = rebound
            fromExit = exit
            if (mode == SiriWaveMode.DONE) doneMs = 0f
            weights.copyInto(fromWeights)
            blend = 0f
        }

        fun amount(state: SiriWaveMode): Float = weights[state.ordinal]

        val waitingBreath: Float
            get() = amount(SiriWaveMode.STALLED) * ease(0.5f + 0.5f * sin(1.86 * colorSec).toFloat())

        val opacity: Float
            get() = (1f - 0.48f * ease(amount(SiriWaveMode.STOPPED)) - 0.22f * waitingBreath) *
                (1f - exit)

        val restingBall: Boolean
            get() = mode == SiriWaveMode.PAUSED && blend == 1f && positionMs == 0f

        // Sleep through the readable part of the check. Wake once for the exit.
        val holdRemainingMs: Float
            get() = if (mode == SiriWaveMode.DONE && doneMs >= CHECK_SETTLED_MS) {
                max(0f, EXIT_START_MS - doneMs)
            } else 0f

        val needsFrame: Boolean
            get() = progress != openTarget(mode) || velocity != 0f || blend < 1f || speed > 0f ||
                (mode == SiriWaveMode.DONE && doneProgress < 1f && holdRemainingMs == 0f)

        fun pulse() {
            if (openTarget(mode) == 0f) return
            // Keep previous wavefronts alive. Coalesce bursts when all slots are busy.
            for (i in pulseAges.indices) {
                if (pulseAges[i] >= PULSE_END_MS) {
                    // The first crest should reach the centre as the tips spring open.
                    pulseAges[i] = min(0f, positionMs - (STRETCH_END_MS - 170f))
                    return
                }
            }
        }

        fun pulseAt(x: Float): Float {
            var sum = 0f
            var follow = 0f
            for (age in pulseAges) {
                if (age < PULSE_MS) sum += (1f - sum) * SiriLogic.pulseAt(x, age)
                if (age > FOLLOW_MS && age < PULSE_END_MS) {
                    follow = max(follow, SiriLogic.pulseAt(x, age - FOLLOW_MS))
                }
            }
            // A small trailing trough never attenuates a fresh crest.
            return sum - (1f - sum) * 0.16f * follow
        }

        private fun advanceTwist(target: Float, dtMs: Float) {
            if (dtMs <= 0f || (progress == target && velocity == 0f)) return
            // End poses already have zero geometric slope. In flight, integrate the
            // incoming velocity through a 64 ms reversal instead of restarting a tween.
            val direction = if (target == 1f) 1f else -1f
            if (positionMs == 0f || positionMs == MORPH_MS) velocity = direction
            val ramp = min(dtMs, 32f * abs(direction - velocity))
            val next = (velocity + direction * ramp / 32f).coerceIn(-1f, 1f)
            positionMs += (velocity + next) * 0.5f * ramp + direction * (dtMs - ramp)
            positionMs = positionMs.coerceIn(0f, MORPH_MS)
            velocity = if (positionMs == 0f || positionMs == MORPH_MS) 0f else next
        }

        fun advance(dtMs: Float) {
            val target = openTarget(mode)
            advanceTwist(target, dtMs)
            if (blend < 1f) {
                blend = clamp01(blend + dtMs / 520f)
                val f = ease(blend)
                for (i in weights.indices) {
                    weights[i] = lerp(fromWeights[i], if (i == mode.ordinal) 1f else 0f, f)
                }
                // Finish an interrupted shake before a subsequent error can start another one.
                errorShiftDp = fromShift * (1f - ease(blend / 0.32f))
                if (mode == SiriWaveMode.ERROR) {
                    val beat = clamp01((blend - 0.38f) / 0.60f)
                    val damping = ease(beat / 0.16f) * (1f - ease(beat))
                    errorShiftDp += 1.75f * damping * sin(beat * 9.42f)
                }
                speed = lerp(fromSpeed, speedFor(mode), f)
                val to = tintFor(mode)
                // Fade a tint through its own transparent colour to avoid dark flashes.
                val a = if (fromTint == 0) to and 0xFFFFFF else fromTint
                val b = if (to == 0) a and 0xFFFFFF else to
                tint = if (blend == 1f) to else mixColor(a, b, f)
            }
            phaseSec += dtMs / 1000.0 * speed
            colorSec += dtMs / 1000.0 * min(1f, 3f * speed)
            for (i in pulseAges.indices) {
                if (pulseAges[i] < PULSE_END_MS) {
                    pulseAges[i] = if (target == 0f && progress == 0f) PULSE_END_MS else pulseAges[i] + dtMs
                }
            }
            if (mode == SiriWaveMode.DONE || doneMs > 0f || joined > 0f) {
                advanceCompletion(dtMs)
            }
            twist.sample(positionMs, joined, amount(SiriWaveMode.DONE))
        }

        private fun advanceCompletion(dtMs: Float) {
            // A new task can interrupt the gather, the pen stroke or even the exit.
            val finishing = mode == SiriWaveMode.DONE
            if (finishing) {
                doneMs = min(DONE_MS.toFloat(), doneMs + dtMs)
            } else if (blend == 1f) {
                doneMs = 0f
            }
            val f = ease(blend)
            val ms = if (finishing) doneMs else 0f
            joined = lerp(fromJoined, between(ms, JOIN_START_MS, JOIN_END_MS), f)
            // Each vertex applies its own easing after its staggered start.
            check = lerp(fromCheck, clamp01((ms - CHECK_START_MS) / (CHECK_END_MS - CHECK_START_MS)), f)
            val lift = between(ms, 680f, 810f) * (1f - between(ms, 810f, CHECK_SETTLED_MS))
            rebound = lerp(fromRebound, lift, f)
            exit = lerp(fromExit, between(ms, EXIT_START_MS, DONE_MS.toFloat()), f)
        }

        /** Hidden behind the input panel, or system animations disabled. */
        fun settle() {
            positionMs = MORPH_MS * openTarget(mode)
            velocity = 0f
            blend = 1f
            weights.fill(0f)
            weights[mode.ordinal] = 1f
            errorShiftDp = 0f
            speed = speedFor(mode)
            tint = tintFor(mode)
            pulseAges.fill(PULSE_END_MS)
            // Reduced motion still needs a visible acknowledgement until window removal.
            doneMs = if (mode == SiriWaveMode.DONE) CHECK_SETTLED_MS else 0f
            exit = 0f
            joined = amount(SiriWaveMode.DONE)
            rebound = 0f
            check = joined
            twist.sample(positionMs, joined, amount(SiriWaveMode.DONE))
        }
    }

    fun isStalled(phase: ControlGate.Phase, lastActionAtMs: Long, nowMs: Long): Boolean =
        phase == ControlGate.Phase.WORKING && lastActionAtMs > 0 &&
            nowMs - lastActionAtMs > STALL_MS

    fun truncateReply(text: String, maxChars: Int = REPLY_MAX_CHARS): String {
        val t = text.trim()
        if (maxChars <= 0) return ""
        if (t.length <= maxChars) return t
        return t.substring(0, safeEnd(t, maxChars - 1)) + "…"
    }

    fun safeEnd(text: String, end: Int): Int =
        if (end in 1 until text.length && text[end - 1].isHighSurrogate() &&
            text[end].isLowSurrogate()
        ) end - 1 else end

    fun doneExpired(snap: ControlGate.Snapshot, now: Long, linger: Long = DONE_MS): Boolean =
        snap.phase == ControlGate.Phase.DONE && now - snap.doneAtMs >= linger

    // A trailing IDLE doesn't cut the check short. A new task or reply takes priority.
    fun ownsCompletion(snap: ControlGate.Snapshot, doneAtMs: Long, lastReplyAtMs: Long): Boolean =
        snap.doneAtMs == doneAtMs &&
            (snap.phase == ControlGate.Phase.DONE || snap.phase == ControlGate.Phase.IDLE) &&
            (snap.replyAtMs <= lastReplyAtMs || snap.reply.isEmpty())

    fun nextEnd(text: String, shown: Int): Int {
        val end = min(text.length, shown + max(1, text.length / 120))
        return if (safeEnd(text, end) < end) end + 1 else end
    }

    fun jsonEscape(s: String): String = buildString(s.length + 8) {
        for (c in s) {
            when (c) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                '\b' -> append("\\b")
                '' -> append("\\f")
                else -> if (c < ' ') append(String.format("\\u%04x", c.code)) else append(c)
            }
        }
    }

    /**
     * Unsolicited user message for the relay. Deliberately NO top-level "id"
     * (that would make it look like an RPC response); the id lives in params.
     */
    fun userMessageJson(id: String, text: String, tsMs: Long): String =
        "{\"method\":\"user_message\",\"params\":{\"id\":\"${jsonEscape(id)}\"," +
            "\"text\":\"${jsonEscape(text)}\",\"ts\":$tsMs}}"
}
