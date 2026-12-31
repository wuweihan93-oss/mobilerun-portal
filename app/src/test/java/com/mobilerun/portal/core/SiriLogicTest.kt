package com.mobilerun.portal.core

import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import kotlin.math.abs

class SiriLogicTest {
    @Before fun setUp() = ControlGate.resetForTest()
    @After fun tearDown() = ControlGate.resetForTest()

    @Test fun remoteStatusCannotUnlockStop() {
        ControlGate.stop()
        ControlGate.pause()
        for (state in listOf("done", "error", "idle", "working", "resume", "reply")) {
            ControlGate.onCustomStatus("hello", state)
            assertEquals(ControlGate.Phase.STOPPED, ControlGate.snapshot().phase)
            for (method in listOf("tap", "sms/send", "input", "triggers/rules/test")) {
                assertNotNull(ControlGate.checkAndRecord(method))
            }
        }
        assertEquals("hello", ControlGate.snapshot().reply)
        ControlGate.resumeLocally()
        assertNull(ControlGate.checkAndRecord("tap"))
    }

    @Test fun pauseSurvivesRepliesAndTerminalUpdates() {
        ControlGate.pause()
        ControlGate.pause()
        for (state in listOf("done", "error", "idle", "reply", "working")) {
            ControlGate.onCustomStatus("hello", state)
            assertNotNull(ControlGate.checkAndRecord("tap"))
        }
        ControlGate.onCustomStatus("", "resume")
        assertNull(ControlGate.checkAndRecord("tap"))
    }

    @Test fun stallRequiresMoreThanFiveSecondsWithoutProgress() {
        ControlGate.onMethod("tap", 100)
        ControlGate.onCustomStatus("hello", "reply", 5000)
        val snap = ControlGate.snapshot()
        assertFalse(SiriLogic.isStalled(snap.phase, snap.lastActionAtMs, 5100))
        assertTrue(SiriLogic.isStalled(snap.phase, snap.lastActionAtMs, 5101))
        assertFalse(SiriLogic.isStalled(ControlGate.Phase.PAUSED, 100, 5101))
    }

    @Test fun completionStaysHiddenUntilNextTask() {
        ControlGate.onCustomStatus("", "done", 200)
        val snap = ControlGate.snapshot()
        assertFalse(SiriLogic.doneExpired(snap, 1799))
        assertTrue(SiriLogic.doneExpired(snap, 1800))
        assertTrue(SiriLogic.doneExpired(snap, 5000))
        ControlGate.onMethod("tap", 6000)
        assertFalse(SiriLogic.doneExpired(ControlGate.snapshot(), 6000))
    }

    @Test fun safeTruncationAndTyping() {
        assertEquals("", SiriLogic.truncateReply("abc", 0))
        assertEquals("a…", SiriLogic.truncateReply("a😀b", 3))
        assertEquals(3, SiriLogic.nextEnd("a😀b", 1))
        ControlGate.onCustomStatus("字".repeat(601), "reply", 1)
        assertEquals("字".repeat(599) + "…", ControlGate.snapshot().reply)
        ControlGate.onCustomStatus("second", "reply", 1)
        assertTrue(ControlGate.snapshot().replyAtMs > 1)
    }

    @Test fun fuseRunsCleanupOnceEvenWhenCleanupThrows() {
        var calls = 0
        val fuse = SiriFuse { calls++; error("teardown") }
        fuse.guard { error("window") }
        fuse.guard { calls++ }
        fuse.trip(Exception())
        assertTrue(fuse.tripped)
        assertEquals(1, calls)
    }

    @Test fun relayEnvelopeHasOnlyNestedId() {
        assertEquals(
            """{"method":"user_message","params":{"id":"abc","text":"说\n\"hi\"\\","ts":123}}""",
            SiriLogic.userMessageJson("abc", "说\n\"hi\"\\", 123),
        )
    }

