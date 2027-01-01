package com.mobilerun.portal.service

import android.view.accessibility.AccessibilityEvent
import com.mobilerun.portal.events.model.EventType
import com.mobilerun.portal.events.model.PortalEvent

// Never retain an AccessibilityEvent, its source, text, class, or notification data.
internal fun screenEventType(type: Int): EventType? = when (type) {
    AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> EventType.WINDOW_STATE_CHANGED
    AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
    AccessibilityEvent.TYPE_VIEW_SCROLLED,
    AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> EventType.WINDOW_CONTENT_CHANGED
    AccessibilityEvent.TYPE_VIEW_FOCUSED,
    AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED,
    AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED -> EventType.FOCUS_CHANGED
    else -> null
}

/** Monotonic deadlines, wall-clock timestamps. No timer or work item per callback. */
internal class ScreenEventQueue {
    private companion object {
        const val GAP_MS = 100L
        const val CONTENT_DELAY_MS = 80L
        const val CONTENT_GAP_MS = 300L
        const val MAX_PACKAGES = 8
        const val FAILURE_LIMIT = 3
        const val COOLDOWN_MS = 5_000L
    }

    private data class Change(val type: EventType, val pkg: String, val timestamp: Long) {
        fun event() = PortalEvent(type, timestamp, mapOf("packageName" to pkg))
    }

    private var window: Change? = null
    private var keyboard: Change? = null
    private var focus: Change? = null
    private val content = linkedMapOf<String, Change>()
    private var nextSend = 0L
    private var nextContent = 0L
    private var failures = 0
    private var mutedUntil = 0L

    fun offer(type: EventType, pkg: String, now: Long, timestamp: Long) {
        if (now < mutedUntil || pkg.length > 255) return
        val change = Change(type, pkg, timestamp)
        when (type) {
            EventType.WINDOW_STATE_CHANGED -> {
                window = change
                // Don't wake a waiter with a stale change from the previous page.
                focus = null
                content.clear()
            }
            EventType.KEYBOARD_SHOWN, EventType.KEYBOARD_HIDDEN -> keyboard = change
            EventType.FOCUS_CHANGED -> focus = change
            EventType.WINDOW_CONTENT_CHANGED -> {
                // Fixed first deadline so a continuous animation cannot starve the waiter.
                if (content.isEmpty()) nextContent = maxOf(nextContent, now + CONTENT_DELAY_MS)
                content[pkg] = change
                if (content.size > MAX_PACKAGES) content.remove(content.keys.first())
            }
            else -> Unit
        }
    }

    /** null means idle. A higher priority change can interrupt the content delay. */
    fun delayMs(now: Long): Long? {
        val due = when {
            window != null || keyboard != null || focus != null -> nextSend
            content.isNotEmpty() -> maxOf(nextSend, nextContent)
            else -> return null
        }
        return (due - now).coerceAtLeast(0L)
    }

    fun poll(now: Long): PortalEvent? {
        if (delayMs(now) != 0L) return null
        val change = window?.also { window = null }
            ?: keyboard?.also { keyboard = null }
            ?: focus?.also { focus = null }
            ?: content.remove(content.keys.first())?.also { nextContent = now + CONTENT_GAP_MS }
            ?: return null
        nextSend = now + GAP_MS
        return change.event()
    }

    fun sent(success: Boolean, now: Long) {
        failures = if (success) 0 else failures + 1
        if (failures < FAILURE_LIMIT) return
        failures = 0
        mutedUntil = now + COOLDOWN_MS
        window = null
        keyboard = null
        focus = null
        content.clear()
    }
}

/** One worker for one live reverse socket. Never wait for I/O under the producer lock. */
internal class ScreenEventSession(private val send: (PortalEvent) -> Boolean) {
    private val lock = Object()
    private val queue = ScreenEventQueue()
    private var closed = false
    private val worker = Thread(::drain, "reverse-screen-events").apply {
        isDaemon = true
        start()
    }

    private fun now() = System.nanoTime() / 1_000_000L

    fun offer(type: EventType, pkg: String) = synchronized(lock) {
        if (!closed) {
            val time = now()
            val before = queue.delayMs(time)
            queue.offer(type, pkg, time, System.currentTimeMillis())
            val after = queue.delayMs(time)
            // Replacing the pending content of an animation needs no wake-up.
            if (after != null && (before == null || after < before)) lock.notify()
        }
    }

    private fun drain() {
        try {
            while (true) {
                val event = synchronized(lock) {
                    while (!closed) {
                        val delay = queue.delayMs(now())
                        if (delay == 0L) break
                        lock.wait(delay ?: 0L)
                    }
                    if (closed) return
                    queue.poll(now())
                } ?: continue
                val success = try {
                    send(event)
                } catch (_: Exception) {
                    false
                }
                synchronized(lock) { queue.sent(success, now()) }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    fun close() {
        synchronized(lock) {
            closed = true
            lock.notify()
        }
        worker.interrupt()
    }
}
