package com.mobilerun.portal.core

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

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

    const val MORPH_MS = 760f
    const val DONE_MS = 1600L
    const val MARBLE_RADIUS_DP = 24f
    const val WAVE_WIDTH_DP = 240f
    const val WAVE_HEIGHT_DP = 64f
    const val PULSE_MS = 620f

    /** Signed wave number sets the direction of travel independently of the beat. */
    class Ribbon(
        val widthDp: Float,
        val laneDp: Float,
        val phase: Double,
        val frequency: Double,
        val waveNumber: Double,
        val hueOffset: Float,
    )

    // Back to front. Phase in radians, angular frequency in radians/second.
    val ribbons = listOf(
        Ribbon(4.2f, -7.8f, 0.35, 5.45, 5.5, -0.13f),
        Ribbon(3.6f, 7.8f, 2.64, 4.13, -6.1, 0.13f),
        Ribbon(5.6f, 0f, 4.82, 6.27, 7.0, 0f),
    )

    fun clamp01(v: Float): Float = v.coerceIn(0f, 1f)

    fun ease(progress: Float): Float {
        val p = clamp01(progress)
        return p * p * (3f - 2f * p)
    }

    fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t

    fun openTarget(mode: SiriWaveMode): Float = when (mode) {
        SiriWaveMode.WORKING, SiriWaveMode.STALLED -> 1f
        SiriWaveMode.PAUSED, SiriWaveMode.STOPPED, SiriWaveMode.DONE, SiriWaveMode.ERROR -> 0f
    }

    // Closed form of a damped spring. Time and velocity are in units of one transition.
    // The first rebound is exp(-PI * DECAY / OMEGA), about 2% of the travel.
    private const val DECAY = 6.6
    private const val OMEGA = 5.3

    /** Rest-to-rest version for window transforms. Clamp only alpha and touch bounds. */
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

    fun halfSpanDp(ribbon: Ribbon, open: Float): Float =
        lerp(20.5f, WAVE_WIDTH_DP / 2f - abs(ribbon.laneDp), open)

    fun halfWidthDp(ribbon: Ribbon, open: Float): Float =
        ribbon.widthDp * lerp(0.5f, 0.76f, open)

    /** A smooth, finite crest reaches the tips 280 ms after leaving the centre. */
    fun pulseAt(x: Float, ageMs: Float): Float {
        val t = (ageMs - abs(x) * 280f) / (PULSE_MS - 280f)
        return if (t <= 0f || t >= 1f) 0f else envelope(2f * t - 1f)
    }

    /** Centreline in dp. Both endpoints of the morph share a continuously advancing clock. */
    fun ribbonYDp(
        ribbon: Ribbon, x: Float, open: Float, time: Double, speed: Float, pulse: Float,
    ): Float {
        val e = envelope(x)
        val phase = ribbon.phase
        // A shared S bend leaves air between the strands. Only the front one crosses the others.
        val marble = if (open == 1f) 0f else {
            val bend = 2.6 * sin(3.5 * x - 2.4 * time) +
                1.35 * sin(2.6 * x + 1.7 * time + phase)
            val tilt = if (ribbon.laneDp == 0f) 7f else -5f
            tilt * x + ribbon.laneDp * (1f - 0.65f * x * x) + e * bend.toFloat()
        }
        if (open == 0f) return marble
        val beat = ribbon.frequency * time + phase
        val carrier = sin(beat + ribbon.waveNumber * x + 0.58 * sin(1.71 * time + phase))
        val wave = 0.68 * carrier + 0.22 * sin(1.63 * beat - 8.2 * x) +
            0.10 * sin(2.18 * time + phase + 3.7 * x)
        val spread = e * (0.34f * ribbon.laneDp + (12f + 8f * speed) * wave.toFloat() - 6f * pulse)
        return lerp(marble, spread, open)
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
        0xFF00616A.toInt(), 0xFF073982.toInt(), 0xFF281888.toInt(),
        0xFF551080.toInt(), 0xFF800C51.toInt(),
    )
    private val coreSpectrum = intArrayOf(
        0xFF05D8C7.toInt(), 0xFF138EFF.toInt(), 0xFF7164FF.toInt(),
        0xFFAE47FC.toInt(), 0xFFF01C88.toInt(),
    )

    fun colorDrift(ribbon: Ribbon, time: Double): Float =
        ribbon.hueOffset + 0.14f * sin(0.55 * time + 0.38 * ribbon.phase).toFloat()

    fun spectrumColor(u: Float, drift: Float = 0f, core: Boolean = false): Int {
        val stops = if (core) coreSpectrum else spectrum
        val x = clamp01(u + drift) * stops.lastIndex
        val i = min(x.toInt(), stops.lastIndex - 1)
        return mixColor(stops[i], stops[i + 1], x - i)
    }

    fun spectrumStops(core: Boolean = false): IntArray =
        (if (core) coreSpectrum else spectrum).copyOf()

    fun doneBloom(p: Float): Float =
        ease((p - 0.18f) / 0.24f) * (1f - ease((p - 0.42f) / 0.46f))

    fun doneRingProgress(p: Float): Float = ease((p - 0.24f) / 0.52f)

    fun doneFade(p: Float): Float = ease((p - 0.76f) / 0.24f)

    private fun speedFor(mode: SiriWaveMode): Float = when (mode) {
        SiriWaveMode.WORKING -> 1f
        SiriWaveMode.STALLED -> 0.26f
        SiriWaveMode.PAUSED -> 0.23f
        SiriWaveMode.STOPPED, SiriWaveMode.DONE, SiriWaveMode.ERROR -> 0f
    }

    private fun tintFor(mode: SiriWaveMode): Int = when (mode) {
        SiriWaveMode.WORKING, SiriWaveMode.PAUSED -> 0
        SiriWaveMode.STALLED -> 0xEFFFCA47.toInt()
        SiriWaveMode.STOPPED -> 0xFF9A9DA3.toInt()
        SiriWaveMode.DONE -> 0xEF15E699.toInt()
        SiriWaveMode.ERROR -> 0xF6EE174E.toInt()
    }

    /** A retarget never resets position, phase or the currently visible tint. */
    class RibbonMotion {
        var progress = 0f
            private set
        var velocity = 0f
            private set
        var phaseSec = 0.0
            private set
        var colorSec = 0.0
            private set
        var doneProgress = 0f
            private set
        var bloom = 0f
            private set
        var ringProgress = 0f
            private set
        var ringAlpha = 0f
            private set
        private var dim = 0f
        private var fromBloom = 0f
        private var fromRingAlpha = 0f
        private var fromDim = 0f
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
        private val pulseAges = FloatArray(3) { PULSE_MS }

        var mode = SiriWaveMode.PAUSED
            set(value) {
                if (value == field) return
                field = value
                fromSpeed = speed
                fromTint = tint
                fromShift = errorShiftDp
                fromBloom = bloom
                fromRingAlpha = ringAlpha
                fromDim = dim
                if (value == SiriWaveMode.DONE) doneProgress = 0f
                weights.copyInto(fromWeights)
                blend = 0f
            }

        fun amount(state: SiriWaveMode): Float = weights[state.ordinal]

        val waitingBreath: Float
            get() = amount(SiriWaveMode.STALLED) * (0.5f + 0.5f * sin(1.86 * colorSec).toFloat())

        val transition: Float
            get() = envelope(2f * progress - 1f)

        val opacity: Float
            get() = (1f - 0.48f * amount(SiriWaveMode.STOPPED) - 0.22f * waitingBreath) *
                (1f - dim)

        val needsFrame: Boolean
            get() = progress != openTarget(mode) || velocity != 0f || blend < 1f || speed > 0f ||
                (mode == SiriWaveMode.DONE && doneProgress < 1f)

        fun pulse() {
            if (openTarget(mode) == 0f) return
            // Keep previous wavefronts alive. Coalesce bursts when all slots are busy.
            for (i in pulseAges.indices) {
                if (pulseAges[i] >= PULSE_MS) {
                    // Delay only the first crest while the marble opens.
                    pulseAges[i] = min(0f, (progress - 0.55f) * 260f)
                    return
                }
            }
        }

        fun pulseAt(x: Float): Float {
            var sum = 0f
            for (age in pulseAges) {
                if (age < PULSE_MS) sum += (1f - sum) * SiriLogic.pulseAt(x, age)
            }
            return sum
        }

        private fun advanceSpring(target: Float, dtMs: Float) {
            if (progress == target && velocity == 0f) return
            // Exact state transition, including incoming velocity on mid-flight reversals.
            val t = dtMs.toDouble() / MORPH_MS
            val decay = exp(-DECAY * t)
            val c = cos(OMEGA * t)
            val s = sin(OMEGA * t) / OMEGA
            val x = progress - target
            val v = velocity
            progress = target + (decay * (x * c + (v + DECAY * x) * s)).toFloat()
            velocity = (decay * (v * c - (DECAY * v + (DECAY * DECAY + OMEGA * OMEGA) * x) * s)).toFloat()
            if (abs(progress - target) < 0.0012f && abs(velocity) < 0.016f) {
                progress = target
                velocity = 0f
            }
        }

        fun advance(dtMs: Float) {
            val target = openTarget(mode)
            advanceSpring(target, dtMs)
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
                    errorShiftDp += 1.65f * envelope(2f * beat - 1f) * sin(beat * 9.42f)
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
                if (pulseAges[i] < PULSE_MS) {
                    pulseAges[i] = if (target == 0f && progress == 0f) PULSE_MS else pulseAges[i] + dtMs
                }
            }
            if (mode == SiriWaveMode.DONE || doneProgress > 0f || dim > 0f || bloom > 0f) {
                advanceCompletion(dtMs)
            }
        }

        private fun advanceCompletion(dtMs: Float) {
            // Keep the outgoing light independent of the clock of a fast subsequent completion.
            val finishing = mode == SiriWaveMode.DONE
            if (finishing) {
                doneProgress = min(1f, doneProgress + dtMs / DONE_MS)
            } else if (blend == 1f) {
                doneProgress = 0f
            }
            val f = ease(blend)
            bloom = lerp(fromBloom, if (finishing) doneBloom(doneProgress) else 0f, f)
            dim = lerp(fromDim, if (finishing) doneFade(doneProgress) else 0f, f)
            val wave = if (finishing) doneRingProgress(doneProgress) else 0f
            if (wave > 0f) {
                ringProgress = wave
                ringAlpha = bloom * envelope(2f * wave - 1f)
            } else {
                // Let the old ring dissipate in place before the next one expands.
                ringAlpha = fromRingAlpha * (1f - ease(blend / 0.6f))
            }
        }

        /** Hidden behind the input panel, or system animations disabled. */
        fun settle() {
            progress = openTarget(mode)
            velocity = 0f
            blend = 1f
            weights.fill(0f)
            weights[mode.ordinal] = 1f
            errorShiftDp = 0f
            speed = speedFor(mode)
            tint = tintFor(mode)
            pulseAges.fill(PULSE_MS)
            doneProgress = if (mode == SiriWaveMode.DONE) 1f else 0f
            dim = doneProgress
            bloom = 0f
            ringAlpha = 0f
            ringProgress = 0f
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