    @Test fun ribbonsHaveDistinctMotionAndTaperSymmetrically() {
        val ribbons = SiriLogic.ribbons
        assertTrue(ribbons.size in 3..5)
        assertTrue(ribbons.all { it.widthDp > 0f && it.frequency > 0.0 })
        assertEquals(ribbons.size, ribbons.map { it.phase }.distinct().size)
        assertEquals(ribbons.size, ribbons.map { it.frequency }.distinct().size)
        assertTrue(ribbons.map { it.widthDp }.distinct().size > 1)
        assertEquals(1f, SiriLogic.spindle(0f), 0f)
        assertEquals(1f, SiriLogic.envelope(0f), 0f)
        for (step in 1..50) {
            val x = step / 50f
            val prev = (step - 1) / 50f
            assertEquals(SiriLogic.spindle(x), SiriLogic.spindle(-x), 0f)
            assertEquals(SiriLogic.envelope(x), SiriLogic.envelope(-x), 0f)
            assertTrue(SiriLogic.spindle(x) < SiriLogic.spindle(prev))
            assertTrue(SiriLogic.envelope(x) < SiriLogic.envelope(prev))
            assertTrue(SiriLogic.envelope(x) <= SiriLogic.spindle(x))
        }
        assertEquals(0f, SiriLogic.spindle(1f), 0f)
        assertEquals(0f, SiriLogic.envelope(1f), 0f)
    }

    @Test fun sampledEdgesStayInsideGlassAndWaveAreaEvenOnAPulse() {
        val radius = SiriLogic.MARBLE_RADIUS_DP
        for (ribbon in SiriLogic.ribbons) {
            assertTrue(2f * SiriLogic.halfSpanDp(ribbon, 1f) in 220f..280f)
            for (step in -40..40) {
                val x = step / 40f
                val dx = x * SiriLogic.halfSpanDp(ribbon, 0f)
                val taper = SiriLogic.spindle(x)
                for (frame in 0..60) {
                    val t = frame * 0.17
                    val ball = SiriLogic.ribbonYDp(ribbon, x, 0f, t, 1f, 1f)
                    val wave = SiriLogic.ribbonYDp(ribbon, x, 1f, t, 1f, 1f)
                    val mid = SiriLogic.ribbonYDp(ribbon, x, 0.5f, t, 1f, 1f)
                    val dy = abs(ball) + taper * SiriLogic.halfWidthDp(ribbon, 0f)
                    assertTrue(dx * dx + dy * dy < radius * radius)
                    val waveEdge = abs(wave) + taper * SiriLogic.halfWidthDp(ribbon, 1f)
                    assertTrue(waveEdge < SiriLogic.WAVE_HEIGHT_DP / 2f)
                    assertEquals((ball + wave) / 2f, mid, 0.00001f)
                }
            }
        }
    }

    @Test fun staggeredMorphHasBoundedMonotoneEasingAndExactEnds() {
        for (i in SiriLogic.ribbons.indices) {
            assertEquals(0f, SiriLogic.ribbonProgress(0f, i), 0f)
            assertEquals(1f, SiriLogic.ribbonProgress(1f, i), 0f)
            var previous = 0f
            for (step in 0..100) {
                val value = SiriLogic.ribbonProgress(step / 100f, i)
                assertTrue(value in previous..1f)
                if (i > 0 && step == 50) {
                    assertTrue(value < SiriLogic.ribbonProgress(0.5f, i - 1))
                }
                previous = value
            }
        }
    }

