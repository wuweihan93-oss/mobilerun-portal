package com.mobilerun.portal.service

import android.view.accessibility.AccessibilityEvent
import com.mobilerun.portal.events.model.EventType
import com.mobilerun.portal.events.model.PortalEvent
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class ScreenEventSessionTest {
    private val queue = ScreenEventQueue()
    private val content = EventType.WINDOW_CONTENT_CHANGED
    private val window = EventType.WINDOW_STATE_CHANGED

    @Test
    fun mapsOnlyUiHintsAndIgnoresNotificationEvents() {
        assertEquals(window, screenEventType(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED))
        assertEquals(content, screenEventType(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED))
        assertEquals(content, screenEventType(AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED))
        assertEquals(content, screenEventType(AccessibilityEvent.TYPE_VIEW_SCROLLED))
        assertEquals(EventType.FOCUS_CHANGED, screenEventType(AccessibilityEvent.TYPE_VIEW_FOCUSED))
        assertEquals(EventType.FOCUS_CHANGED, screenEventType(AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED))
        assertEquals(EventType.FOCUS_CHANGED, screenEventType(AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED))
        assertNull(screenEventType(AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED))
        assertNull(screenEventType(AccessibilityEvent.TYPE_VIEW_CLICKED))
    }

    @Test
    fun mergesByPackageAndKeepsLatestTimestampWithoutDelayingForever() {
        queue.offer(content, "a.app", 0, 100)
        queue.offer(content, "b.app", 10, 110)
        repeat(10_000) { queue.offer(content, "a.app", 79, 200L + it) }
        assertNull(queue.poll(79))
        val first = queue.poll(80)!!
        assertEquals(10_199L, first.timestamp)
        assertEquals(mapOf("packageName" to "a.app"), first.payload)
        assertNull(queue.poll(379))
        assertEquals(mapOf("packageName" to "b.app"), queue.poll(380)!!.payload)
        assertNull(queue.delayMs(500))
        queue.offer(content, "a.app", 501, 600)
        assertNull(queue.poll(679))
        assertEquals(600L, queue.poll(680)!!.timestamp)
    }

    @Test
    fun windowPreemptsContentAndOnlyLatestFocusAndKeyboardEdgesSurvive() {
        queue.offer(content, "old.app", 0, 0)
        queue.offer(EventType.FOCUS_CHANGED, "old.app", 1, 1)
        queue.offer(window, "new.app", 2, 2)
        queue.offer(EventType.KEYBOARD_SHOWN, "new.app", 3, 3)
        queue.offer(EventType.KEYBOARD_HIDDEN, "new.app", 4, 4)
        assertEquals(window, queue.poll(4)!!.type)
        queue.offer(EventType.FOCUS_CHANGED, "new.app", 5, 5)
        queue.offer(EventType.FOCUS_CHANGED, "new.app", 6, 6)
        assertNull(queue.poll(103))
        assertEquals(EventType.KEYBOARD_HIDDEN, queue.poll(104)!!.type)
        assertEquals(6L, queue.poll(204)!!.timestamp)
        assertNull(queue.poll(1_000))
    }

    @Test
    fun boundedEvenWithManyPackagesAndWindowStorms() {
        repeat(10_000) { queue.offer(content, "pkg$it", 0, it.toLong()) }
        val sent = (0L..4_000L).mapNotNull { queue.poll(it) }
        assertEquals((9_992L..9_999L).toList(), sent.map { it.timestamp })
        val windows = (5_000L..5_999L).mapNotNull {
            queue.offer(window, "pkg$it", it, it)
            queue.poll(it)
        }
        assertEquals(10, windows.size)
        assertEquals(5_999L, queue.poll(6_000)!!.timestamp)
    }

    @Test
    fun threeConsecutiveFailuresDropBacklogAndMuteForFiveSeconds() {
        for (now in listOf(0L, 100L, 200L)) {
            queue.offer(window, "app", now, now)
            assertEquals(window, queue.poll(now)!!.type)
            queue.offer(content, "app", now, now)
            queue.sent(false, now)
        }
        queue.offer(window, "app", 5_199, 5_199)
        assertNull(queue.poll(5_200))
        queue.offer(window, "app", 5_200, 5_200)
        assertEquals(window, queue.poll(5_200)!!.type)
    }

    @Test
    fun reverseProjectionDropsNotificationTextActivityAndOtherPayloadFields() {
        val notification = JSONObject().put("package", "com.example").put("title", "secret")
            .put("text", "secret").put("key", "secret")
        val payloads = listOf(
            PortalEvent(EventType.NOTIFICATION_POSTED, 100L, notification),
            PortalEvent(EventType.STATE_CHANGED, 100L, mapOf("packageName" to "com.example", "activityName" to "secret", "seq" to 77)),
        )
        for (event in payloads) {
            val json = JSONObject(event.toRelayFrame())
            assertEquals(setOf("method", "params"), json.keys().asSequence().toSet())
            assertEquals("events/device", json.getString("method"))
            val params = json.getJSONObject("params")
            assertEquals(setOf("type", "timestamp", "payload"), params.keys().asSequence().toSet())
            assertEquals(event.type.name, params.getString("type"))
            assertEquals(100L, params.getLong("timestamp"))
            val payload = params.getJSONObject("payload")
            assertEquals(setOf("packageName"), payload.keys().asSequence().toSet())
            assertEquals("com.example", payload.getString("packageName"))
        }
        assertEquals("secret", notification.getString("text"))
        assertFalse(PortalEvent(EventType.SMS_RECEIVED, 1L, "secret").toRelayFrame().contains("secret"))
        assertFalse(PortalEvent(window, 1L, mapOf("package" to "secret text")).toRelayFrame().contains("secret"))
    }

    @Test
    fun blockedSocketDoesNotHoldTheAccessibilityCallbackLock() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val accepted = CountDownLatch(1)
        val session = ScreenEventSession {
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
        }
        try {
            session.offer(window, "app")
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            Thread {
                repeat(1_000) { session.offer(content, "app") }
                accepted.countDown()
            }.start()
            assertTrue(accepted.await(2, TimeUnit.SECONDS))
        } finally {
            release.countDown()
            session.close()
        }
    }

    @Test
    fun reverseSessionIsolatesSenderFailuresAndNeverReplaysAfterReconnect() {
        val relay = ReverseDeviceEventRelay { null }
        val first = CountDownLatch(1)
        val messages = LinkedBlockingQueue<String>()
        try {
            relay.openScreenSession({ true }) {
                first.countDown()
                throw IllegalStateException("socket closed")
            }
            relay.offerScreenEvent(window, "app")
            assertTrue(first.await(2, TimeUnit.SECONDS))
            relay.offerScreenEvent(EventType.FOCUS_CHANGED, "app")
            relay.closeScreenSession()
            relay.offerScreenEvent(window, "disconnected")
            relay.openScreenSession({ true }, messages::add)
            relay.offerScreenEvent(content, "new.app")
            val frame = JSONObject(messages.poll(2, TimeUnit.SECONDS)!!)
            val params = frame.getJSONObject("params")
            assertEquals("WINDOW_CONTENT_CHANGED", params.getString("type"))
            assertEquals("new.app", params.getJSONObject("payload").getString("packageName"))
            assertEquals(setOf("packageName"), params.getJSONObject("payload").keys().asSequence().toSet())
            assertTrue(params.getLong("timestamp") > 0)
            assertTrue(messages.isEmpty())
        } finally {
            relay.stop()
        }
    }
}
