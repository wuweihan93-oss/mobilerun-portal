package com.mobilerun.portal.service

import com.mobilerun.portal.api.ApiResponse
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A reverse state request must neither queue behind commands nor hold up taps.
 * Cover dispatch and final JSON encoding as well as the cache wait. The deadline
 * and worker may race, but only one of them can enqueue a response.
 */
internal class ReverseStateDispatcher(
    private val timer: ScheduledExecutorService,
    private val timeoutMs: Long = 4_500L,
    private val log: (String) -> Unit = {},
) {
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "reverse-state") }
    private val busy = AtomicBoolean()

    fun submit(
        id: Any?,
        current: () -> Boolean,
        read: () -> ApiResponse,
        send: (String) -> Unit,
    ) {
        val start = System.nanoTime()
        fun elapsed() = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
        val answered = AtomicBoolean()
        fun reply(payload: String, timedOut: Boolean = false) {
            if (!answered.compareAndSet(false, true)) return
            if (timedOut) log("stage=ws_timeout elapsedMs=${elapsed()}")
            if (!current()) {
                log("stage=socket_closed elapsedMs=${elapsed()}")
                return
            }
            try {
                send(payload)
                log("stage=ws_enqueued elapsedMs=${elapsed()}")
            } catch (_: Exception) {
                log("stage=ws_send_failed elapsedMs=${elapsed()}")
                if (current()) runCatching { send(ApiResponse.Error("state_send_failed").toJson(id)) }
            }
        }

        if (!busy.compareAndSet(false, true)) {
            log("stage=ws_busy")
            reply(ApiResponse.Error("state_busy").toJson(id))
            return
        }
        log("stage=ws_start")
        val deadline = timer.schedule({
            reply(ApiResponse.Error("state_dispatch_timeout").toJson(id), timedOut = true)
        }, timeoutMs, TimeUnit.MILLISECONDS)
        worker.execute {
            try {
                if (answered.get() || !current()) return@execute
                val queue = elapsed()
                val result = read()
                if (answered.get()) return@execute
                val ready = elapsed()
                val payload = result.toJson(id)
                log("stage=ws_encode queueMs=$queue readMs=${ready - queue} encodeMs=${elapsed() - ready}")
                reply(payload)
            } catch (_: Exception) {
                log("stage=ws_failed elapsedMs=${elapsed()}")
                reply(ApiResponse.Error("state_dispatch_failed").toJson(id))
            } catch (_: StackOverflowError) {
                log("stage=ws_depth_limit elapsedMs=${elapsed()}")
                reply(ApiResponse.Error("state_depth_limit").toJson(id))
            } finally {
                deadline.cancel(false)
                busy.set(false)
            }
        }
    }

    fun close() {
        worker.shutdownNow()
    }
}