    @Test fun dampedSpringReboundsSlightlyAndSettlesAcrossRefreshRates() {
        assertEquals(0f, SiriLogic.springFraction(0f), 0f)
        assertEquals(1f, SiriLogic.springFraction(1f), 0f)
        for (hz in listOf(60, 90, 120, 144)) {
            val motion = SiriLogic.RibbonMotion()
            val dt = 1000f / hz
            motion.mode = SiriWaveMode.WORKING
            var peak = 0f
            for (frame in 1..hz) {
                motion.advance(dt)
                val p = motion.progress
                assertTrue(p in 0f..1.021f)
                assertEquals(SiriLogic.springFraction(frame * dt / SiriLogic.MORPH_MS), p, 0.0015f)
                peak = maxOf(peak, p)
                for ((i, ribbon) in SiriLogic.ribbons.withIndex()) {
                    val open = SiriLogic.ribbonProgress(p, i)
                    assertTrue(open in 0f..1.03f)
                    assertTrue(SiriLogic.halfSpanDp(ribbon, open) < 128f)
                }
            }
            assertTrue(peak in 1.015f..1.021f)
            assertEquals(1f, motion.progress, 0f)
            motion.mode = SiriWaveMode.ERROR
            var lowest = 1f
            var elapsed = 0f
            while (motion.needsFrame && elapsed < 1000f) {
                motion.advance(dt)
                elapsed += dt
                lowest = minOf(lowest, motion.progress)
            }
            assertTrue(lowest in -0.021f..-0.015f)
            assertTrue(elapsed in 700f..850f)
            assertEquals(0f, motion.progress, 0f)
            assertEquals(0f, motion.velocity, 0f)
        }
    }

    @Test fun modeChangesReverseInPlaceAndRepeatedRendersDoNotRestartMorph() {
        val motion = SiriLogic.RibbonMotion()
        motion.mode = SiriWaveMode.WORKING
        repeat(8) { motion.advance(16f) }
        val before = motion.progress
        val velocity = motion.velocity
        val phase = motion.phaseSec
        assertTrue(before in 0.4f..0.6f)
        assertTrue(velocity > 0f)
        motion.mode = SiriWaveMode.PAUSED
        assertEquals(before, motion.progress, 0f)
        assertEquals(velocity, motion.velocity, 0f)
        assertEquals(phase, motion.phaseSec, 0.0)
        repeat(10) {
            val last = motion.progress
            motion.advance(16f)
            if (it == 0) assertTrue(motion.progress > before)
            assertTrue(abs(last - motion.progress) <= 0.08f)
        }
        assertTrue(motion.progress > 0f && motion.progress < before)
        assertTrue(motion.velocity < 0f)
        motion.mode = SiriWaveMode.WORKING
        repeat(55) { motion.advance(16f) }
        assertEquals(1f, motion.progress, 0f)
        motion.mode = SiriWaveMode.STOPPED
        var elapsed = 0
        while (motion.needsFrame && elapsed < 1000) {
            if (elapsed == 500) motion.mode = SiriWaveMode.STOPPED
            motion.advance(10f)
            elapsed += 10
        }
        assertTrue(elapsed in 600..900)
        assertEquals(0f, motion.progress, 0f)
        assertFalse(motion.needsFrame)
    }

    @Test fun onlyWorkingAndStalledSpreadAndOnlyMovingModesKeepRunning() {
        for (mode in SiriWaveMode.values()) {
            val motion = SiriLogic.RibbonMotion()
            motion.mode = SiriWaveMode.WORKING
            motion.settle()
            motion.mode = mode
            val open = mode == SiriWaveMode.WORKING || mode == SiriWaveMode.STALLED
            assertEquals(if (open) 1f else 0f, SiriLogic.openTarget(mode), 0f)
            repeat(50) { motion.advance(16f) }
            assertEquals(SiriLogic.openTarget(mode), motion.progress, 0f)
            if (mode == SiriWaveMode.DONE) {
                assertEquals(0.5f, motion.doneProgress, 0.001f)
                assertTrue(motion.needsFrame)
                repeat(52) { motion.advance(16f) }
                assertEquals(1f, motion.doneProgress, 0f)
                assertEquals(0f, motion.opacity, 0f)
            }
            assertEquals(open || mode == SiriWaveMode.PAUSED, motion.needsFrame)
            if (mode == SiriWaveMode.PAUSED || mode == SiriWaveMode.STALLED) {
                assertTrue(motion.speed > 0f && motion.speed < 0.5f)
                val time = motion.colorSec
                motion.advance(16f)
                assertTrue(motion.colorSec > time)
            }
        }
    }

