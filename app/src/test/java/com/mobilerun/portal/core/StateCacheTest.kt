package com.mobilerun.portal.core

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class StateCacheTest {
    private val now = AtomicLong(100_000L)
    private val builds = AtomicInteger(0)
    private val pushes = mutableListOf<StateCache.Snapshot>()

    @Before
    fun setUp() {
        now.set(100_000L)
        builds.set(0)
        pushes.clear()
        StateCache.resetForTest()
        StateCache.clockMs = { now.get() }
        StateCache.reverseConnected = { false }
        StateCache.pushSink = { pushes.add(it) }
        StateCache.builder = {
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

    @Test
    fun freshAlwaysBuildsLive() {
        val first = StateCache.serve(filter = true, fresh = true)
        val second = StateCache.serve(filter = true, fresh = true)
        assertNotNull(first)
        assertNotNull(second)
        assertEquals(2, builds.get())
        assertTrue(second!!.getLong("cacheSeq") > first!!.getLong("cacheSeq"))
        assertFalse(second.getBoolean("cacheDirty"))
    }

    @Test
    fun normalServeUsesCacheWithinTtl() {
        StateCache.serve(filter = true, fresh = true)
        val buildsAfterFresh = builds.get()
        now.addAndGet(1_000L)
        val served = StateCache.serve(filter = true, fresh = false)
        assertNotNull(served)
        assertEquals(buildsAfterFresh, builds.get())
        assertEquals(1_000L, served!!.getLong("cacheAgeMs"))
    }

    @Test
    fun dirtySnapshotIsFlaggedNotSilent() {
        StateCache.serve(filter = true, fresh = true)
        StateCache.markDirty("com.example", ".MainActivity")
        now.addAndGet(100L) // within dirty grace window
        val served = StateCache.serve(filter = true, fresh = false)
        assertNotNull(served)
        assertTrue(served!!.getBoolean("cacheDirty"))
    }

    @Test
    fun wedgedBuilderTimesOutInsteadOfHanging() {
        StateCache.builder = { Thread.sleep(10_000); JSONObject() }
        val start = System.currentTimeMillis()
        val served = StateCache.serve(filter = true, fresh = true)
        val elapsed = System.currentTimeMillis() - start
        assertEquals(null, served)
        assertTrue("fresh serve took ${elapsed}ms", elapsed < 6_000)
    }

    @Test
    fun publishPushesSanitizedEvent() {
        StateCache.markDirty("com.example", ".MainActivity")
        StateCache.serve(filter = true, fresh = true)
        val deadline = System.currentTimeMillis() + 2_000
        while (pushes.isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertEquals(1, pushes.size)
        assertEquals("com.example", pushes[0].packageName)
        assertEquals(".MainActivity", pushes[0].activityName)
    }
}
