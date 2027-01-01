package com.mobilerun.portal.core

import com.mobilerun.portal.core.SiriGesture.Outcome
import com.mobilerun.portal.core.SiriGestureWindow.Bounds
import com.mobilerun.portal.core.SiriGestureWindow.Route
import com.mobilerun.portal.core.SiriGestureWindow.Target
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SiriGestureTest {
    // Example geometry in screen pixels, independent of the actual phone's density.
    private val box = Bounds(216, 106, 768, 276)
    private val address = 600 to 210
    private val search = 600 to 375
    private val outside = 600 to 1000
    private val window = SiriGestureWindow()
    private var injections = 0
    private val callbacks = mutableListOf<() -> Unit>()

    @Before fun setUp() = ControlGate.resetForTest()
    @After fun tearDown() = ControlGate.resetForTest()

    private fun gesture(vararg points: Pair<Int, Int>, durationMs: Long = 50L): SiriGesture {
        val method = if (points.size > 1) "swipe" else "tap"
        return SiriGesture(points.toList(), { ControlGate.rejectionFor(method) == null }, durationMs) { done ->
            injections++
            if (done != null) callbacks.add(done)
            true
        }
    }

    private fun route(
        request: SiriGesture, bounds: Bounds? = box, compact: Boolean = true, touching: Boolean = false,
    ) = window.route(request, bounds, compact, touching)

    private fun dispatch(
        request: SiriGesture, detached: Boolean = true, compact: Boolean = true, touching: Boolean = false,
    ): Boolean {
        val sent = window.dispatchDetached(request, detached, compact, touching) { window.finish(request) }
        if (!sent) window.finish(request)
        return sent
    }

    private fun target(visible: Boolean = true, compact: Boolean = true, completing: Boolean = false) =
        window.target(visible, compact, completing)

    @Test fun visualNeedsTraversalAndZeroWindowAlphaEvenForANonTouchableWindow() {
        for (original in listOf(1f, 0.79f, 0.55f)) {
            val visual = SiriWindowClearance.Visual(original)
            assertFalse(visual.clear(attached = true, windowAlpha = 0f, notTouchable = true))
            visual.traversed = true
            assertFalse(visual.clear(true, original, true))
            assertFalse(visual.clear(true, 0.001f, true))
            assertFalse(visual.clear(true, 0f, false))
            assertFalse(visual.clear(false, 0f, true))
            assertTrue(visual.clear(true, 0f, true))
            assertEquals(original, visual.savedAlpha, 0f)
        }
    }

    @Test fun touchDetachmentAloneAndOneClearedWindowAreInsufficient() {
        val clearance = SiriWindowClearance(startedAtMs = 100)
        assertFalse(clearance.ready(108, detached = true, artworkClear = false, veilClear = false))
        assertFalse(clearance.ready(140, true, true, false))
        assertFalse(clearance.ready(160, true, false, true))
        assertFalse(clearance.ready(180, false, true, true))
        assertFalse(clearance.ready(188, true, true, true))
        assertFalse(clearance.ready(196, true, true, true))
        assertTrue(clearance.ready(204, true, true, true))
    }

    @Test fun fastDisplayCannotInjectOnTheNextVsyncOrCountDuplicateChecks() {
        val clearance = SiriWindowClearance(startedAtMs = 0)
        for (ms in listOf(8L, 8L, 16L, 24L, 31L)) {
            assertFalse(clearance.ready(ms, true, true, true))
        }
        assertTrue(clearance.ready(32, true, true, true))
    }

    @Test fun reappearingWindowResetsTheClearIntervalForOverlappingGestures() {
        val clearance = SiriWindowClearance(startedAtMs = 0)
        assertFalse(clearance.ready(16, true, true, true))
        assertTrue(clearance.ready(33, true, true, true))
        assertTrue(clearance.ready(34, true, true, true))
        assertFalse(clearance.ready(46, true, false, true))
        assertFalse(clearance.ready(64, true, true, true))
        assertTrue(clearance.ready(80, true, true, true))
    }

    @Test fun allReportedChromeCoordinatesWaitForBothWindowsThenDispatchOnce() {
        for (point in listOf(address, 600 to 170, 450 to 250, 450 to 140, 320 to 210)) {
            val tap = gesture(point)
            val clearance = SiriWindowClearance(0)
            assertEquals(Route.DETACH, route(tap))
            val count = injections
            for (ms in listOf(8L, 16L, 24L, 32L, 40L)) {
                if (window.isWaiting(tap) && clearance.ready(ms, true, ms >= 8, ms >= 16)) {
                    assertTrue(dispatch(tap))
                }
                assertEquals(if (ms < 32) count else count + 1, injections)
                assertEquals(Target.NONE, target())
            }
            callbacks.last().invoke()
            assertEquals(Target.COMPACT, target())
        }
    }

    @Test fun userDownDuringClearIntervalPreventsALateSend() {
        val tap = gesture(address)
        val clearance = SiriWindowClearance(0)
        assertEquals(Route.DETACH, route(tap))
        assertFalse(clearance.ready(16, true, true, true))
        window.cancelWaiting()
        assertTrue(clearance.ready(32, true, true, true))
        assertFalse(dispatch(tap))
        assertEquals(Target.COMPACT, target())
        assertEquals(0, injections)
    }

    @Test fun outsideDownBeforeSendCancelsPendingButOurOwnDownCannotCancelNextGesture() {
        assertFalse(window.cancelBeforeFirstSend())
        val pending = gesture(address)
        val other = gesture(search)
        assertEquals(Route.DETACH, route(pending))
        assertEquals(Route.DETACH, route(other))
        assertTrue(window.cancelBeforeFirstSend())
        assertEquals(Target.COMPACT, target())
        assertFalse(dispatch(pending))
        assertFalse(dispatch(other))

        val first = gesture(address)
        val next = gesture(search)
        assertEquals(Route.DETACH, route(first))
        assertTrue(dispatch(first))
        assertEquals(Route.DETACH, route(next))
        assertFalse(window.cancelBeforeFirstSend())
        assertTrue(window.isWaiting(next))
        callbacks.single().invoke()
        assertTrue(dispatch(next))
        callbacks.last().invoke()
        assertEquals(2, injections)
        assertEquals(Target.COMPACT, target())
    }

    @Test fun interruptionRestoresLocalControlAndOldCallbackCannotCloseNewOverlay() {
        val sent = gesture(address)
        val pending = gesture(search)
        assertEquals(Route.DETACH, route(sent))
        assertTrue(dispatch(sent))
        assertEquals(Route.DETACH, route(pending))
        ControlGate.stop()
        window.cancel()
        assertEquals(Target.COMPACT, target())
        assertFalse(dispatch(pending))
        assertEquals(Route.REFUSE, route(gesture(address)))
        ControlGate.resumeLocally()
        val next = gesture(search)
        assertEquals(Route.DETACH, route(next))
        callbacks.single().invoke()
        assertEquals(Target.NONE, target())
        assertTrue(dispatch(next))
        callbacks.last().invoke()
        assertEquals(Target.COMPACT, target())
    }

    @Test fun distinguishTimeoutGateAndHandoffFailuresWithoutDoubleNotification() {
        val reasons = mutableListOf<Outcome>()
        fun request(allowed: Boolean = true, ready: Boolean = true) =
            SiriGesture(listOf(address), { allowed }, 50L, { ready }) { false }.also { tap ->
                tap.onRefused { reasons.add(it) }
            }
        val timedOut = request()
        assertFalse(timedOut.accepted(onMain = false, timeoutMs = 0))
        assertFalse(timedOut.dispatch())
        assertFalse(request(allowed = false).dispatch())
        assertFalse(request(ready = false).dispatch())
        assertFalse(request().dispatch())
        request().refuse()
        assertEquals(
            listOf(Outcome.TIMEOUT, Outcome.BLOCKED, Outcome.NOT_READY, Outcome.SEND_FAILED, Outcome.REFUSED),
            reasons,
        )
    }

    @Test fun chromeAndQqTapsReleaseOnlyOnCallback() {
        for (point in listOf(address, search)) {
            val tap = gesture(point)
            assertEquals(Target.COMPACT, target())
            assertEquals(Route.DETACH, route(tap))
            assertTrue(window.isWaiting(tap))
            assertEquals(Target.NONE, target())
            assertTrue(dispatch(tap))
            assertTrue(tap.accepted(onMain = false, timeoutMs = 0))
            assertFalse(window.isWaiting(tap))
            assertEquals(Target.NONE, target())
            callbacks.last().invoke()
            assertEquals(Target.COMPACT, target())
        }
        assertEquals(2, injections)
    }

    @Test fun boundsUseScreenPixelsAndExcludeBottomAndRight() {
        assertTrue(box.contains(216, 106))
        assertTrue(box.contains(983, 381))
        assertFalse(box.contains(984, 375))
        assertFalse(box.contains(600, 382))
        assertFalse(box.contains(215, 375))
        assertFalse(box.contains(600, 105))
        assertEquals(Route.DIRECT, route(gesture(outside)))
        assertFalse(window.passing)
    }

    @Test fun nearEdgeIsProtectedWithoutChangingTheActualHitArea() {
        val measured = box.copy(top = 80)
        assertFalse(measured.contains(600, 375))
        assertEquals(Route.DETACH, route(gesture(search), measured.padded(24)))
        assertFalse(measured.contains(600, 375))
    }

    @Test fun unmeasuredWindowIsNeverTreatedAsAMiss() {
        for (bounds in listOf(null, box.copy(width = 0).padded(24), box.copy(height = 0))) {
            val tap = gesture(address)
            assertEquals(Route.DETACH, route(tap, bounds))
            assertTrue(dispatch(tap))
            callbacks.last().invoke()
            assertEquals(Route.REFUSE, route(gesture(address), bounds, compact = false))
        }
    }

    @Test fun stillAttachedWindowCannotInjectOrRetryLater() {
        val tap = gesture(address)
        assertEquals(Route.DETACH, route(tap))
        assertFalse(dispatch(tap, detached = false))
        assertFalse(tap.accepted(onMain = false, timeoutMs = 0))
        assertFalse(tap.dispatch())
        assertEquals(0, injections)
        assertEquals(Target.COMPACT, target())
    }

    @Test fun swipesWithEitherEndpointInsideAreProtected() {
        assertEquals(Route.DIRECT, route(gesture(outside, 900 to 450)))
        assertFalse(window.passing)
        assertEquals(Route.DETACH, route(gesture(search, outside)))
        assertEquals(Route.DETACH, route(gesture(outside, search)))
    }

    @Test fun fingerWinsBeforeAndDuringRemovalEvenForOutsideGestures() {
        assertEquals(Route.REFUSE, route(gesture(search), touching = true))
        assertEquals(Route.REFUSE, route(gesture(outside), touching = true))
        val tap = gesture(search)
        assertEquals(Route.DETACH, route(tap))
        assertFalse(dispatch(tap, touching = true))
        assertEquals(0, injections)
        assertEquals(Target.COMPACT, target())
    }

    @Test fun panelCannotBeClearedEvenWhenOpenedDuringRemoval() {
        assertEquals(Target.PANEL, target(compact = false))
        assertEquals(Route.REFUSE, route(gesture(search), compact = false))
        assertEquals(Route.DIRECT, route(gesture(outside), compact = false))
        val tap = gesture(search)
        assertEquals(Route.DETACH, route(tap))
        assertEquals(Target.PANEL, target(compact = false))
        assertFalse(dispatch(tap, compact = false))
        assertEquals(Target.PANEL, target(compact = false))
        assertEquals(0, injections)
    }

    @Test fun completionAndHideStayNonInteractiveAfterCallback() {
        val tap = gesture(address)
        assertEquals(Route.DETACH, route(tap))
        assertTrue(dispatch(tap))
        callbacks.single().invoke()
        assertEquals(Target.NONE, target(completing = true))
        assertEquals(Target.NONE, target(visible = false))
        assertEquals(Target.COMPACT, target())
    }

    @Test fun pauseAndStopAreRecheckedImmediatelyBeforeInjection() {
        val tap = gesture(search)
        assertEquals(Route.DETACH, route(tap))
        ControlGate.pause()
        assertFalse(dispatch(tap))
        assertEquals(Route.REFUSE, route(gesture(outside)))
        ControlGate.resumeLocally()
        val swipe = gesture(search, outside)
        assertEquals(Route.DETACH, route(swipe))
        ControlGate.stop()
        assertFalse(dispatch(swipe))
        assertEquals(Route.REFUSE, route(gesture(search)))
        assertEquals(ControlGate.Phase.STOPPED, ControlGate.snapshot().phase)
        assertEquals(0, injections)
    }

    @Test fun gateIsCheckedAfterTheCallersFinalScreenRead() {
        val tap = SiriGesture(
            listOf(address), { ControlGate.rejectionFor("tap") == null }, 50L,
            ready = {
                ControlGate.pause()
                true
            },
        ) {
            injections++
            true
        }
        assertEquals(Route.DETACH, route(tap))
        assertFalse(dispatch(tap))
        assertEquals(0, injections)
        assertEquals(Target.COMPACT, target())
    }

    @Test fun interruptedTurnCannotInjectEvenWithTheGateOpen() {
        val tap = SiriGesture(listOf(address), { true }, 50L, ready = { false }) {
            injections++
            true
        }
        assertEquals(Route.DETACH, route(tap))
        assertFalse(dispatch(tap))
        assertEquals(0, injections)
        assertEquals(Target.COMPACT, target())
    }

    @Test fun userDownCancelsWaitingButDoesNotReleaseInFlightGesture() {
        val first = gesture(address)
        val pending = gesture(search)
        assertEquals(Route.DETACH, route(first))
        assertTrue(dispatch(first))
        assertEquals(Route.DETACH, route(pending))
        window.cancelWaiting()
        assertFalse(pending.dispatch())
        assertEquals(Target.NONE, target())
        callbacks.single().invoke()
        assertEquals(Target.COMPACT, target())
        assertEquals(1, injections)
    }

    @Test fun teardownCancelsPendingAndOldCallbackCannotRestoreNewWindow() {
        val first = gesture(search)
        assertEquals(Route.DETACH, route(first))
        assertTrue(dispatch(first))
        val pending = gesture(address)
        assertEquals(Route.DETACH, route(pending))
        window.cancel()
        assertFalse(window.passing)
        assertFalse(window.isWaiting(pending))
        assertFalse(pending.dispatch())
        assertEquals(Route.DETACH, route(gesture(search)))
        callbacks.single().invoke()
        assertEquals(Target.NONE, target())
    }

    @Test fun olderCancellationAndWatchdogCannotRestoreOverNewerGesture() {
        val first = gesture(search)
        val next = gesture(address)
        assertEquals(Route.DETACH, route(first))
        assertTrue(dispatch(first))
        assertEquals(Route.DETACH, route(next))
        callbacks.single().invoke()
        assertFalse(window.finish(first))
        assertEquals(Target.NONE, target())
        assertTrue(dispatch(next))
        callbacks.last().invoke()
        assertEquals(Target.COMPACT, target())
    }

    @Test fun missingCallbackRecoveryOutlivesTheEntireStrokeAndIsIdempotent() {
        val swipe = gesture(address, outside, durationMs = 5000L)
        assertTrue(gesture(address).callbackTimeoutMs > 80L)
        assertTrue(swipe.callbackTimeoutMs > 5000L)
        assertEquals(Route.DETACH, route(swipe))
        assertTrue(dispatch(swipe))
        assertTrue(window.finish(swipe))
        assertEquals(Target.COMPACT, target())
        callbacks.single().invoke()
        assertFalse(window.finish(swipe))
    }

    @Test fun timedOutWorkerCannotInjectLater() {
        val tap = gesture(search)
        assertEquals(Route.DETACH, route(tap))
        assertFalse(tap.accepted(onMain = false, timeoutMs = 0))
        assertFalse(dispatch(tap))
        assertEquals(Target.COMPACT, target())
        assertEquals(0, injections)
    }

    @Test fun asyncRefusalIsReportedOnceAndMainThreadNeverWaits() {
        var refusals = 0
        val tap = SiriGesture(listOf(search), { true }, 50L) { false }
        tap.onRefused { refusals++ }
        assertEquals(Route.DETACH, route(tap))
        assertTrue(tap.accepted(onMain = true, timeoutMs = 0))
        assertFalse(dispatch(tap))
        tap.refuse()
        assertEquals(1, refusals)
        assertFalse(tap.accepted(onMain = false, timeoutMs = 0))
        assertEquals(Target.COMPACT, target())
    }
}