    @Test fun doneBloomPeaksOnceAfterGatheringAndRingClearsBeforeFade() {
        var previousBloom = 0f
        var previousRing = 0f
        var previousFade = 0f
        for (i in 0..100) {
            val p = i / 100f
            val bloom = SiriLogic.doneBloom(p)
            val ring = SiriLogic.doneRingProgress(p)
            val fade = SiriLogic.doneFade(p)
            assertTrue(bloom in 0f..1f)
            assertTrue(if (i <= 42) bloom >= previousBloom else bloom <= previousBloom)
            assertTrue(ring in previousRing..1f)
            assertTrue(fade in previousFade..1f)
            if (fade > 0f) assertEquals(1f, ring, 0.0001f)
            if (i <= 18 || i >= 88) assertEquals(0f, bloom, 0.0001f)
            previousBloom = bloom
            previousRing = ring
            previousFade = fade
        }
        assertEquals(1f, SiriLogic.doneBloom(0.42f), 0.0001f)
        assertEquals(1f, SiriLogic.doneFade(1f), 0.0001f)
    }

    @Test fun stalledBreathAndErrorShakeGiveWayToDimStationaryStop() {
        val motion = SiriLogic.RibbonMotion()
        motion.mode = SiriWaveMode.STALLED
        motion.settle()
        val start = motion.waitingBreath
        repeat(45) { motion.advance(16f) }
        assertTrue(abs(start - motion.waitingBreath) > 0.2f)
        val warm = motion.tint
        assertTrue((warm ushr 8 and 255) > (warm and 255))
        motion.mode = SiriWaveMode.ERROR
        var peak = 0f
        repeat(55) {
            motion.advance(16f)
            peak = maxOf(peak, abs(motion.errorShiftDp))
        }
        assertTrue(peak in 1f..1.7f)
        assertEquals(0f, motion.errorShiftDp, 0f)
        assertFalse(motion.needsFrame)
        assertTrue((motion.tint ushr 16 and 255) > 200)
        motion.mode = SiriWaveMode.STOPPED
        assertTrue(motion.needsFrame)
        repeat(35) { motion.advance(16f) }
        assertFalse(motion.needsFrame)
        assertTrue(motion.opacity < 0.6f)
        val phase = motion.phaseSec
        val color = motion.colorSec
        motion.advance(500f)
        assertEquals(phase, motion.phaseSec, 0.0)
        assertEquals(color, motion.colorSec, 0.0)
    }

    @Test fun rapidSecondCompletionKeepsVisibleLightAndRunsItsOwnClock() {
        for (elapsed in listOf(800f, 1440f, 1600f)) {
            val motion = SiriLogic.RibbonMotion()
            motion.mode = SiriWaveMode.DONE
            motion.advance(elapsed)
            motion.mode = SiriWaveMode.WORKING
            motion.advance(90f)
            val bloom = motion.bloom
            val ring = motion.ringAlpha
            val opacity = motion.opacity
            motion.mode = SiriWaveMode.DONE
            motion.advance(0f)
            assertEquals(0f, motion.doneProgress, 0f)
            assertEquals(bloom, motion.bloom, 0f)
            assertEquals(ring, motion.ringAlpha, 0f)
            assertEquals(opacity, motion.opacity, 0f)
            motion.advance(700f)
            assertTrue(motion.bloom > 0.95f)
            assertTrue(motion.ringAlpha > 0.6f)
            assertEquals(1f, motion.opacity, 0f)
            motion.advance(900f)
            assertFalse(motion.needsFrame)
            assertEquals(0f, motion.opacity, 0f)
        }
    }

