package com.mobilerun.portal.core

import android.util.Log
import com.mobilerun.portal.events.EventHub
import com.mobilerun.portal.events.model.EventType
import com.mobilerun.portal.events.model.PortalEvent
import com.mobilerun.portal.service.ReverseConnectionService
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * The debounce is only for speculative work. An RPC starts immediately or
 * shares the one physical capture. A timed-out Binder call keeps its slot
 * until it really returns, even across filter/compact variants.
 */
internal object StateCache {
    private const val TAG = "StateCache"
    private const val DEBOUNCE_MS = 400L
    private const val MAX_DEBOUNCE_WAIT_MS = 1_500L
    private const val MIN_BUILD_GAP_MS = 1_500L
    private const val RESIDENCE_TTL_MS = 2_000L
    private const val DIRTY_GRACE_MS = 300L
    private const val WAIT_MS = 3_500L
    private const val PUSH_MIN_GAP_MS = 500L
    private const val MAX_COMPACT_BYTES = 96 * 1024
    private const val MAX_FULL_BYTES = 1024 * 1024

    private data class Key(val filter: Boolean, val compact: Boolean, val region: StateRegion? = null)
    private data class Flight(
        val key: Key,
        val budget: StateReadBudget,
        val future: Future<Read>,
    )

    sealed interface Read
    data class Failure(val reason: String) : Read

    data class Snapshot(
        val json: String,
        val seq: Long,
        val captureStartElapsed: Long,
        val publishedElapsed: Long,
        val generationAtStart: Long,
        val packageName: String,
        val activityName: String,
        val partial: String?,
    ) : Read {
        fun asJson(): JSONObject = JSONObject(json).apply {
            put("cacheSeq", seq)
            put("cacheAgeMs", clockMs() - captureStartElapsed)
            put("cacheDirty", partial != null || isDirty(this@Snapshot))
            put("cacheCaptureMs", publishedElapsed - captureStartElapsed)
            if (partial != null) {
                put("partial", true)
                put("degraded", true)
                put("degradedReason", partial)
            }
        }
    }

    @Volatile
    var builder: ((Boolean, StateReadBudget) -> JSONObject?)? = null

    // Seams for JVM unit tests; production defaults use the real clock,
    // reverse-connection presence, and EventHub.
    @Volatile
    var clockMs: () -> Long = { System.nanoTime() / 1_000_000 }
    @Volatile
    var reverseConnected: () -> Boolean = { ReverseConnectionService.getInstance()?.rpcCalls?.isOpen() == true }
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
    private val snapshots = mutableMapOf<Key, Snapshot>()
    private val lock = Any()

    @Volatile private var lastRequested = Key(filter = true, compact = true)
    @Volatile private var lastPackage = ""
    @Volatile private var lastActivity = ""

    private fun worker(name: String) = Executors.newSingleThreadExecutor { r ->
        Thread(r, name).apply { isDaemon = true }
    }

    private val executor = worker("state-cache-rebuild")
    private val pushExecutor = worker("state-cache-push")
    private val buildExecutor = worker("state-cache-build")
    private var inFlight: Flight? = null // guarded by lock
    private val buildScheduled = AtomicBoolean(false)
    @Volatile private var lastBuildEndElapsed = Long.MIN_VALUE / 2
    @Volatile private var lastPushElapsed = Long.MIN_VALUE / 2
    private val pushScheduled = AtomicBoolean(false)

    fun resetForTest() {
        synchronized(lock) {
            inFlight?.future?.cancel(true)
            inFlight = null
            snapshots.clear()
        }
        lastPushElapsed = Long.MIN_VALUE / 2
        lastBuildEndElapsed = Long.MIN_VALUE / 2
        lastRequested = Key(filter = true, compact = true)
    }

    fun markDirty(packageName: String, activityName: String) {
        if (packageName.startsWith("com.mobilerun.portal")) return
        if (packageName.isNotEmpty()) lastPackage = packageName
        if (activityName.isNotEmpty()) lastActivity = activityName
        generation.incrementAndGet()
        if (lastRequested.region == null && reverseConnected()) scheduleRebuild()
    }

