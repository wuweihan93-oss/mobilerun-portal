package com.mobilerun.portal.core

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

/**
 * Pure, unit-testable logic for the Siri-style overlay: waveform heights,
 * spectrum colours, stall detection, reply truncation and the user_message
 * wire format. No Android types here (colours are plain ARGB ints).
 */
object SiriLogic {

    const val BAR_COUNT = 23
    const val STALL_MS = 5000L
    const val REPLY_MAX_CHARS = 600

    // Spectrum stops from the design spec (position -> ARGB).
    private val SPECTRUM_POS = floatArrayOf(0f, 0.18f, 0.38f, 0.56f, 0.74f, 0.88f, 1f)
    private val SPECTRUM_RGB = intArrayOf(
        0x79DCD5, 0x75CAFF, 0x829DFF, 0xAB91F2, 0xE1A6DC, 0xFFE3E8, 0xA6BEFF,
    )

    fun clamp01(v: Float): Float = v.coerceIn(0f, 1f)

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

    /**
     * Spectrum colour at horizontal position [u] (0..1) with a slow drift
     * offset in [-0.12, 0.12]. Brand pink only passes through locally.
     */
    fun spectrumColor(u: Float, drift: Float = 0f): Int {
        val x = clamp01(u + drift)
        var i = 0
        while (i < SPECTRUM_POS.size - 2 && x > SPECTRUM_POS[i + 1]) i++
        val span = SPECTRUM_POS[i + 1] - SPECTRUM_POS[i]
        val f = if (span <= 0f) 0f else (x - SPECTRUM_POS[i]) / span
        return mixColor(
            SPECTRUM_RGB[i] or (0xFF shl 24),
            SPECTRUM_RGB[i + 1] or (0xFF shl 24),
            f,
        )
    }

    /**
     * Height (dp) of bar [index] at time [tSec], per the design formula:
     * multi-sine sum + deterministic continuous noise + gaussian envelope.
     * [amplitude] scales the excursion (1 = working), [pulse] is a decaying
     * 0..1 energy boost from a freshly arrived action.
     */
    fun barHeightDp(index: Int, tSec: Double, amplitude: Float, pulse: Float): Float {
        val i = index.coerceIn(0, BAR_COUNT - 1)
        val x = (i - 11) / 11.0
        val envelope = 0.28 + 0.72 * exp(-2.1 * x * x)
        val noise = sin(2.3 * i + 1.6 * tSec) * cos(1.1 * i - 0.9 * tSec)
        val a = 0.42 * sin(7.2 * tSec + 0.53 * i) +
            0.27 * sin(11.6 * tSec - 0.31 * i) +
            0.18 * sin(4.1 * tSec + 0.81 * i) +
            0.13 * noise
        val base = 4.0 + 24.0 * envelope * clamp01((0.55 + 0.6 * a).toFloat())
        val scaled = 4.0 + (base - 4.0) * amplitude.coerceIn(0f, 1.2f)
        val pulsed = scaled + pulse.coerceIn(0f, 1f) * 6.0 * envelope
        return pulsed.toFloat().coerceIn(4f, 30f)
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

    fun doneExpired(snap: ControlGate.Snapshot, now: Long, linger: Long = 1600L): Boolean =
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

