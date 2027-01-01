package com.mobilerun.portal.service

import com.mobilerun.portal.api.ApiResponse
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class ReverseStateDispatcherTest {
    private val timer = Executors.newSingleThreadScheduledExecutor()
    private val replies = LinkedBlockingQueue<JSONObject>()
    private val logs = LinkedBlockingQueue<String>()
    private val send: (String) -> Unit = { replies.add(JSONObject(it)) }
    private val dispatcher = ReverseStateDispatcher(timer, timeoutMs = 300) { logs.add(it) }

    @After
    fun stop() {
        dispatcher.close()
        timer.shutdownNow()
    }

    @Test
    fun concurrentRequestFailsFastAndDeadlineSuppressesLateSuccess() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        dispatcher.submit("slow", { true }, {
            started.countDown()
            release.await()
            finished.countDown()
            ApiResponse.Success("late")
        }, send)
        try {
            assertTrue(started.await(1, TimeUnit.SECONDS))
            dispatcher.submit("other", { true }, { error("should not run") }, send)
            val busy = replies.poll(1, TimeUnit.SECONDS)!!
            assertEquals("other", busy.getString("id"))
            assertEquals("state_busy", busy.getString("error"))
            val timeout = replies.poll(2, TimeUnit.SECONDS)!!
            assertEquals("slow", timeout.getString("id"))
            assertEquals("state_dispatch_timeout", timeout.getString("error"))
        } finally {
            release.countDown()
        }
        assertTrue(finished.await(1, TimeUnit.SECONDS))
        assertNull(replies.poll(150, TimeUnit.MILLISECONDS))
    }

    @Test
    fun noResponseOnReplacedSocket() {
        val current = AtomicBoolean(true)
        val read = CountDownLatch(1)
        dispatcher.submit(7, current::get, {
            current.set(false)
            read.countDown()
            ApiResponse.Success("test")
        }, send)
        assertTrue(read.await(1, TimeUnit.SECONDS))
        assertNull(replies.poll(500, TimeUnit.MILLISECONDS))
    }

    @Test
    fun encodingOrDispatchFailureStillSendsAnErrorWithoutLoggingContent() {
        dispatcher.submit("request", { true }, { throw StackOverflowError("sensitive") }, send)
        val response = replies.poll(1, TimeUnit.SECONDS)!!
        assertEquals("state_depth_limit", response.getString("error"))
        assertFalse(logs.any { "sensitive" in it })
    }

    @Test
    fun normalResponseCarriesIdAndNoScreenContentInLogs() {
        dispatcher.submit(19, { true }, { ApiResponse.RawObject(JSONObject().put("text", "sensitive")) }, send)
        val response = replies.poll(1, TimeUnit.SECONDS)!!
        assertEquals(19, response.getInt("id"))
        assertEquals("sensitive", response.getJSONObject("result").getString("text"))
        assertFalse(logs.any { "sensitive" in it })
    }
}