    @Test fun hidingCompactFinishesTheFoldAndAnInterruptedDoneFadesBackIn() {
        val motion = SiriLogic.RibbonMotion()
        motion.mode = SiriWaveMode.WORKING
        motion.settle()
        motion.mode = SiriWaveMode.PAUSED
        motion.advance(300f)
        assertTrue(motion.progress > 0f)
        motion.settle()
        assertEquals(0f, motion.progress, 0f)
        assertTrue(motion.needsFrame)
        motion.mode = SiriWaveMode.DONE
        repeat(47) { motion.advance(30f) }
        val fading = motion.doneProgress
        val opacity = motion.opacity
        assertTrue(opacity in 0.3f..0.7f)
        motion.mode = SiriWaveMode.WORKING
        assertEquals(fading, motion.doneProgress, 0f)
        assertEquals(opacity, motion.opacity, 0f)
        motion.advance(16f)
        assertTrue(motion.opacity > opacity)
        assertEquals(fading, motion.doneProgress, 0f)
        repeat(50) { motion.advance(16f) }
        assertEquals(0f, motion.doneProgress, 0f)
        assertEquals(1f, motion.progress, 0f)
    }

    @Test fun spectrumDriftsSmoothlyWithinThePaletteAndTintCanReverse() {
        assertEquals(0xFF00616A.toInt(), SiriLogic.spectrumColor(0f, -1f))
        assertEquals(0xFF800C51.toInt(), SiriLogic.spectrumColor(1f, 1f))
        fun luma(c: Int) = 0.2126f * (c ushr 16 and 255) +
            0.7152f * (c ushr 8 and 255) + 0.0722f * (c and 255)
        for (i in 0..100) {
            val body = luma(SiriLogic.spectrumColor(i / 100f))
            val core = luma(SiriLogic.spectrumColor(i / 100f, core = true))
            assertTrue(body < 80f)
            assertTrue(core > body + 35f && core < 175f)
        }
        for (ribbon in SiriLogic.ribbons) {
            val drift = SiriLogic.colorDrift(ribbon, 1.0)
            assertEquals(drift, SiriLogic.colorDrift(ribbon, 1.0), 0f)
            assertNotEquals(
                SiriLogic.spectrumColor(0.5f, drift),
                SiriLogic.spectrumColor(0.5f, SiriLogic.colorDrift(ribbon, 5.0)),
            )
            for (i in 0..100) {
                val time = i * 0.26
                val offset = SiriLogic.colorDrift(ribbon, time)
                assertTrue(abs(offset) <= 0.271f)
                assertTrue(abs(SiriLogic.colorDrift(ribbon, time + 0.016) - offset) < 0.002f)
                assertEquals(255, SiriLogic.spectrumColor(0.5f, offset) ushr 24)
            }
        }
        val motion = SiriLogic.RibbonMotion()
        motion.mode = SiriWaveMode.STALLED
        motion.advance(200f)
        val warm = motion.tint
        assertTrue((warm ushr 24) in 1..254)
        motion.mode = SiriWaveMode.WORKING
        assertEquals(warm, motion.tint)
        motion.advance(550f)
        assertEquals(0, motion.tint)
    }

    @Test fun pulseTravelsOutwardAndDecaysWithoutClippingOrRestarting() {
        assertEquals(0f, SiriLogic.pulseAt(0f, 0f), 0f)
        assertEquals(1f, SiriLogic.pulseAt(0f, 170f), 0f)
        assertEquals(0f, SiriLogic.pulseAt(0.8f, 170f), 0f)
        assertEquals(1f, SiriLogic.pulseAt(0.5f, 310f), 0f)
        assertEquals(1f, SiriLogic.pulseAt(-0.5f, 310f), 0f)
        val motion = SiriLogic.RibbonMotion()
        motion.pulse()
        motion.advance(170f)
        assertEquals(0f, motion.pulseAt(0f), 0f)
        motion.mode = SiriWaveMode.WORKING
        motion.settle()
        motion.pulse()
        motion.advance(170f)
        motion.pulse()
        assertEquals(1f, motion.pulseAt(0f), 0f)
        motion.advance(140f)
        assertTrue(motion.pulseAt(0f) in 0f..1f)
        assertEquals(1f, motion.pulseAt(0.5f), 0f)
        motion.advance(SiriLogic.PULSE_MS)
        assertEquals(0f, motion.pulseAt(0.5f), 0f)
    }
}
