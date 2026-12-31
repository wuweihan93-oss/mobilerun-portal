package com.mobilerun.portal.core

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import com.mobilerun.portal.R
import com.mobilerun.portal.ui.MainActivity

/**
 * Control status as a Xiaomi focus notification (HyperOS Super Island) with a
 * plain ongoing-notification fallback in the same notification.
 *
 * The miui.focus.param extras only render on the island when Xiaomi has
 * approved this package+signature for focus notifications; otherwise HyperOS
 * drops the focus rendering and the ordinary ongoing notification (progress,
 * recent steps, pause/stop actions) is what the user sees. Either way this
 * class must never crash the accessibility service: everything is guarded.
 */
class IslandNotificationManager(private val context: Context) {

    private val handler = Handler(Looper.getMainLooper())
    private var started = false
    private var lastPostedKey = ""
    private var cachedMuseIntent: Intent? = null
    private var museLookupDone = false

    private val listener: (ControlGate.Snapshot) -> Unit = {
        handler.post { runCatching { render(ControlGate.snapshot()) } }
    }

    private val stallTicker = object : Runnable {
        override fun run() {
            if (!started) return
            runCatching { render(ControlGate.snapshot()) }
            handler.postDelayed(this, 1000)
        }
    }

    fun start() {
        if (started) {
            runCatching { render(ControlGate.snapshot()) }
            return
        }
        started = true
        runCatching {
            ensureChannel()
            ControlGate.addListener(listener)
            handler.post(stallTicker)
            render(ControlGate.snapshot())
        }.onFailure {
            stop()
            Log.w(TAG, "island start failed", it)
        }
    }

    fun stop() {
        if (!started) return
        started = false
        runCatching {
            ControlGate.removeListener(listener)
            handler.removeCallbacks(stallTicker)
            handler.removeCallbacksAndMessages(null)
            notificationManager().cancel(NOTIFICATION_ID)
            lastPostedKey = ""
        }
    }

