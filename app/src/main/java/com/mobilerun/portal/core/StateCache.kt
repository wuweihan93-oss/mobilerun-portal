package com.mobilerun.portal.core

import android.util.Log
import com.mobilerun.portal.events.EventHub
import com.mobilerun.portal.events.model.EventType
import com.mobilerun.portal.events.model.PortalEvent
import com.mobilerun.portal.service.ReverseConnectionService
import org.json.JSONObject
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Cache + push layer for the `state` RPC (fork addition, 2026-12-31).
 *
 * Building the full accessibility tree on demand takes 1.8-2.8s on device,
 * which dominated phone-control latency. This cache keeps the last built
 * combined state JSON per `filter` variant and rebuilds it in the
 * background (debounced, single-flight) when accessibility events signal a
 * UI change, but only while the reverse WebSocket is connected, so an idle
 * phone does no speculative work.
 *
 * Freshness contract (never serve stale silently):
 *  - Every served snapshot carries cacheSeq / cacheAgeMs (age since capture
 *    START) / cacheDirty / cacheCaptureMs extra fields. Existing fields and
 *    shapes are unchanged.
 *  - Normal reads: serve cache when published <= [RESIDENCE_TTL_MS] ago and
 *    either clean (no observed change since capture) or dirty but
 *    <= [DIRTY_GRACE_MS] old. Otherwise trigger/wait for a rebuild
 *    (<= [WAIT_MS]); on timeout serve the stale snapshot explicitly flagged
 *    cacheDirty=true, or null if there is no snapshot at all.
 *  - fresh=true reads (safety-critical verification, e.g. recipient + input
 *    text before sending): always build live, never fall back to cache.
 *  - A monotonically increasing event generation detects changes during a
 *    build; dirty is derived from generation mismatch, never cleared
 *    unconditionally on publish.
 *
 * After each publish a sanitized STATE_CHANGED event (seq/ts/packageName/
 * activityName only, no screen text) is emitted via [EventHub], throttled
 * to at most one per [PUSH_MIN_GAP_MS] with trailing delivery.
 */
object StateCache {
    private const val TAG = "StateCache"
    private const val DEBOUNCE_MS = 400L
    private const val MAX_DEBOUNCE_WAIT_MS = 1_500L
    private const val MIN_BUILD_GAP_MS = 1_500L
    private const val BUILD_TIMEOUT_MS = 3_000L
    private const val STALE_WAIT_MS = 800L
    private const val RESIDENCE_TTL_MS = 2_000L
    private const val DIRTY_GRACE_MS = 300L
    private const val WAIT_MS = 4_000L
    private const val PUSH_MIN_GAP_MS = 500L

    data class Snapshot(
        val json: String,
        val seq: Long,
        val captureStartElapsed: Long,
        val publishedElapsed: Long,
        val endGen: Long,
        val packageName: String,
        val activityName: String,
    )

    /** Builds the combined state JSON for a filter variant, or null on failure. */
    @Volatile
    var builder: ((filter: Boolean) -> JSONObject?)? = null

    // Seams for JVM unit tests; production defaults use the real clock,
    // reverse-connection presence, and EventHub.
    @Volatile
    var clockMs: () -> Long = { System.nanoTime() / 1_000_000 }
    @Volatile
    var reverseConnected: () -> Boolean = { ReverseConnectionService.getInstance() != null }
    @Volatile
    var pushSink: (Snapshot) -> Unit = { snap ->
        EventHub.emit(
            PortalEvent(
                type = EventType.STATE_CHANGED,
                payload = mapOf(
                    "seq" to snap.seq,
                    "packageName" to snap.packageName,
                    "activityName" to snap.activityName,
                ),
            ),
        )
    }

    private val generation = AtomicLong(0)
    private val seqCounter = AtomicLong(0)
    private val snapshots = mutableMapOf<Boolean, Snapshot>()
    private val lock = Object()

