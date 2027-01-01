package com.mobilerun.portal.core

import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** One remote gesture, from the RPC thread through the last check on the UI thread. */
internal class SiriGesture(
    private val points: List<Pair<Int, Int>>,
    private val allowed: () -> Boolean,
    durationMs: Long,
    private val ready: () -> Boolean = { true },
    private val inject: SiriGesture.(finished: (() -> Unit)?) -> Boolean,
) {
    enum class Outcome { SENT, REFUSED, NOT_READY, BLOCKED, SEND_FAILED, TIMEOUT, INTERRUPTED }

    private val result = CompletableFuture<Outcome>()
    val traceId = System.identityHashCode(this).toString(16)
    val coordinates get() = points.joinToString(limit = 4)

    // Recovery only if Android loses the callback. Never expire partway through a long swipe.
    val callbackTimeoutMs = durationMs + 1_500L

    fun hits(bounds: SiriGestureWindow.Bounds): Boolean = points.any { (x, y) -> bounds.contains(x, y) }

    fun onRefused(callback: (Outcome) -> Unit) {
        result.thenAccept { if (it != Outcome.SENT) callback(it) }
    }

    val pending: Boolean get() = !result.isDone && allowed()

    fun refuse() = reject(Outcome.REFUSED)

    @Synchronized
    private fun reject(reason: Outcome) {
        result.complete(reason)
    }

    // Serialize the last gate check and handoff with cancellation by the waiting RPC thread.
    @Synchronized
    fun dispatch(finished: (() -> Unit)? = null): Boolean {
        // A caller's final screen check can involve a blocking accessibility read.
        // Check the gate after that read, immediately before submitting the stroke.
        if (result.isDone) return false
        val outcome = when {
            !ready() -> Outcome.NOT_READY
            !pending -> Outcome.BLOCKED
            inject(finished) -> Outcome.SENT
            else -> Outcome.SEND_FAILED
        }
        result.complete(outcome)
        return outcome == Outcome.SENT
    }

    /** Only RPC workers wait for dispatch. Main-thread scroll callers just enqueue the gesture. */
    fun accepted(onMain: Boolean, timeoutMs: Long): Boolean {
        if (onMain) return result.getNow(Outcome.SENT) == Outcome.SENT
        return try {
            result.get(timeoutMs, TimeUnit.MILLISECONDS) == Outcome.SENT
        } catch (_: TimeoutException) {
            reject(Outcome.TIMEOUT)
            result.join() == Outcome.SENT
        } catch (_: InterruptedException) {
            reject(Outcome.INTERRUPTED)
            Thread.currentThread().interrupt()
            result.join() == Outcome.SENT
        }
    }
}

/**
 * Shared by overlapping requests from touch removal until the last callback.
 * Start counting only after BOTH relayout traversals and local input detachment.
 * A later frame gives WM time to publish input windows, even at 120 Hz. Android
 * exposes no InputDispatcher acknowledgement to an accessibility service.
 */
internal class SiriWindowClearance(val startedAtMs: Long) {
    private companion object {
        const val MIN_REMOVAL_MS = 32L
        const val MIN_CLEAR_MS = 16L
    }

    class Visual(val savedAlpha: Float) {
        var traversed = false
        fun clear(attached: Boolean, windowAlpha: Float, notTouchable: Boolean) =
            traversed && attached && windowAlpha == 0f && notTouchable
    }

    private var firstClearFrameMs: Long? = null

    fun ready(nowMs: Long, detached: Boolean, artworkClear: Boolean, veilClear: Boolean): Boolean {
        if (!detached || !artworkClear || !veilClear) {
            firstClearFrameMs = null
            return false
        }
        val first = firstClearFrameMs
        if (first == null) {
            firstClearFrameMs = nowMs
            return false
        }
        return nowMs - first >= MIN_CLEAR_MS && nowMs - startedAtMs >= MIN_REMOVAL_MS
    }
}

/** Main-thread ownership of the transparent compact touch window. */
internal class SiriGestureWindow {
    enum class Route { DIRECT, DETACH, REFUSE }
    enum class Target { NONE, COMPACT, PANEL }

    data class Bounds(val left: Int, val top: Int, val width: Int, val height: Int) {
        fun contains(x: Int, y: Int): Boolean =
            x >= left && x < left + width && y >= top && y < top + height

        fun padded(px: Int): Bounds =
            if (width <= 0 || height <= 0) this
            else Bounds(left - px, top - px, width + 2 * px, height + 2 * px)
    }

    private val waiting = mutableSetOf<SiriGesture>()
    private val owners = mutableSetOf<SiriGesture>()
    val passing: Boolean get() = owners.isNotEmpty()

    fun isWaiting(request: SiriGesture) = request in waiting

    fun target(visible: Boolean, compact: Boolean, completing: Boolean): Target = when {
        !visible -> Target.NONE
        !compact -> Target.PANEL
        completing || passing -> Target.NONE
        else -> Target.COMPACT
    }

    fun route(
        request: SiriGesture, bounds: Bounds?, compact: Boolean, touching: Boolean,
    ): Route {
        // dispatchGesture can cancel a finger even when aimed at a different window.
        if (!request.pending || touching) return Route.REFUSE
        // A newly added window might not have a frame yet. Treat unknown bounds as a hit.
        if (bounds != null && bounds.width > 0 && bounds.height > 0 && !request.hits(bounds)) {
            return Route.DIRECT
        }
        if (!compact) return Route.REFUSE
        owners.add(request)
        waiting.add(request)
        return Route.DETACH
    }

    /** Never reclassify a removed window as a miss, even if another stroke is in flight. */
    fun dispatchDetached(
        request: SiriGesture, detached: Boolean, compact: Boolean, touching: Boolean, finished: () -> Unit,
    ): Boolean {
        if (!waiting.remove(request) || !detached || !compact || touching) {
            request.refuse()
            return false
        }
        return request.dispatch(finished)
    }

    /** A cancellation, timeout or late callback can only release its own request. */
    fun finish(request: SiriGesture): Boolean {
        waiting.remove(request)
        return owners.remove(request) && !passing
    }

    fun cancelWaiting() {
        if (waiting.isEmpty()) return
        val cancelled = waiting.toSet()
        waiting.clear()
        owners.removeAll(cancelled)
        cancelled.forEach { it.refuse() }
    }

    // An OUTSIDE notification has no reliable source identity. Once a stroke
    // has been sent it may be our own DOWN. Never cancel on that evidence.
    fun cancelBeforeFirstSend(): Boolean {
        if (waiting.isEmpty() || waiting.size != owners.size) return false
        cancelWaiting()
        return true
    }

    fun cancel() {
        cancelWaiting()
        owners.clear()
    }
}