    private fun scheduleRebuild() {
        if (!buildScheduled.compareAndSet(false, true)) return
        executor.execute {
            var observed = generation.get()
            try {
                val start = clockMs()
                do {
                    observed = generation.get()
                    Thread.sleep(DEBOUNCE_MS)
                } while (generation.get() != observed && clockMs() - start < MAX_DEBOUNCE_WAIT_MS)
                val gap = clockMs() - lastBuildEndElapsed
                if (gap < MIN_BUILD_GAP_MS) Thread.sleep(MIN_BUILD_GAP_MS - gap)
                observed = generation.get()
                if (reverseConnected()) {
                    val key = lastRequested
                    // A region is a one-shot query. Don't speculate on it or race it
                    // with a whole-screen rebuild from a previous request.
                    if (key.region != null) return@execute
                    // An explicit read during the debounce may already have satisfied this event.
                    val covered = synchronized(lock) { snapshots[key]?.generationAtStart == observed }
                    if (!covered) {
                        val read = capture(key, fresh = false)
                        // A joined foreground capture may predate the event.
                        if (read is Snapshot) observed = read.generationAtStart
                    }
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } finally {
                buildScheduled.set(false)
                if (generation.get() != observed && lastRequested.region == null && reverseConnected()) scheduleRebuild()
            }
        }
    }

    private fun isDirty(snap: Snapshot): Boolean = generation.get() != snap.generationAtStart

    private fun isServable(snap: Snapshot): Boolean {
        val age = clockMs() - snap.publishedElapsed
        return age <= if (isDirty(snap)) DIRTY_GRACE_MS else RESIDENCE_TTL_MS
    }

    fun serve(filter: Boolean, fresh: Boolean, compact: Boolean = false, region: StateRegion? = null): Read {
        val key = Key(filter, compact, region)
        lastRequested = key
        if (!fresh && region == null) {
            val cached = synchronized(lock) { snapshots[key] }
            if (cached != null && isServable(cached)) {
                trace("stage=cache ageMs=${clockMs() - cached.publishedElapsed}")
                return cached
            }
        }
        val read = capture(key, fresh)
        val result = if (fresh && read is Snapshot && read.partial != null) {
            Failure("fresh_state_incomplete_${read.partial}")
        } else {
            read
        }
        if (result is Failure) trace("stage=${result.reason}")
        return result
    }

    private fun capture(key: Key, fresh: Boolean): Read {
        // Waiting for an older capture and starting a fresh one share ONE deadline.
        val start = System.nanoTime()
        while (true) {
            val remaining = WAIT_MS - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
            if (remaining <= 0) return Failure("state_wait_timeout")
            var owner = false
            val flight = synchronized(lock) {
                inFlight?.takeUnless { it.future.isDone } ?: run {
                    val build = builder ?: return Failure("state_unavailable")
                    val budget = StateReadBudget(key.compact, region = key.region)
                    owner = true
                    val future = buildExecutor.submit<Read> { buildSnapshot(build, key, budget) }
                    Flight(key, budget, future).also { inFlight = it }
                }
            }
            val budget = flight.budget
            val wait = minOf(remaining, StateReadBudget.BUILD_MS - budget.elapsedMs)
            val result = try {
                flight.future.get(wait.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                trace("stage=wait_timeout ${budget.progress()}")
                // Never cancel a real capture: cancellation would release its
                // slot even if the underlying Binder call was still blocked.
                return Failure("state_timeout_${budget.stage}")
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return Failure("state_interrupted")
            } catch (_: Exception) {
                trace("stage=build_failed ${budget.progress()}")
                return Failure("state_failed_${budget.stage}")
            }
            if (owner || (!fresh && flight.key == key)) return result
            // A different variant or a pre-request capture cannot verify fresh state.
        }
    }

    private fun buildSnapshot(
        build: (Boolean, StateReadBudget) -> JSONObject?,
        key: Key,
        budget: StateReadBudget,
    ): Read {
        val start = clockMs()
        val startGen = generation.get()
        try {
            val combined = build(key.filter, budget)
            if (budget.elapsedMs >= StateReadBudget.BUILD_MS) return Failure("state_timeout_${budget.stage}")
            val partial = budget.partialReason
            if (combined == null) return Failure(partial ?: "state_no_root")
            key.region?.let { combined.put("region", it.toJson()) }
            val outputCount = combined.optJSONArray("nodes")?.length()
            if (partial != null && key.compact && outputCount == 0) {
                return Failure("state_empty_$partial")
            }
            budget.stage = "encode"
            val json = combined.toString()
            val limit = if (key.compact) MAX_COMPACT_BYTES else MAX_FULL_BYTES
            if (json.length > limit || json.toByteArray().size > limit) {
                return Failure("state_payload_limit")
            }
            if (budget.elapsedMs >= StateReadBudget.BUILD_MS) return Failure("state_timeout_encode")
            val snap = Snapshot(
                json, seqCounter.incrementAndGet(), start, clockMs(), startGen,
                lastPackage, lastActivity, partial,
            )
            // Partial trees are useful to this reader only. Never overwrite a
            // complete snapshot or notify verification clients about a partial.
            // Never accumulate arbitrary rectangles or publish one as a full-screen update.
            if (partial == null && key.region == null) {
                synchronized(lock) { snapshots[key] = snap }
                pushStateChanged(snap)
            }
            budget.stage = "complete"
            if (outputCount != null) trace("stage=compact outputNodes=$outputCount")
            return snap
        } finally {
            lastBuildEndElapsed = clockMs()
            trace("stage=${budget.partialReason ?: "build"} ${budget.progress()}${budget.completedTimings()}")
        }
    }

    private fun trace(message: String) {
        runCatching { Log.d(TAG, message) }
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
                val latest = synchronized(lock) { snapshots[lastRequested] }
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