    @Volatile
    private var lastRequestedFilter = true
    @Volatile
    private var lastPackage = ""
    @Volatile
    private var lastActivity = ""

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "state-cache-rebuild").apply { isDaemon = true }
    }
    private val pushExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "state-cache-push").apply { isDaemon = true }
    }
    // Physical tree builds run here with a hard timeout: a wedged a11y
    // binder must never hang an RPC thread or the rebuild loop forever
    // (the original code bounded reads via A11yReadGate; the fork's
    // builder initially bypassed it).
    private val buildExecutor = Executors.newCachedThreadPool { r ->
        Thread(r, "state-cache-build").apply { isDaemon = true }
    }
    @Volatile
    private var inFlightBuild: Future<JSONObject?>? = null
    private val buildScheduled = AtomicBoolean(false)
    private val buildRunning = AtomicBoolean(false)
    private val pendingRebuild = AtomicBoolean(false)
    @Volatile
    private var firstDirtyElapsed = 0L
    @Volatile
    private var lastBuildEndElapsed = Long.MIN_VALUE / 2
    @Volatile
    private var lastPushElapsed = Long.MIN_VALUE / 2
    private val pushScheduled = AtomicBoolean(false)

    /** Test-only: clear cached snapshots and throttle state. */
    fun resetForTest() {
        inFlightBuild = null
        synchronized(lock) { snapshots.clear() }
        lastPushElapsed = Long.MIN_VALUE / 2
        lastBuildEndElapsed = Long.MIN_VALUE / 2
    }

    /** Called from the accessibility service on UI-change events. */
    fun markDirty(packageName: String, activityName: String) {
        // Ignore our own overlay/UI events: they self-trigger rebuilds in a
        // continuous storm (observed ~1 STATE_CHANGED/s on device).
        if (packageName.startsWith("com.mobilerun.portal")) return
        if (packageName.isNotEmpty()) lastPackage = packageName
        if (activityName.isNotEmpty()) lastActivity = activityName
        generation.incrementAndGet()
        if (!reverseConnected()) return
        scheduleRebuild()
    }

    private fun scheduleRebuild() {
        if (buildRunning.get()) {
            pendingRebuild.set(true)
            return
        }
        if (!buildScheduled.compareAndSet(false, true)) return
        firstDirtyElapsed = clockMs()
        executor.execute {
            try {
                // Trailing-edge debounce with a maximum wait.
                while (true) {
                    val genAtWaitStart = generation.get()
                    Thread.sleep(DEBOUNCE_MS)
                    val waited = clockMs() - firstDirtyElapsed
                    if (generation.get() == genAtWaitStart || waited >= MAX_DEBOUNCE_WAIT_MS) break
                }
                val sinceLastBuild = clockMs() - lastBuildEndElapsed
                if (sinceLastBuild < MIN_BUILD_GAP_MS) {
                    Thread.sleep(MIN_BUILD_GAP_MS - sinceLastBuild)
                }
                rebuild(lastRequestedFilter)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            } finally {
                buildScheduled.set(false)
                if (pendingRebuild.compareAndSet(true, false) && reverseConnected()) {
                    scheduleRebuild()
                }
            }
        }
    }

    /** Build live, publish, return snapshot (null if builder unavailable/failed). */
    fun rebuild(filter: Boolean): Snapshot? {
        val build = builder ?: return null
        if (!buildRunning.compareAndSet(false, true)) {
            // Another build in flight; wait for it to publish.
            return awaitSnapshot(filter, WAIT_MS)
        }
        try {
            val captureStart = clockMs()
            val captureGen = generation.get()
            val combined = buildBounded(build, filter) ?: return null
            val snapshot = Snapshot(
                json = combined.toString(),
                seq = seqCounter.incrementAndGet(),
                captureStartElapsed = captureStart,
                publishedElapsed = clockMs(),
                endGen = captureGen,
                packageName = lastPackage,
                activityName = lastActivity,
            )
            synchronized(lock) {
                snapshots[filter] = snapshot
                lock.notifyAll()
            }
            lastBuildEndElapsed = snapshot.publishedElapsed
            pushStateChanged(snapshot)
            return snapshot
        } finally {
            buildRunning.set(false)
        }
    }

    private fun buildBounded(build: (Boolean) -> JSONObject?, filter: Boolean): JSONObject? {
        inFlightBuild?.let { if (!it.isDone) return null } // previous build wedged; don't pile up
        val future = buildExecutor.submit(Callable { build(filter) })
        inFlightBuild = future
        return try {
            future.get(BUILD_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            runCatching { Log.w(TAG, "state rebuild timed out; serving stale/fallback") }
            null
        } catch (e: Exception) {
            runCatching { Log.w(TAG, "state rebuild failed: ${e.message}") }
            null
        }
    }

    private fun awaitSnapshot(filter: Boolean, waitMs: Long): Snapshot? {
        val deadline = clockMs() + waitMs
        synchronized(lock) {
            var snap = snapshots[filter]
            while (snap == null || !isServable(snap)) {
                val remaining = deadline - clockMs()
                if (remaining <= 0) break
                lock.wait(remaining)
                snap = snapshots[filter]
            }
            return snap
        }
    }

    private fun isDirty(snap: Snapshot): Boolean = generation.get() != snap.endGen

    private fun isServable(snap: Snapshot): Boolean {
        val now = clockMs()
        if (now - snap.publishedElapsed > RESIDENCE_TTL_MS) return false
        if (isDirty(snap) && now - snap.publishedElapsed > DIRTY_GRACE_MS) return false
        return true
    }

    /**
     * Serve state JSON for [filter]. Returns null when no snapshot exists and
     * a rebuild could not produce one (caller falls back to the live path).
     * With [fresh], always builds live and returns null on build failure so
     * the caller surfaces an error instead of stale data.
     */
    fun serve(filter: Boolean, fresh: Boolean): JSONObject? {
        lastRequestedFilter = filter
        if (fresh) {
            val requestTime = clockMs()
            var snap = rebuild(filter) ?: return null
            if (snap.captureStartElapsed < requestTime) {
                // Joined an in-flight capture that predates this request;
                // build once more so verification sees post-request state.
                snap = rebuild(filter) ?: return null
            }
            return augment(snap)
        }
        val cached = synchronized(lock) { snapshots[filter] }
        if (cached != null && isServable(cached)) return augment(cached)
        scheduleRebuild()
        val rebuilt = awaitSnapshot(filter, if (cached != null) STALE_WAIT_MS else WAIT_MS)
        if (rebuilt != null && (isServable(rebuilt) || rebuilt !== cached)) {
            return augment(rebuilt)
        }
        // Explicitly stale fallback (flagged cacheDirty) rather than blocking.
        return cached?.let { augment(it) }
    }

    private fun augment(snap: Snapshot): JSONObject {
        val now = clockMs()
        return JSONObject(snap.json).apply {
            put("cacheSeq", snap.seq)
            put("cacheAgeMs", now - snap.captureStartElapsed)
            put("cacheDirty", isDirty(snap))
            put("cacheCaptureMs", snap.publishedElapsed - snap.captureStartElapsed)
        }
    }

    private fun pushStateChanged(snap: Snapshot) {
        val now = clockMs()
        val sinceLast = now - lastPushElapsed
        if (sinceLast >= PUSH_MIN_GAP_MS) {
            // Never emit on the rebuild/RPC thread: a blocking WS listener
            // must not stall state reads.
            pushExecutor.execute { emitPush(snap) }
            return
        }
        // Trailing-edge: one delayed push carrying the latest snapshot.
        if (!pushScheduled.compareAndSet(false, true)) return
        pushExecutor.execute {
            try {
                Thread.sleep(PUSH_MIN_GAP_MS - sinceLast)
                val latest = synchronized(lock) { snapshots[lastRequestedFilter] }
                if (latest != null && latest.seq > snap.seq) emitPush(latest) else emitPush(snap)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            } finally {
                pushScheduled.set(false)
            }
        }
    }

    private fun emitPush(snap: Snapshot) {
        lastPushElapsed = clockMs()
        pushSink(snap)
    }
}
