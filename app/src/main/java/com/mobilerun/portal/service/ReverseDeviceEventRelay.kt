package com.mobilerun.portal.service

import com.mobilerun.portal.events.EventHub
import com.mobilerun.portal.events.model.EventType
import com.mobilerun.portal.events.model.PortalEvent
import org.json.JSONObject

private val packagePattern = Regex("[A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)*")

/** Project at the network boundary. Local listeners and triggers keep the original payload. */
internal fun PortalEvent.toRelayFrame(): String {
    fun field(key: String): String? = when (val value = payload) {
        is JSONObject -> value.opt(key) as? String
        is Map<*, *> -> value[key] as? String
        else -> null
    }
    val pkg = field("packageName") ?: field("package")
    val safePayload = pkg?.takeIf { it.length <= 255 && packagePattern.matches(it) }
        ?.let { mapOf("packageName" to it) }
    return copy(payload = safePayload).toReverseNotificationJson()
}

class ReverseDeviceEventRelay(
    private val senderProvider: () -> ((String) -> Boolean)?,
) {
    @Volatile private var screenSession: ScreenEventSession? = null

    private val eventListener: (PortalEvent) -> Unit = event@{ event ->
        val sender = senderProvider() ?: return@event
        sender(event.toRelayFrame())
    }

    // High-rate hints are reverse-only. Don't broadcast raw callbacks to local clients
    // or feed them back into trigger evaluation. Bind delivery to the opening socket.
    internal fun openScreenSession(enabled: (EventType) -> Boolean, sender: (String) -> Boolean) {
        closeScreenSession()
        screenSession = ScreenEventSession { event ->
            !enabled(event.type) || sender(event.toRelayFrame())
        }
    }

    internal fun offerScreenEvent(type: EventType, pkg: String) {
        screenSession?.offer(type, pkg)
    }

    internal fun closeScreenSession() {
        val session = screenSession
        screenSession = null
        session?.close()
    }

    fun start() {
        EventHub.subscribe(eventListener)
    }

    fun stop() {
        closeScreenSession()
        EventHub.unsubscribe(eventListener)
    }
}
