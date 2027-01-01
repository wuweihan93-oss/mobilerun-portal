package com.mobilerun.portal.core

import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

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
        val deadline = snap.doneAtMs + SiriLogic.DONE_MS
        assertFalse(SiriLogic.doneExpired(snap, deadline - 1))
        assertTrue(SiriLogic.doneExpired(snap, deadline))
        assertTrue(SiriLogic.doneExpired(snap, 5000))
        ControlGate.onMethod("tap", 6000)
        assertFalse(SiriLogic.doneExpired(ControlGate.snapshot(), 6000))
    }

    @Test fun onlyTheSameCompletionCanDismissTheWindow() {
        ControlGate.onCustomStatus("", "done", 200)
        val done = ControlGate.snapshot()
        fun owns(snap: ControlGate.Snapshot) = SiriLogic.ownsCompletion(snap, done.doneAtMs, done.replyAtMs)
        assertTrue(owns(done))
        assertTrue(owns(done.copy(phase = ControlGate.Phase.IDLE)))
        assertFalse(owns(done.copy(doneAtMs = 201)))
        assertFalse(owns(done.copy(replyAtMs = 205, reply = "result")))
        for (phase in listOf(
            ControlGate.Phase.WORKING, ControlGate.Phase.PAUSED,
            ControlGate.Phase.STOPPED, ControlGate.Phase.ERROR,
        )) {
            assertFalse(owns(done.copy(phase = phase)))
        }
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
        assertEquals(3, ribbons.size)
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

    @Test fun largerMarbleSharesTheSameHitAreaWithTheMeasuredLabel() {
        assertEquals(256f, SiriLogic.COMPACT_WIDTH_DP, 0f)
        assertEquals(92f, SiriLogic.COMPACT_HEIGHT_DP, 0f)
        assertEquals(240f, SiriLogic.WAVE_WIDTH_DP, 0f)
        val diameter = 2f * SiriLogic.MARBLE_RADIUS_DP
        assertEquals(72f, diameter, 0f)
        assertEquals(2f, SiriLogic.WAVE_HEIGHT_DP - diameter, 0f)
        for (density in listOf(1f, 2.5f, 3f)) {
            val w = (SiriLogic.COMPACT_WIDTH_DP * density).toInt()
            for (line in listOf(16f, 20f, 24f, 32f)) {
                val h = ((SiriLogic.COMPACT_HEIGHT_DP - line - SiriLogic.STATUS_GAP_DP) * density).toInt()
                val scale = SiriLogic.drawingScaleY(w, h, density)
                assertTrue(diameter * scale < h)
                if (line == 16f) assertEquals(density, scale, 0f)
                assertTrue(SiriLogic.WAVE_HEIGHT_DP * scale <= h + 0.0001f)
                assertTrue(scale >= 0.78f * density)
            }
        }
    }

    @Test fun marbleHasADarkInwardRim() {
        val radius = SiriLogic.MARBLE_RADIUS_DP
        val stops = SiriLogic.rimStops()
        val colors = SiriLogic.rimColors()
        assertEquals(stops.size, colors.size)
        assertEquals(0f, stops.first(), 0f)
        assertEquals(1f, stops.last(), 0f)
        assertEquals(radius / 6f, SiriLogic.RIM_WIDTH_DP, 0f)
        assertEquals(1f / 6f, 1f - stops[1], 0.0001f)
        assertEquals(0, colors[0] ushr 24)
        assertEquals(0, colors[1] ushr 24)
        for (i in 1..stops.lastIndex) {
            assertTrue(stops[i] > stops[i - 1])
            assertTrue((colors[i] ushr 24) >= (colors[i - 1] ushr 24))
            assertTrue((colors[i] and 0xFFFFFF) == (colors.last() and 0xFFFFFF))
        }
        assertTrue((colors.last() ushr 24) >= 224)
        for (shift in listOf(0, 8, 16)) {
            assertTrue((colors.last() ushr shift and 255) < 32)
            assertTrue((SiriLogic.MARBLE_INK ushr shift and 255) < 64)
        }
        assertTrue((SiriLogic.MARBLE_INK ushr 24) > 200)
    }

    @Test fun tipsShareTwoPolesWithSmallGapsThroughoutThePull() {
        val motion = SiriLogic.RibbonMotion()
        val samples = SiriLogic.RibbonSamples(80)
        val points = samples.points
        val right = 2 * samples.segments
        motion.mode = SiriWaveMode.WORKING
        motion.pulse()
        for (ms in 0..800 step 4) {
            if (ms > 0) motion.advance(4f)
            for (i in samples.u.indices) samples.pulses[i] = motion.pulseAt(samples.u[i])
            val tips = SiriLogic.ribbons.indices.map { index ->
                samples.prepare(motion, index)
                samples.trace(motion.twist, 1f)
                val ends = floatArrayOf(points[0], points[1], points[right], points[right + 1])
                assertTrue(ends[0] < 0f && ends[2] > 0f)
                if (ms == 0 || ms >= 760) {
                    val span = if (ms == 0) 32f else 120f
                    assertEquals(-span, ends[0], 0f)
                    assertEquals(span, ends[2], 0f)
                    assertEquals(ends[1], ends[3], 0f)
                    assertTrue(abs(ends[1]) <= 1.2f)
                }
                // Neither the inner stripe nor the outer haze may bridge the gaps.
                for (weight in listOf(samples.coreWeight, 1f)) {
                    samples.trace(motion.twist, weight, if (weight == 1f) 4f else 0f)
                    assertEquals(ends[1], points[1], 0f)
                    assertEquals(ends[3], points[right + 1], 0f)
                }
                ends
            }
            for (k in listOf(0, 2)) {
                val ys = tips.map { it[k + 1] }.sorted()
                for (i in 1..2) {
                    assertEquals("pole x at ${ms}ms", tips[0][k], tips[i][k], 0.0001f)
                    assertEquals("tip gap at ${ms}ms", 1.2f, ys[i] - ys[i - 1], 0.0001f)
                }
            }
        }
    }

    // trace() walks the upper edge forwards and the lower one backwards.
    private fun FloatArray.halfWidth(i: Int): Float {
        val bottom = (size - 2 * i) % size
        return (this[bottom + 1] - this[2 * i + 1]) / 2f
    }

    @Test fun theBellyIsWidestAndBothTipsAreSharpInBothPoses() {
        val motion = SiriLogic.RibbonMotion()
        val samples = SiriLogic.RibbonSamples(80)
        val mid = samples.segments / 2
        for (mode in listOf(SiriWaveMode.PAUSED, SiriWaveMode.WORKING)) {
            motion.mode = mode
            motion.settle()
            for ((index, ribbon) in SiriLogic.ribbons.withIndex()) {
                samples.prepare(motion, index)
                samples.trace(motion.twist, 1f)
                val body = samples.points
                val max = ribbon.widthDp * if (mode == SiriWaveMode.PAUSED) 1.72f else 0.82f
                assertEquals(max, body.halfWidth(mid), 0.00001f)
                for (i in 0..samples.segments) {
                    val w = body.halfWidth(i)
                    assertEquals(w, body.halfWidth(samples.segments - i), 0.00001f)
                    if (i != mid) assertTrue(w < max)
                    if (i in 1 until samples.segments) assertTrue(w > 0f)
                    if (i == 1 || i == samples.segments - 1) assertTrue(w < 0.04f * max)
                }
                assertEquals(0f, body.halfWidth(0), 0f)
                assertEquals(0f, body.halfWidth(samples.segments), 0f)
            }
        }
    }

    @Test fun fixedThreeHalfTurnsProjectOntoTheEdgesAndMoveTheCoreBetweenSides() {
        val motion = SiriLogic.RibbonMotion()
        val samples = SiriLogic.RibbonSamples(80)
        val arches = mutableListOf<Float>()
        for ((index, ribbon) in SiriLogic.ribbons.withIndex()) {
            val head = ribbon.twistRadians(-1f)
            val tail = ribbon.twistRadians(1f)
            assertEquals(3.0 * PI, (tail - head).toDouble(), 0.000001)
            assertEquals(-1f, cos(tail - head), 0.00001f)
            assertEquals(0f, ribbon.twistRadians(0f), 0f)
            samples.prepare(motion, index)
            samples.trace(motion.twist, 1f)
            val body = samples.points.copyOf()
            samples.trace(motion.twist, samples.coreWeight)
            val core = samples.points
            val mid = samples.segments / 2
            arches.add(body[2 * mid + 1] + body.halfWidth(mid))
            for (i in 1 until samples.segments) {
                val u = samples.u[i]
                val angle = ribbon.twistRadians(u)
                assertTrue(angle > ribbon.twistRadians(samples.u[i - 1]))
                val width = body.halfWidth(mid) * SiriLogic.spindle(u)
                val face = cos(angle)
                val side = 0.26f * sin(angle)
                assertEquals(width * sqrt(face * face + side * side), body.halfWidth(i), 0.00001f)
                val axis = body[2 * i + 1] + body.halfWidth(i)
                val stripe = core[2 * i + 1] + core.halfWidth(i)
                assertEquals(width * side * 0.8f * (1f - samples.coreWeight), stripe - axis, 0.00001f)
                assertTrue(abs(stripe - axis) + core.halfWidth(i) < body.halfWidth(i))
            }
        }
        assertTrue(arches.min() < -10f && arches.max() > 10f && arches.any { abs(it) < 3f })
    }

    @Test fun pausedBandsAreThickerAndBreatheOutOfPhaseBetweenFixedPoles() {
        val samples = SiriLogic.RibbonSamples(80)
        val mid = samples.segments / 2
        val peaks = mutableListOf<Int>()
        for ((index, ribbon) in SiriLogic.ribbons.withIndex()) {
            val wide = SiriLogic.halfWidthDp(ribbon, 0f)
            assertTrue(wide / SiriLogic.halfWidthDp(ribbon, 1f) in 2f..2.15f)
            val ball = SiriLogic.RibbonMotion()
            val centres = mutableListOf<Float>()
            val flanks = mutableListOf<Float>()
            for (frame in 0..360) {
                if (frame > 0) ball.advance(1000f / 30f)
                samples.prepare(ball, index)
                samples.trace(ball.twist, 1f)
                val points = samples.points
                assertEquals(wide, points.halfWidth(mid), 0.00001f)
                assertEquals(ribbon.poleDp, points[1], 0f)
                assertEquals(ribbon.poleDp, points[2 * samples.segments + 1], 0f)
                val centre = points[2 * mid + 1] + wide
                if (frame > 0) assertTrue(abs(centre - centres.last()) < 0.65f)
                centres.add(centre)
                flanks.add(points[2 * 72 + 1] + points.halfWidth(72))
                for (j in points.indices step 2) {
                    val x = points[j]
                    val y = points[j + 1]
                    assertTrue(x * x + y * y < 36f * 36f)
                }
            }
            assertTrue(centres.max() - centres.min() in 7f..10f)
            assertTrue(flanks.max() - flanks.min() in 0.5f..1.4f)
            assertTrue(ball.restingBall && ball.needsFrame)
            peaks.add((0 until 100).maxBy { centres[it] })
        }
        assertEquals(3, peaks.distinct().size)
    }

    @Test fun pausedColorsFlowWithinTheSaturatedPaletteAfterAnyTint() {
        val samples = SiriLogic.RibbonSamples(80)
        val motion = SiriLogic.RibbonMotion()
        for (start in listOf(SiriWaveMode.WORKING, SiriWaveMode.STALLED, SiriWaveMode.ERROR)) {
            motion.mode = start
            motion.settle()
            motion.advance(1234f)
            motion.mode = SiriWaveMode.PAUSED
            motion.advance(SiriLogic.MORPH_MS)
            assertTrue(motion.needsFrame && motion.restingBall)
            assertEquals(0, motion.tint)
            assertEquals(1f, motion.opacity, 0f)
            for ((i, ribbon) in SiriLogic.ribbons.withIndex()) {
                samples.prepare(motion, i)
                assertEquals(SiriLogic.colorDrift(ribbon, motion.colorSec, 0f), samples.drift, 0f)
                val offsets = (0..120).map { SiriLogic.colorDrift(ribbon, it * 0.1, 0f) }
                assertTrue(offsets.max() - offsets.min() > 0.20f)
                assertTrue(offsets.all { abs(it - ribbon.hueOffset) <= 0.106f })
                assertTrue(samples.alpha >= 0.98f)
                assertEquals(0.40f, samples.coreWeight, 0f)
                for (u in samples.u) {
                    val t = 0.5f + u * samples.span / samples.shaderWidth
                    for (core in listOf(false, true)) {
                        val color = SiriLogic.spectrumColor(t, samples.drift, core)
                        val r = color ushr 16 and 255
                        val g = color ushr 8 and 255
                        val b = color and 255
                        assertTrue(maxOf(r, g, b) - minOf(r, g, b) > 70)
                    }
                }
            }
        }
    }

    @Test fun twistBuildsInsideTheCircleThenPullsBothFlanksAndReleasesTheRim() {
        val twist = SiriLogic.Twist()
        var surge = 0f
        var knot = 0f
        var stretch = 0f
        var open = 0f
        var rim = 1f
        var phase = 0f
        for (ms in 0..760) {
            twist.sample(ms.toFloat())
            assertTrue(twist.surge in 0f..1f && twist.knot in 0f..1f)
            assertTrue(if (ms <= 160) twist.surge >= surge else twist.surge <= surge)
            assertTrue(if (ms <= 320) twist.knot >= knot else twist.knot <= knot)
            assertTrue(twist.phase >= phase)
            assertTrue(twist.stretch in stretch..1f)
            assertTrue(twist.open in open..1f)
            assertTrue(twist.rim in 0f..rim)
            if (ms <= 160) assertEquals(0f, twist.knot, 0f)
            if (ms <= 320) {
                assertEquals(SiriLogic.MARBLE_RADIUS_DP, twist.shellSpanDp, 0f)
                assertEquals(SiriLogic.MARBLE_RADIUS_DP, twist.shellScaleY(0.8f), 0f)
                assertEquals(0f, twist.open, 0f)
            }
            if (ms == 160) {
                assertEquals(1f, twist.surge, 0f)
                assertEquals(0.945f, twist.squeeze, 0.00001f)
            }
            if (ms == 320) {
                assertEquals(1f, twist.knot, 0f)
                assertEquals(0.76f, twist.squeeze, 0.00001f)
            }
            if (ms == 470) {
                assertTrue(twist.shellSpanDp > SiriLogic.MARBLE_RADIUS_DP)
                assertTrue(twist.axisDp(0.5f) > 5f)
                assertEquals(-twist.axisDp(0.5f), twist.axisDp(-0.5f), 0f)
                assertTrue(twist.shellScaleY(0.9f) < twist.shellScaleY(0f) * 0.65f)
                assertEquals(twist.shellScaleY(0.9f), twist.shellScaleY(-0.9f), 0f)
            }
            if (ms <= 620) assertEquals(1f, twist.rim, 0f)
            if (ms >= 620) {
                assertEquals(1f, twist.stretch, 0f)
                assertEquals(0f, twist.knot, 0f)
            }
            surge = twist.surge
            knot = twist.knot
            stretch = twist.stretch
            open = twist.open
            rim = twist.rim
            phase = twist.phase
        }
        assertEquals(0f, surge, 0f)
        assertEquals(0f, rim, 0f)
        assertEquals(1f, open, 0f)
        assertEquals(1f, twist.reach, 0f)
        assertEquals(0f, twist.shellScaleY(0f), 0f)
    }

    @Test fun tracedBandsStayInsideTheViewAndReallyWindIntoAKnot() {
        val motion = SiriLogic.RibbonMotion()
        val samples = SiriLogic.RibbonSamples(80)
        val points = samples.points
        motion.mode = SiriWaveMode.WORKING
        motion.pulse()
        var folds = 0
        for (ms in 0..760 step 4) {
            if (ms > 0) motion.advance(4f)
            for (i in samples.u.indices) samples.pulses[i] = motion.pulseAt(samples.u[i])
            for (index in SiriLogic.ribbons.indices) {
                samples.prepare(motion, index)
                for (weight in listOf(1f, 0.66f, 0.4f)) {
                    samples.trace(motion.twist, weight)
                    assertSame(points, samples.points)
                    for (j in points.indices step 2) {
                        val x = points[j]
                        val y = points[j + 1]
                        if (ms <= 320) {
                            val r = SiriLogic.MARBLE_RADIUS_DP
                            assertTrue(x * x + y * y < r * r)
                        }
                        assertTrue(abs(x) < 128f && abs(y) < 32f)
                        // A rotated edge doubles back in x. A graph y(x) never can.
                        if (ms == 320 && j in 2..160 && x < points[j - 2]) folds++
                    }
                }
            }
        }
        assertTrue(folds > 0)
    }

    @Test fun spreadPreservesTheCarrierAndPulseWithWiderCentresAndSharedSpan() {
        val motion = SiriLogic.RibbonMotion()
        val samples = SiriLogic.RibbonSamples(80)
        motion.mode = SiriWaveMode.WORKING
        motion.settle()
        samples.pulses.fill(1f)
        repeat(60) {
            motion.advance(170f)
            for ((index, ribbon) in SiriLogic.ribbons.withIndex()) {
                samples.prepare(motion, index)
                samples.trace(motion.twist, 1f)
                assertEquals(120f, samples.span, 0f)
                assertEquals(3f * samples.span, samples.shaderWidth, 0f)
                assertEquals(0.29f, samples.coreWeight, 0f)
                assertEquals(if (index == 2) 1f else 0.78f, samples.alpha, 0f)
                assertEquals(SiriLogic.colorDrift(ribbon, motion.colorSec), samples.drift, 0f)
                for (i in samples.u.indices) {
                    val x = samples.u[i]
                    val tip = x * x * x * x
                    val y = ribbon.poleDp * tip + SiriLogic.ribbonBendDp(ribbon, x, 1f, motion.phaseSec, 1f, 1f)
                    val w = SiriLogic.spindle(x) * ribbon.widthDp * 0.82f
                    val oldX = x * (120f - abs(ribbon.laneDp))
                    if (abs(x) <= 0.5f) assertEquals(oldX, samples.points[2 * i], 0.25f)
                    if (i > 0) assertTrue(samples.points[2 * i] > samples.points[2 * i - 2])
                    assertEquals(y - w, samples.points[2 * i + 1], 0.00001f)
                    assertTrue(abs(y) + w < SiriLogic.WAVE_HEIGHT_DP / 2f)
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

    @Test fun pullReboundsOnceAndReverseRetracesTheClockAtDifferentRefreshRates() {
        assertEquals(0f, SiriLogic.springFraction(0f), 0f)
        assertEquals(1f, SiriLogic.springFraction(1f), 0f)
        for (hz in listOf(60, 90, 120, 144)) {
            val motion = SiriLogic.RibbonMotion()
            val dt = 1000f / hz
            motion.mode = SiriWaveMode.WORKING
            var peak = 0f
            var previous = 0f
            var elapsed = 0f
            while (elapsed < 800f) {
                motion.advance(dt)
                elapsed += dt
                val reach = motion.twist.reach
                assertTrue(reach in 0f..1.021f)
                if (peak > previous) assertTrue(reach <= previous + 0.00001f)
                peak = maxOf(peak, reach)
                previous = reach
                assertEquals(minOf(elapsed / SiriLogic.MORPH_MS, 1f), motion.progress, 0.00001f)
                assertEquals(1f, motion.opacity, 0f)
            }
            assertTrue(peak in 1.014f..1.021f)
            assertEquals(1f, motion.progress, 0f)
            motion.mode = SiriWaveMode.PAUSED
            val forward = SiriLogic.Twist()
            elapsed = 0f
            while (!motion.restingBall && elapsed < 1000f) {
                motion.advance(dt)
                elapsed += dt
                forward.sample(SiriLogic.MORPH_MS - elapsed)
                assertEquals(forward.knot, motion.twist.knot, 0.00001f)
                assertEquals(forward.reach, motion.twist.reach, 0.00001f)
                assertEquals(forward.rim, motion.twist.rim, 0.00001f)
                assertEquals(1f, motion.opacity, 0f)
            }
            assertTrue(elapsed in 759.99f..(760.01f + dt))
            assertEquals(0f, motion.progress, 0f)
            assertEquals(0f, motion.velocity, 0f)
            assertTrue(motion.needsFrame && motion.restingBall)
        }
    }

    @Test fun modeChangesReverseInPlaceAndRepeatedRendersDoNotRestartMorph() {
        val motion = SiriLogic.RibbonMotion()
        motion.mode = SiriWaveMode.WORKING
        repeat(30) { motion.advance(16f) }
        val before = motion.progress
        val velocity = motion.velocity
        val phase = motion.phaseSec
        assertTrue(before in 0.6f..0.7f)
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
                assertEquals(800f / SiriLogic.DONE_MS, motion.doneProgress, 0.001f)
                assertTrue(motion.needsFrame)
                motion.advance(SiriLogic.DONE_MS - 800f)
                assertEquals(1f, motion.doneProgress, 0f)
                assertEquals(0f, motion.opacity, 0f)
            }
            assertEquals(open || mode == SiriWaveMode.PAUSED, motion.needsFrame)
            if (mode == SiriWaveMode.PAUSED) {
                assertEquals(0, motion.tint)
                assertEquals(0.48f, motion.speed, 0.00001f)
                val time = motion.colorSec
                motion.advance(500f)
                assertTrue(motion.colorSec > time)
            }
            if (mode == SiriWaveMode.STALLED) {
                assertTrue(motion.speed > 0f && motion.speed < 0.5f)
                val time = motion.colorSec
                motion.advance(16f)
                assertTrue(motion.colorSec > time)
            }
        }
    }

    @Test fun doneGathersTheSameThreeContoursAndLeadsWithTheShortArm() {
        val motion = SiriLogic.RibbonMotion()
        motion.mode = SiriWaveMode.WORKING
        motion.settle()
        motion.beginCompletion()
        val samples = SiriLogic.RibbonSamples(80)
        val previous = Array(3) { FloatArray(samples.points.size) }
        var joined = 0f
        var check = 0f
        for (ms in 0..940 step 4) {
            if (ms > 0) motion.advance(4f)
            assertTrue(motion.joined in joined..1f)
            assertTrue(motion.check in check..1f)
            assertEquals(1f, motion.opacity, 0f)
            if (ms <= 220) assertEquals(0f, motion.joined, 0f)
            if (ms <= 480) assertEquals(0f, motion.check, 0f)
            for (index in SiriLogic.ribbons.indices) {
                samples.prepare(motion, index)
                samples.trace(motion.twist, 1f)
                val points = samples.points
                val last = previous[index]
                if (ms > 0) {
                    for (j in points.indices) assertTrue(abs(points[j] - last[j]) < 3f)
                }
                points.copyInto(last)
                if (ms >= 520) assertArrayEquals(previous[0], points, 0.00001f)
            }
            if (ms in 220..480) {
                val gap = previous[1][1] - previous[0][1]
                assertEquals(2.4f * (1f - motion.joined), gap, 0.00001f)
            }
            if (ms >= 520) {
                assertEquals(1f, motion.joined, 0f)
                assertEquals(0f, motion.twist.rim, 0f)
                assertEquals(0f, motion.twist.knot, 0f)
                assertEquals(SiriLogic.CHECK_GREEN, motion.tint)
            }
            if (ms == 560) {
                // Left tip is already moving, right tip still belongs to the spindle.
                assertTrue(samples.points[0] < -17f)
                assertEquals(17f, samples.points[2 * samples.segments], 0.00001f)
            }
            if (ms == 808) assertTrue(motion.finishScale in 1.05f..1.0551f)
            if (ms >= 840) assertEquals(1f, motion.check, 0f)
            joined = motion.joined
            check = motion.check
        }
        assertEquals(1f, motion.finishScale, 0f)
    }

    @Test fun checkHasTwoUnequalDiagonalArmsRoundEndsAndAGreenCore() {
        val motion = SiriLogic.RibbonMotion()
        motion.mode = SiriWaveMode.DONE
        motion.settle() // disabled animations must show the check, too
        assertFalse(motion.needsFrame)
        assertEquals(1f, motion.opacity, 0f)
        assertEquals(1f, motion.check, 0f)
        val green = motion.tint
        assertEquals(255, green ushr 24)
        assertTrue((green ushr 8 and 255) > 200)
        assertTrue((green ushr 16 and 255) < 70 && (green and 255) < 150)
        val samples = SiriLogic.RibbonSamples(80)
        samples.prepare(motion, 2)
        assertTrue(samples.coreWeight > 0.7f)
        val p = samples.points
        for (weight in listOf(1f, samples.middleWeight, samples.coreWeight)) {
            samples.trace(motion.twist, weight)
            val radius = 4.3f * weight
            for (i in 0..8) {
                val l = 2 * i
                val r = 2 * (samples.segments - i)
                assertEquals(radius, sqrt((p[l] + 20f) * (p[l] + 20f) + p[l + 1] * p[l + 1]), 0.0001f)
                val dx = p[r] - 20f
                val dy = p[r + 1] + 12f
                assertEquals(radius, sqrt(dx * dx + dy * dy), 0.0001f)
            }
            fun centre(i: Int, axis: Int) = (p[2 * i + axis] + p[p.size - 2 * i + axis]) / 2f
            assertEquals(-6f, centre(32, 0), 0.001f)
            assertTrue(centre(32, 1) > 11f)
            assertEquals(20f, centre(16, 1) - centre(16, 0), 0.001f)
            assertEquals(8f, centre(56, 1) + centre(56, 0), 0.001f)
        }
    }

    @Test fun checkHoldsWithoutRedrawThenExitsOnceWithoutCollapsingToADot() {
        val motion = SiriLogic.RibbonMotion()
        motion.beginCompletion()
        motion.advance(SiriLogic.CHECK_SETTLED_MS)
        assertTrue(motion.holdRemainingMs >= 550f)
        assertFalse(motion.needsFrame)
        assertEquals(1f, motion.check, 0f)
        motion.advance(motion.holdRemainingMs)
        assertEquals(1f, motion.opacity, 0f)
        assertTrue(motion.needsFrame)
        val exitMs = SiriLogic.DONE_MS - SiriLogic.EXIT_START_MS
        assertEquals(200f, exitMs, 0f)
        motion.advance(exitMs / 2f)
        assertEquals(0.5f, motion.opacity, 0.00001f)
        assertTrue(motion.finishScale in 0.9f..1f)
        motion.advance(exitMs / 2f)
        assertEquals(0f, motion.opacity, 0f)
        assertTrue(motion.finishScale > 0.8f)
        assertEquals(1f, motion.doneProgress, 0f)
        assertFalse(motion.needsFrame)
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
        assertTrue((motion.tint and 255) > (motion.tint ushr 16 and 255) + 80)
        val phase = motion.phaseSec
        val color = motion.colorSec
        motion.advance(500f)
        assertEquals(phase, motion.phaseSec, 0.0)
        assertEquals(color, motion.colorSec, 0.0)
    }

    @Test fun duplicateUpdatesKeepTheCheckButADistinctCompletionCanRestartIt() {
        val motion = SiriLogic.RibbonMotion()
        motion.beginCompletion()
        motion.advance(1200f)
        motion.mode = SiriWaveMode.DONE
        assertEquals(320f, motion.holdRemainingMs, 0f)
        assertFalse(motion.needsFrame)
        motion.beginCompletion()
        assertEquals(0f, motion.doneProgress, 0f)
        assertEquals(1f, motion.check, 0f)
        assertTrue(motion.needsFrame)
        motion.advance(SiriLogic.CHECK_SETTLED_MS)
        assertEquals(580f, motion.holdRemainingMs, 0f)
    }

    @Test fun rapidSecondCompletionPreservesTheCurrentShapeAndRunsItsOwnClock() {
        for (elapsed in listOf(380f, 640f, 800f, 1440f, 1620f, 1720f)) {
            val motion = SiriLogic.RibbonMotion()
            motion.mode = SiriWaveMode.DONE
            motion.advance(elapsed)
            motion.mode = SiriWaveMode.WORKING
            motion.advance(90f)
            val scale = motion.finishScale
            val check = motion.check
            val joined = motion.joined
            val opacity = motion.opacity
            motion.mode = SiriWaveMode.DONE
            motion.advance(0f)
            assertEquals(0f, motion.doneProgress, 0f)
            assertEquals(scale, motion.finishScale, 0f)
            assertEquals(check, motion.check, 0f)
            assertEquals(joined, motion.joined, 0f)
            assertEquals(opacity, motion.opacity, 0f)
            motion.advance(SiriLogic.CHECK_SETTLED_MS)
            assertEquals(1f, motion.check, 0f)
            assertEquals(1f, motion.joined, 0f)
            assertEquals(1f, motion.opacity, 0f)
            motion.advance(SiriLogic.DONE_MS - SiriLogic.CHECK_SETTLED_MS)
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
        assertTrue(motion.restingBall && motion.needsFrame)
        motion.mode = SiriWaveMode.DONE
        motion.advance(SiriLogic.EXIT_START_MS + 100f)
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
        val edges = intArrayOf(
            0xFF004957.toInt(), 0xFF02236B.toInt(), 0xFF180871.toInt(),
            0xFF410468.toInt(), 0xFF680041.toInt(),
        )
        assertArrayEquals(edges, SiriLogic.spectrumStops())
        assertEquals(edges.first(), SiriLogic.spectrumColor(0f, -1f))
        assertEquals(edges.last(), SiriLogic.spectrumColor(1f, 1f))
        fun luma(c: Int) = 0.2126f * (c ushr 16 and 255) +
            0.7152f * (c ushr 8 and 255) + 0.0722f * (c and 255)
        for (i in 0..100) {
            val body = luma(SiriLogic.spectrumColor(i / 100f))
            val core = luma(SiriLogic.spectrumColor(i / 100f, core = true))
            assertTrue(body < 60f)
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

    @Test fun openingPulseWaitsForThePullAndReachesTheCentreAsTheRimReleases() {
        val motion = SiriLogic.RibbonMotion()
        motion.mode = SiriWaveMode.WORKING
        motion.pulse()
        motion.advance(SiriLogic.KNOT_END_MS)
        assertEquals(0f, motion.pulseAt(0f), 0f)
        motion.advance(SiriLogic.STRETCH_END_MS - SiriLogic.KNOT_END_MS)
        assertEquals(1f, motion.pulseAt(0f), 0f)
        motion.advance(SiriLogic.MORPH_MS - SiriLogic.STRETCH_END_MS)
        assertEquals(1f, motion.pulseAt(0.5f), 0f)
        motion.advance(100f)
        assertEquals(-0.16f, motion.pulseAt(0f), 0.00001f)
        motion.advance(500f)
        assertEquals(0f, motion.pulseAt(0f), 0f)
    }
}