    private fun notificationManager() =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.island_channel),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = context.getString(R.string.island_channel_desc)
            setShowBadge(false)
        }
        notificationManager().createNotificationChannel(channel)
    }

    private fun render(snap: ControlGate.Snapshot) {
        if (!started) return
        val enabled = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(PREF_ENABLED, true)
        // Siri overlay on duty -> island goes silent to avoid double display.
        // If the overlay fuses off (pref cleared) or permission is missing,
        // the island automatically resumes on the next tick.
        val siriActive = runCatching { SiriOverlayManager.isActive(context) }
            .getOrDefault(false)
        if (!enabled || siriActive || snap.phase == ControlGate.Phase.IDLE ||
            SiriLogic.doneExpired(snap, System.currentTimeMillis(), DONE_LINGER_MS)
        ) {
            if (lastPostedKey.isNotEmpty()) {
                notificationManager().cancel(NOTIFICATION_ID)
                lastPostedKey = ""
            }
            return
        }
        val now = System.currentTimeMillis()
        val stalled = snap.phase == ControlGate.Phase.WORKING &&
            snap.lastActionAtMs > 0 && now - snap.lastActionAtMs > STALL_MS
        val key = listOf(snap.phase, snap.label, stalled, snap.log.joinToString()).joinToString("|")
        if (key == lastPostedKey) return
        notificationManager().notify(NOTIFICATION_ID, build(snap, stalled))
        lastPostedKey = key
    }

    private fun build(snap: ControlGate.Snapshot, stalled: Boolean): android.app.Notification {
        val title = when {
            stalled -> context.getString(R.string.island_title_stalled)
            snap.phase == ControlGate.Phase.WORKING -> context.getString(R.string.island_title_working)
            snap.phase == ControlGate.Phase.PAUSED -> context.getString(R.string.island_title_paused)
            snap.phase == ControlGate.Phase.STOPPED -> context.getString(R.string.island_title_stopped)
            snap.phase == ControlGate.Phase.DONE -> context.getString(R.string.island_title_done)
            else -> context.getString(R.string.island_title_error)
        }
        val label = snap.label.ifEmpty { title }
        val accent = accentColor(snap.phase, stalled)
        val recent = snap.log.takeLast(8)
        val bigText = buildString {
            append(label)
            if (recent.isNotEmpty()) {
                append("\n")
                append(context.getString(R.string.island_recent, recent.joinToString(" → ")))
            }
        }
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(label)
            .setStyle(NotificationCompat.BigTextStyle().bigText(bigText))
            .setColor(accent)
            .setOngoing(snap.phase != ControlGate.Phase.DONE)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(openMusePendingIntent())
        when {
            snap.phase == ControlGate.Phase.WORKING && !stalled ->
                builder.setProgress(0, 0, true)
            snap.phase == ControlGate.Phase.DONE -> builder.setProgress(100, 100, false)
        }
        // Pause/resume + stop. Stop is a user latch: only these buttons clear it.
        when (snap.phase) {
            ControlGate.Phase.PAUSED, ControlGate.Phase.STOPPED -> builder.addAction(
                0, context.getString(R.string.island_action_resume),
                actionPendingIntent(ACTION_RESUME, 3),
            )
            ControlGate.Phase.WORKING, ControlGate.Phase.ERROR -> {
                builder.addAction(
                    0, context.getString(R.string.island_action_pause),
                    actionPendingIntent(ACTION_TOGGLE_PAUSE, 1),
                )
                builder.addAction(
                    0, context.getString(R.string.island_action_stop),
                    actionPendingIntent(ACTION_STOP, 2),
                )
            }
            else -> {}
        }
        val notification = builder.build()
        runCatching { attachFocusExtras(notification, snap, stalled, title, label, accent) }
            .onFailure { Log.w(TAG, "focus extras failed, plain notification only", it) }
        return notification
    }

    /** Xiaomi focus-notification / Super Island payload (param_v2). */
    private fun attachFocusExtras(
        notification: android.app.Notification,
        snap: ControlGate.Snapshot,
        stalled: Boolean,
        title: String,
        label: String,
        accent: Int,
    ) {
        val short = shortLabel(snap, stalled)
        val param = focusParamJson(
            title = title,
            label = label,
            short = short,
            accentHex = String.format("#%06X", 0xFFFFFF and accent),
        )
        val pics = Bundle().apply {
            putParcelable(PIC_KEY, Icon.createWithResource(context, R.mipmap.ic_launcher))
        }
        val actions = Bundle().apply {
            putParcelable(
                "miui.focus.action_pause",
                android.app.Notification.Action.Builder(
                    Icon.createWithResource(context, R.mipmap.ic_launcher),
                    context.getString(
                        if (snap.phase == ControlGate.Phase.PAUSED ||
                            snap.phase == ControlGate.Phase.STOPPED
                        ) R.string.island_action_resume else R.string.island_action_pause,
                    ),
                    if (snap.phase == ControlGate.Phase.PAUSED || snap.phase == ControlGate.Phase.STOPPED)
                        actionPendingIntent(ACTION_RESUME, 3) else actionPendingIntent(ACTION_TOGGLE_PAUSE, 1),
                ).build(),
            )
            putParcelable(
                "miui.focus.action_stop",
                android.app.Notification.Action.Builder(
                    Icon.createWithResource(context, R.mipmap.ic_launcher),
                    context.getString(R.string.island_action_stop),
                    actionPendingIntent(ACTION_STOP, 2),
                ).build(),
            )
        }
        notification.extras.putString("miui.focus.param", param)
        notification.extras.putBundle("miui.focus.pics", pics)
        notification.extras.putBundle("miui.focus.actions", actions)
    }

    private fun shortLabel(snap: ControlGate.Snapshot, stalled: Boolean): String = when {
        stalled -> "卡顿"
        snap.phase == ControlGate.Phase.PAUSED -> "已暂停"
        snap.phase == ControlGate.Phase.STOPPED -> "已停止"
        snap.phase == ControlGate.Phase.DONE -> "完成"
        snap.phase == ControlGate.Phase.ERROR -> "出错"
        snap.label.isNotEmpty() -> snap.label.take(4)
        else -> "操控中"
    }

    private fun actionPendingIntent(action: String, requestCode: Int): PendingIntent {
        val intent = Intent(context, IslandActionReceiver::class.java).setAction(action)
        return PendingIntent.getBroadcast(
            context, requestCode, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    /** Tap goes to the Muse app when present (matched by launcher label). */
    private fun openMusePendingIntent(): PendingIntent {
        if (museLookupDone) {
            val cached = cachedMuseIntent
            val intent = (cached?.let { Intent(it) }
                ?: Intent(context, MainActivity::class.java)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            return PendingIntent.getActivity(
                context, 0, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
        museLookupDone = true
        val launch = runCatching {
            val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            context.packageManager.queryIntentActivities(main, 0)
                .firstOrNull {
                    it.loadLabel(context.packageManager).toString()
                        .equals("Muse", ignoreCase = true)
                }
                ?.let { context.packageManager.getLaunchIntentForPackage(it.activityInfo.packageName) }
        }.getOrNull()
        cachedMuseIntent = launch
        val intent = (launch ?: Intent(context, MainActivity::class.java)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        return PendingIntent.getActivity(
            context, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    companion object {
        private const val TAG = "IslandNotification"
        const val CHANNEL_ID = "shark_island_status"
        const val NOTIFICATION_ID = 7310
        const val PREFS = "portal_prefs"
        const val PREF_ENABLED = "island_enabled"
        const val ACTION_TOGGLE_PAUSE = "com.mobilerun.portal.action.ISLAND_TOGGLE_PAUSE"
        const val ACTION_RESUME = "com.mobilerun.portal.action.ISLAND_RESUME"
        const val ACTION_STOP = "com.mobilerun.portal.action.ISLAND_STOP"
        private const val PIC_KEY = "miui.focus.pic_imageText"
        private const val STALL_MS = 5000L
        private const val DONE_LINGER_MS = 4000L

        fun accentColor(phase: ControlGate.Phase, stalled: Boolean): Int = when {
            stalled -> Color.rgb(0xF5, 0xA6, 0x23)
            phase == ControlGate.Phase.DONE -> Color.rgb(0x2E, 0xCC, 0x71)
            phase == ControlGate.Phase.ERROR -> Color.rgb(0xE7, 0x4C, 0x3C)
            phase == ControlGate.Phase.PAUSED || phase == ControlGate.Phase.STOPPED ->
                Color.rgb(0x8E, 0x8E, 0x93)
            else -> Color.rgb(0xFF, 0x7A, 0x9E)
        }

        /** Pure param_v2 builder (unit-testable, no org.json stub). */
        fun focusParamJson(title: String, label: String, short: String, accentHex: String): String {
            fun q(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n") + "\""
            return "{" +
                "\"param_v2\":{" +
                "\"protocol\":1," +
                "\"business\":\"phone_control\"," +
                "\"enableFloat\":false," +
                "\"islandFirstFloat\":false," +
                "\"updatable\":true," +
                "\"reopen\":\"reopen\"," +
                "\"filterWhenNoPermission\":false," +
                "\"timeout\":60," +
                "\"ticker\":${q(label)}," +
                "\"tickerPic\":${q(PIC_KEY)}," +
                "\"aodTitle\":${q(label)}," +
                "\"aodPic\":${q(PIC_KEY)}," +
                "\"param_island\":{" +
                "\"islandProperty\":1," +
                "\"islandTimeout\":3600," +
                "\"highlightColor\":${q(accentHex)}," +
                "\"bigIslandArea\":{" +
                "\"imageTextInfoLeft\":{\"type\":1," +
                "\"picInfo\":{\"type\":1,\"pic\":${q(PIC_KEY)}}," +
                "\"textInfo\":{\"title\":${q(short)},\"showHighlightColor\":true}}," +
                "\"textInfo\":{\"title\":${q(short)},\"content\":${q(label.take(8))}," +
                "\"showHighlightColor\":true}" +
                "}," +
                "\"smallIslandArea\":{\"picInfo\":{\"type\":1,\"pic\":${q(PIC_KEY)}}}" +
                "}," +
                "\"baseInfo\":{\"type\":2,\"title\":${q(title)}," +
                "\"content\":${q(label)},\"colorTitle\":${q(accentHex)}}," +
                "\"hintInfo\":{\"type\":1,\"title\":${q(short)}," +
                "\"actionInfo\":{\"action\":\"miui.focus.action_pause\"}}" +
                "}" +
                "}"
        }
    }
}

/** Notification action buttons: pause/resume/stop, enforced on-device. */
class IslandActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        runCatching {
            when (intent?.action) {
                IslandNotificationManager.ACTION_TOGGLE_PAUSE -> ControlGate.pause()
                IslandNotificationManager.ACTION_RESUME -> ControlGate.resumeLocally()
                IslandNotificationManager.ACTION_STOP -> ControlGate.stop()
            }
        }
    }
}
