package com.mobilerun.portal.core

/**
 * Phone-side pause gate + control status for the floating status ball.
 *
 * Pause/stop are enforced here, on the device, with no network dependency:
 * while paused or stopped, action RPCs are rejected before dispatch;
 * read-only methods (state/version/time/packages/status) still pass so
 * shark can observe and report. Stop is a hard latch: it stays until the
 * user resumes locally. Remote resume only releases PAUSED.
 *
 * The action log keeps only action types (never input text), in memory.
 */
object ControlGate {

    enum class Phase { IDLE, WORKING, PAUSED, STOPPED, DONE, ERROR }

    data class Snapshot(
        val phase: Phase,
        val label: String,
        val lastActionAtMs: Long,
        val log: List<String>,
        /** Latest shark reply text for the Siri overlay (state="reply"). */
        val reply: String = "",
        val replyAtMs: Long = 0L,
        val doneAtMs: Long = 0L,
    )

    private val ACTION_METHODS = setOf(
        "tap", "swipe", "global", "app", "app/stop", "app/deep-link",
        "keyboard/input", "input", "keyboard/clear", "clear",
        "keyboard/key", "key", "clipboard/set", "install",
        "stream/start", "sms/send", "files/upload", "files/delete",
        "overlay/set-visible", "screen/keepAwake/set", "cloud/reconnectAfterRestart/set",
        "triggers/rules/save", "triggers/rules/delete", "triggers/rules/setEnabled",
        "triggers/rules/test", "triggers/runs/delete", "triggers/runs/clear",
        "files/push", "files/fetch",
    )

    private val LABELS = mapOf(
        "tap" to "点击",
        "swipe" to "滑动",
        "global" to "系统按键",
        "app" to "打开应用",
        "app/stop" to "关闭应用",
        "app/deep-link" to "打开链接",
        "keyboard/input" to "输入文字",
        "input" to "输入文字",
        "keyboard/clear" to "清空输入",
        "clear" to "清空输入",
        "keyboard/key" to "按键",
        "key" to "按键",
        "state" to "读屏",
        "screenshot" to "截图",
        "packages" to "查看应用列表",
        "clipboard/set" to "设置剪贴板",
        "install" to "安装应用",
    )

    private val lock = Any()
    private var phase = Phase.IDLE
    private var label = ""
    private var lastActionAtMs = 0L
    private var doneAtMs = 0L
    private var reply = ""
    private var replyAtMs = 0L
    private val log = ArrayDeque<String>()
    private val listeners = mutableListOf<(Snapshot) -> Unit>()

    fun isActionMethod(method: String): Boolean = method in ACTION_METHODS

    fun labelFor(method: String): String = LABELS[method] ?: method

    /** Returns a rejection reason when [method] must not run, else null. */
    fun rejectionFor(method: String): String? = synchronized(lock) {
        if (!isActionMethod(method)) return null
        when (phase) {
            Phase.PAUSED -> "paused: user paused phone control on the device"
            Phase.STOPPED -> "stopped: user stopped phone control on the device"
            else -> null
        }
    }

    /** Atomic check+record: returns rejection reason or null. */
    fun checkAndRecord(method: String, nowMs: Long = System.currentTimeMillis()): String? {
        synchronized(lock) {
            if (isActionMethod(method)) {
                when (phase) {
                    Phase.PAUSED -> return "paused: user paused phone control on the device"
                    Phase.STOPPED -> return "stopped: user stopped phone control on the device"
                    else -> {}
                }
            }
        }
        onMethod(method, nowMs)
        // Re-validate: pause may have landed between record and dispatch.
        return rejectionFor(method)
    }

    /** Record an incoming RPC: updates phase/label/log (type only). */
    fun onMethod(method: String, nowMs: Long = System.currentTimeMillis()) {
        if (method == "status" || method == "version" || method == "time") return
        val snap = synchronized(lock) {
            if (phase == Phase.PAUSED || phase == Phase.STOPPED) return
            phase = Phase.WORKING
            label = labelFor(method)
            lastActionAtMs = nowMs
            log.addLast(label)
            while (log.size > 8) log.removeFirst()
            snapshotLocked()
        }
        notify(snap)
    }

    /**
     * Custom status from shark: state = working|done|error|idle|resume|reply.
     * "reply" only stores display text for the Siri overlay typewriter; it
     * never changes phase (a reply must not resume a user pause/stop latch)
     * and does not count as action progress for stall detection.
     */
    fun onCustomStatus(text: String, state: String, nowMs: Long = System.currentTimeMillis()) {
        val snap = synchronized(lock) {
            if (phase == Phase.STOPPED && state != "reply") return
            if (phase == Phase.PAUSED && state != "reply" && state != "resume") return
            when (state) {
                "reply" -> {
                    reply = SiriLogic.truncateReply(text)
                    replyAtMs = maxOf(nowMs, replyAtMs + 1)
                }
                "done" -> { doneAtMs = nowMs; phase = Phase.DONE; label = text.ifEmpty { "完成" } }
                "error" -> { phase = Phase.ERROR; label = text.ifEmpty { "出错了" } }
                "idle" -> { phase = Phase.IDLE; label = text }
                "resume" -> {
                    // STOPPED is a user latch: only the ball can clear it.
                    if (phase == Phase.PAUSED) {
                        phase = Phase.IDLE; label = ""
                    }
                }
                else -> {
                    if (phase != Phase.PAUSED && phase != Phase.STOPPED) {
                        phase = Phase.WORKING
                        if (text.isNotEmpty()) label = text
                        lastActionAtMs = nowMs
                    }
                }
            }
            snapshotLocked()
        }
        notify(snap)
    }

    fun pause() = changePause(true)
    fun resumeLocally() = changePause(false)
    fun togglePause() = changePause(null)

    private fun changePause(pause: Boolean?) {
        val snap = synchronized(lock) {
            val locked = phase == Phase.PAUSED || phase == Phase.STOPPED
            if (pause == locked) return
            phase = when (phase) {
                Phase.PAUSED, Phase.STOPPED -> Phase.IDLE
                else -> Phase.PAUSED
            }
            if (phase == Phase.IDLE) label = ""
            snapshotLocked()
        }
        notify(snap)
    }

    fun stop() {
        val snap = synchronized(lock) {
            phase = Phase.STOPPED
            label = ""
            snapshotLocked()
        }
        notify(snap)
    }

    fun snapshot(): Snapshot = synchronized(lock) { snapshotLocked() }

    private fun snapshotLocked() =
        Snapshot(phase, label, lastActionAtMs, log.toList(), reply, replyAtMs, doneAtMs)

    fun addListener(l: (Snapshot) -> Unit) { synchronized(lock) { listeners.add(l) } }
    fun removeListener(l: (Snapshot) -> Unit) { synchronized(lock) { listeners.remove(l) } }

    private fun notify(snap: Snapshot) {
        val copy = synchronized(lock) { listeners.toList() }
        copy.forEach { runCatching { it(snap) } }
    }

    /** Test-only reset. */
    fun resetForTest() = synchronized(lock) {
        phase = Phase.IDLE; label = ""; lastActionAtMs = 0L; log.clear()
        reply = ""; replyAtMs = 0L; doneAtMs = 0L
    }
}
