package com.mobilerun.portal.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.mobilerun.portal.core.ControlGate
import com.mobilerun.portal.core.SiriGesture
import com.mobilerun.portal.core.SiriOverlayManager

/**
 * Controller for executing gestures and global actions via AccessibilityService.
 * eliminating the need for ADB 'input' commands.
 */
object GestureController {
    private const val TAG = "GestureController"
    private const val TAP_DURATION_MS = 50L
    private const val DEFAULT_SWIPE_DURATION_MS = 300
    private const val MIN_SWIPE_DURATION_MS = 10
    private const val MAX_SWIPE_DURATION_MS = 5000
    private const val DISPATCH_TIMEOUT_MS = 500L
    private val main by lazy { Handler(Looper.getMainLooper()) }

    /** All new pointer streams, including WebRTC and Skydive, go through Siri's input window. */
    internal fun dispatch(
        service: AccessibilityService,
        gesture: GestureDescription,
        points: List<Pair<Int, Int>>,
        ready: () -> Boolean = { true },
        onResult: ((Boolean) -> Unit)? = null,
    ): Boolean {
        val method = if (points.size == 1) "tap" else "swipe"
        val queuedAt = SystemClock.uptimeMillis()
        val request = SiriGesture(
            points,
            allowed = {
                MobilerunAccessibilityService.getInstance() === service &&
                    ControlGate.rejectionFor(method) == null
            },
            durationMs = gesture.getStroke(0).duration,
            ready = { runCatching { ready() }.getOrDefault(false) },
        ) { finished ->
            send(service, gesture, traceId) { completed ->
                finished?.invoke()
                onResult?.invoke(completed)
            }
        }
        val trace = "gesture=${request.traceId} method=$method points=${request.coordinates}"
        Log.d(TAG, "$trace durationMs=${gesture.getStroke(0).duration}")
        request.onRefused { reason ->
            Log.w(TAG, "$trace sent=false reason=$reason phase=${ControlGate.snapshot().phase} " +
                "serviceCurrent=${MobilerunAccessibilityService.getInstance() === service} " +
                "elapsedMs=${SystemClock.uptimeMillis() - queuedAt}")
            onResult?.invoke(false)
        }
        // Queue behind ControlGate's render, including the first tap that creates the window.
        val onMain = Looper.myLooper() == Looper.getMainLooper()
        val queued = request.pending && main.post {
            Log.d(TAG, "gesture=${request.traceId} mainQueueMs=${SystemClock.uptimeMillis() - queuedAt}")
            SiriOverlayManager.prepareGesture(request)
        }
        if (!queued) {
            request.refuse()
            return false
        }
        return request.accepted(onMain, DISPATCH_TIMEOUT_MS)
    }

    // A continued stroke already has its DOWN target. Let Skydive release it even after Stop.
    internal fun releaseContinuedStroke(
        service: AccessibilityService, gesture: GestureDescription, onResult: (Boolean) -> Unit,
    ) {
        if (!send(service, gesture, "continued", onResult)) onResult(false)
    }

    private fun send(
        service: AccessibilityService, gesture: GestureDescription, traceId: String, onResult: (Boolean) -> Unit,
    ): Boolean {
        val start = SystemClock.uptimeMillis()
        val callback = object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription) {
                Log.d(TAG, "gesture=$traceId callback=completed elapsedMs=${SystemClock.uptimeMillis() - start}")
                onResult(true)
            }

            override fun onCancelled(gestureDescription: GestureDescription) {
                Log.w(TAG, "gesture=$traceId callback=cancelled elapsedMs=${SystemClock.uptimeMillis() - start}")
                onResult(false)
            }
        }
        val sent = runCatching { service.dispatchGesture(gesture, callback, main) }
            .onFailure { Log.e(TAG, "gesture=$traceId dispatch failed type=${it.javaClass.simpleName}") }
            .getOrDefault(false)
        // Neither acceptance nor onCompleted proves that the receiving app handled the tap.
        Log.d(TAG, "gesture=$traceId sent=$sent dispatchMs=${SystemClock.uptimeMillis() - start}")
        return sent
    }

    /**
     * Perform a tap at specific coordinates.
     */
    fun tap(x: Int, y: Int): Boolean {
        val service = MobilerunAccessibilityService.getInstance() ?: run {
            Log.w(TAG, "tap points=($x, $y) sent=false reason=noService")
            return false
        }

        return try {
            val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
            val stroke = GestureDescription.StrokeDescription(path, 0, TAP_DURATION_MS)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()

            dispatch(service, gesture, listOf(x to y))
        } catch (e: Exception) {
            Log.e(TAG, "tap points=($x, $y) sent=false error=${e.javaClass.simpleName}")
            false
        }
    }

    /**
     * Perform a swipe from (startX, startY) to (endX, endY).
     */
    fun swipe(
        startX: Int,
        startY: Int,
        endX: Int,
        endY: Int,
        durationMs: Int = DEFAULT_SWIPE_DURATION_MS,
    ): Boolean {
        val service = MobilerunAccessibilityService.getInstance() ?: return false

        return try {
            val path = Path().apply {
                moveTo(startX.toFloat(), startY.toFloat())
                lineTo(endX.toFloat(), endY.toFloat())
            }
            // Clamp duration to reasonable limits for a swipe
            val dur = durationMs.coerceIn(MIN_SWIPE_DURATION_MS, MAX_SWIPE_DURATION_MS)

            val stroke = GestureDescription.StrokeDescription(path, 0, dur.toLong())
            val gesture = GestureDescription.Builder().addStroke(stroke).build()

            val result = dispatch(service, gesture, listOf(startX to startY, endX to endY))
            Log.d(TAG, "Swipe ($startX,$startY)->($endX,$endY) dispatched: $result")
            result
        } catch (e: Exception) {
            Log.e(TAG, "Swipe error", e)
            false
        }
    }

    /**
     * Perform a global action (Home, Back, Recents, etc.)
     *
     * @param action The global action constant (e.g. AccessibilityService.GLOBAL_ACTION_HOME)
     */
    fun performGlobalAction(action: Int): Boolean {
        val service = MobilerunAccessibilityService.getInstance() ?: return false

        return try {
            val result = service.performGlobalAction(action)
            Log.d(TAG, "Global Action $action performed: $result")
            result
        } catch (e: Exception) {
            Log.e(TAG, "Global action error", e)
            false
        }
    }
}
