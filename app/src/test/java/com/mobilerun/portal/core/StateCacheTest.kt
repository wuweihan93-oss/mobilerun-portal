package com.mobilerun.portal.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class StateCacheTest {
    private val now = AtomicLong(100_000L)
    private val builds = AtomicInteger(0)
    private val pushes = CopyOnWriteArrayList<StateCache.Snapshot>()

    @Before
    fun setUp() {
        now.set(100_000L)
        builds.set(0)
        pushes.clear()
        StateCache.resetForTest()
        StateCache.clockMs = { now.get() }
        StateCache.reverseConnected = { false }
        StateCache.pushSink = { pushes.add(it) }
        StateCache.builder = { _, _ ->
            val n = builds.incrementAndGet()
            JSONObject().apply {
                put("a11y_tree", JSONObject().put("text", "build$n"))
                put("phone_state", JSONObject().put("packageName", "com.example"))
            }
        }
    }

    @After
    fun tearDown() {
        StateCache.builder = null
        StateCache.resetForTest()
        StateCache.clockMs = { System.nanoTime() / 1_000_000 }
        StateCache.reverseConnected = { false }
        StateCache.pushSink = { }
    }

    private fun serve(fresh: Boolean): JSONObject? =
        (StateCache.serve(filter = true, fresh = fresh) as? StateCache.Snapshot)?.asJson()

    @Test
    fun freshAlwaysBuildsLive() {
        val first = serve(fresh = true)
        val second = serve(fresh = true)
        assertNotNull(first)
        assertNotNull(second)
        assertEquals(2, builds.get())
        assertTrue(second!!.getLong("cacheSeq") > first!!.getLong("cacheSeq"))
        assertFalse(second.getBoolean("cacheDirty"))
    }

    @Test
    fun normalServeUsesCacheWithinTtl() {
        serve(fresh = true)
        val buildsAfterFresh = builds.get()
        now.addAndGet(1_000L)
        val served = serve(fresh = false)
        assertNotNull(served)
        assertEquals(buildsAfterFresh, builds.get())
        assertEquals(1_000L, served!!.getLong("cacheAgeMs"))
    }

    @Test
    fun dirtySnapshotIsFlaggedNotSilent() {
        serve(fresh = true)
        StateCache.markDirty("com.example", ".MainActivity")
        now.addAndGet(100L) // within dirty grace window
        val served = serve(fresh = false)
        assertNotNull(served)
        assertTrue(served!!.getBoolean("cacheDirty"))
    }

    @Test
    fun wedgedBuilderTimesOutAndCannotStartADuplicate() {
        val release = CountDownLatch(1)
        StateCache.builder = { _, budget ->
            builds.incrementAndGet()
            budget.stage = "tree"
            release.await(10, TimeUnit.SECONDS)
            JSONObject()
        }
        try {
            val start = System.nanoTime()
            val expected = StateCache.Failure("state_timeout_tree")
            assertEquals(expected, StateCache.serve(filter = true, fresh = false, compact = true))
            assertEquals(expected, StateCache.serve(filter = false, fresh = true))
            val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
            assertTrue("two reads took ${elapsed}ms", elapsed < 5_000)
            assertEquals(1, builds.get())
        } finally {
            release.countDown()
        }
    }

    @Test
    fun coldFailureDoesNotWaitForDebounceOrRetry() {
        StateCache.builder = { _, _ -> builds.incrementAndGet(); null }
        val start = System.nanoTime()
        assertEquals(StateCache.Failure("state_no_root"), StateCache.serve(true, false))
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 1_000)
        assertEquals(1, builds.get())
    }

    @Test
    fun cleanButExpiredSnapshotIsNotServedAfterFailure() {
        assertNotNull(serve(fresh = false))
        now.addAndGet(2_001)
        StateCache.builder = { _, _ -> null }
        assertEquals(StateCache.Failure("state_no_root"), StateCache.serve(true, false))
        assertEquals(StateCache.Failure("state_no_root"), StateCache.serve(true, true))
    }

    @Test
    fun compactAndFilterAreBothPartOfCacheKey() {
        StateCache.builder = { filter, budget ->
            builds.incrementAndGet()
            JSONObject().put("filtered", filter).put("compact", budget.compact)
        }
        repeat(2) {
            for (filter in listOf(false, true)) for (compact in listOf(false, true)) {
                val snap = StateCache.serve(filter, false, compact) as StateCache.Snapshot
                assertEquals(filter, snap.asJson().getBoolean("filtered"))
                assertEquals(compact, snap.asJson().getBoolean("compact"))
            }
        }
        assertEquals(4, builds.get())
    }

    @Test
    fun regionIsOneShotAndCannotReuseOrReplaceAWholeScreenSnapshot() {
        val top = StateRegion(0, 0, 100, 50)
        val bottom = StateRegion(0, 50, 100, 100)
        StateCache.builder = { _, budget ->
            JSONObject().put("capture", builds.incrementAndGet()).put("top", budget.region?.top ?: -1)
        }
        fun read(region: StateRegion? = null) =
            (StateCache.serve(true, false, true, region) as StateCache.Snapshot).asJson()
        val full = read()
        assertFalse(full.has("region"))
        for (region in listOf(top, bottom, top)) {
            val local = read(region)
            assertEquals(region, StateRegion.parse(local.getJSONObject("region")))
            assertEquals(region.top, local.getInt("top"))
        }
        assertEquals(full.getLong("cacheSeq"), read().getLong("cacheSeq"))
        assertEquals(4, builds.get())
    }

    @Test
    fun regionHonorsPartialAndFreshRulesAndDoesNotPush() {
        val region = StateRegion(0, 0, 100, 50)
        StateCache.builder = { _, budget ->
            budget.markPartial("node_limit")
            JSONObject().put("nodes", JSONArray().put(JSONObject().put("t", "partial")))
        }
        val read = StateCache.serve(true, false, true, region) as StateCache.Snapshot
        assertTrue(read.asJson().getBoolean("partial"))
        assertTrue(read.asJson().getBoolean("degraded"))
        assertTrue(read.asJson().getBoolean("cacheDirty"))
        assertEquals(StateCache.Failure("fresh_state_incomplete_node_limit"), StateCache.serve(true, true, true, region))
        StateCache.builder = { _, _ -> JSONObject().put("nodes", JSONArray()) }
        val empty = StateCache.serve(true, true, true, region) as StateCache.Snapshot
        assertEquals(0, empty.asJson().getJSONArray("nodes").length())
        assertTrue(pushes.none { it.seq == read.seq || it.seq == empty.seq })
    }

    @Test
    fun partialResultsAreExplicitNeverCachedAndNeverUsedForFreshVerification() {
        StateCache.builder = { _, budget ->
            builds.incrementAndGet()
            budget.markPartial("tree_timeout")
            JSONObject().put("nodes", JSONArray().put(JSONObject().put("c", true)))
        }
        repeat(2) {
            val snap = StateCache.serve(true, false, true) as StateCache.Snapshot
            val json = snap.asJson()
            assertTrue(json.getBoolean("cacheDirty"))
            assertTrue(json.getBoolean("partial"))
            assertTrue(json.getBoolean("degraded"))
            assertEquals("tree_timeout", json.getString("degradedReason"))
            assertEquals(1, json.getJSONArray("nodes").length())
        }
        assertEquals(StateCache.Failure("fresh_state_incomplete_tree_timeout"), StateCache.serve(true, true, true))
        assertEquals(3, builds.get())
    }

    @Test
    fun emptyPartialAndOversizedPayloadAreExplicitErrors() {
        StateCache.builder = { _, budget ->
            budget.markPartial("node_limit")
            JSONObject().put("nodes", JSONArray())
        }
        assertEquals(StateCache.Failure("state_empty_node_limit"), StateCache.serve(true, false, true))
        StateCache.builder = { _, _ -> JSONObject().put("text", "界".repeat(40_000)) }
        assertEquals(StateCache.Failure("state_payload_limit"), StateCache.serve(true, false, true))
    }

    @Test
    fun freshDoesNotReturnConcurrentEarlierCaptureEvenInSameMillisecond() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        StateCache.builder = { _, _ ->
            val n = builds.incrementAndGet()
            started.countDown()
            release.await(2, TimeUnit.SECONDS)
            JSONObject().put("n", n)
        }
        val first = Thread { serve(fresh = false) }.apply { start() }
        assertTrue(started.await(1, TimeUnit.SECONDS))
        val second = java.util.concurrent.FutureTask { serve(fresh = true) }
        val verifier = Thread(second).apply { start() }
        try {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1)
            while (verifier.state != Thread.State.TIMED_WAITING && System.nanoTime() < deadline) {
                Thread.sleep(1)
            }
        } finally {
            release.countDown()
        }
        first.join(1_000)
        assertEquals(2, second.get(2, TimeUnit.SECONDS)!!.getInt("n"))
    }

    @Test
    fun publishPushesSanitizedEvent() {
        StateCache.markDirty("com.example", ".MainActivity")
        serve(fresh = true)
        val deadline = System.currentTimeMillis() + 2_000
        while (pushes.isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertEquals(1, pushes.size)
        assertEquals("com.example", pushes[0].packageName)
        assertEquals(".MainActivity", pushes[0].activityName)
    }
}
