package com.wesh.app

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import com.wesh.app.nexus.LiveShare
import com.wesh.app.nexus.SafeKind
import com.wesh.app.nexus.SafeLocation
import java.util.concurrent.Executors

/**
 * WESH Safe live location. It runs only after the person chose who and for how long, as a
 * foreground service of type location with a notice that stays visible the whole time and a button
 * to stop. It ends by itself at the chosen time, and when WESH is closed from the recent apps.
 * Every reading travels as an ordinary end-to-end encrypted Safe message: nothing goes to a server.
 */
class WeshLiveLocationService : Service(), LocationListener {
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var store: ChatStore? = null
    private var listening = false
    private var last: Location? = null
    private val current = mutableMapOf<String, Pair<String, Long>>()
    private val stopAtEnd = Runnable { finish() }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            finish()
            return START_NOT_STICKY
        }
        val minutes = intent?.getIntExtra(EXTRA_MINUTES, 0) ?: 0
        val peers = intent?.getStringArrayExtra(EXTRA_PEERS)?.toList().orEmpty()
        val names = intent?.getStringExtra(EXTRA_NAMES).orEmpty()
        if (!LiveShare.durationOk(minutes) || peers.isEmpty() || peers.size > LiveShare.MAX_PEERS) {
            stopSelf()
            return START_NOT_STICKY
        }
        val until = System.currentTimeMillis() + minutes * 60_000L
        try {
            val notice = notice(this, names, until)
            if (Build.VERSION.SDK_INT >= 30) startForeground(NOTICE_ID, notice, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
            else startForeground(NOTICE_ID, notice)
        } catch (_: RuntimeException) {
            // Android refused (no location permission, or WESH was not on screen): nothing is shared.
            state = null
            stopSelf()
            return START_NOT_STICKY
        }
        if (store == null) store = ChatStore(applicationContext)
        main.removeCallbacks(stopAtEnd)
        worker.execute { current.clear() }
        state = Live(until, peers, names, null, 0)
        if (!listen()) {
            state = null
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        main.postDelayed(stopAtEnd, until - System.currentTimeMillis())
        return START_NOT_STICKY
    }

    @SuppressLint("MissingPermission")
    private fun listen(): Boolean {
        val manager = getSystemService(LocationManager::class.java) ?: return false
        val providers = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
            .filter { runCatching { manager.isProviderEnabled(it) }.getOrDefault(false) }
        if (providers.isEmpty()) return false
        if (listening) manager.removeUpdates(this)
        providers.forEach { provider ->
            runCatching { manager.requestLocationUpdates(provider, LiveShare.UPDATE_MS, 0f, this, Looper.getMainLooper()) }
        }
        listening = true
        return true
    }

    override fun onLocationChanged(location: Location) {
        val live = state ?: return
        val now = System.currentTimeMillis()
        // GPS beats the network reading when both arrive in the same minute.
        val previous = last
        if (previous != null && now - previous.time < LiveShare.UPDATE_MS / 2 && location.hasAccuracy() && previous.hasAccuracy() &&
            location.accuracy > previous.accuracy) return
        last = location
        if (!LiveShare.due(live.lastSentAt, now)) return
        state = live.copy(lastSentAt = now)
        publish(location, live.until, ended = false)
    }

    @Deprecated("Needed below Android 10")
    override fun onStatusChanged(provider: String?, status: Int, extras: android.os.Bundle?) = Unit
    override fun onProviderEnabled(provider: String) = Unit
    override fun onProviderDisabled(provider: String) = Unit

    private fun publish(location: Location, until: Long, ended: Boolean) {
        val place = runCatching {
            SafeLocation(location.latitude, location.longitude, if (location.hasAccuracy()) location.accuracy.toInt().coerceIn(0, 100_000) else null, null)
        }.getOrNull() ?: return
        val peers = state?.peers ?: return
        val readingAt = location.time.takeIf { it > 0 } ?: System.currentTimeMillis()
        worker.execute {
            val chats = store ?: return@execute
            val safe = ChatSafe(chats)
            val content = ChatContent(chats, ChatMedia(applicationContext, chats))
            var sent = 0
            peers.forEach { peer ->
                runCatching {
                    val now = System.currentTimeMillis()
                    val open = current[peer]
                    if (open != null && LiveShare.step(open.second, now) == LiveShare.Step.EDIT) {
                        content.edit(peer, open.first, LiveShare.message(place, until, readingAt, ended))
                    } else {
                        val message = safe.send(SafeKind.LIVE, LiveShare.note(until, readingAt, ended), "", place, false, listOf(peer))
                            .first().message
                        current[peer] = message.id to message.time
                    }
                    sent++
                }
            }
            state?.let { state = it.copy(updates = it.updates + 1) }
            if (sent > 0) {
                WeshNexus.appEngine?.flush()
                WeshContinuousService.flush()
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun finish() {
        main.removeCallbacks(stopAtEnd)
        val live = state
        state = null
        if (listening) {
            runCatching { getSystemService(LocationManager::class.java)?.removeUpdates(this) }
            listening = false
        }
        // The last message says it ended, so an old place is never read as a live one.
        val final = last
        if (live != null && final != null) {
            state = live
            publish(final, live.until, ended = true)
            worker.execute { state = null }
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        finish()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        main.removeCallbacks(stopAtEnd)
        if (listening) runCatching { getSystemService(LocationManager::class.java)?.removeUpdates(this) }
        worker.execute { store?.close(); store = null }
        worker.shutdown()
        if (state != null) state = null
        super.onDestroy()
    }

    data class Live(val until: Long, val peers: List<String>, val names: String, val lastSentAt: Long?, val updates: Int)

    companion object {
        private const val EXTRA_MINUTES = "minutes"
        private const val EXTRA_PEERS = "peers"
        private const val EXTRA_NAMES = "names"
        private const val ACTION_STOP = "com.wesh.app.live.STOP"
        private const val CHANNEL = "wesh_live_location"
        private const val NOTICE_ID = 0x5E5F

        /** What is being shared right now, or null. */
        @Volatile var state: Live? = null
            private set

        fun start(context: Context, minutes: Int, peers: List<String>, names: String) {
            val app = context.applicationContext
            app.startForegroundService(Intent(app, WeshLiveLocationService::class.java)
                .putExtra(EXTRA_MINUTES, minutes).putExtra(EXTRA_PEERS, peers.toTypedArray()).putExtra(EXTRA_NAMES, names))
        }

        fun stop(context: Context) {
            val app = context.applicationContext
            if (state == null) return
            runCatching { app.startService(Intent(app, WeshLiveLocationService::class.java).setAction(ACTION_STOP)) }
        }

        private fun notice(context: Context, names: String, until: Long): Notification {
            val manager = context.getSystemService(NotificationManager::class.java)
            manager?.createNotificationChannel(NotificationChannel(CHANNEL, "Ubicación en vivo", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Visible mientras compartes dónde estás desde WESH Safe."
                setSound(null, null)
                enableVibration(false)
            })
            val open = PendingIntent.getActivity(context, 0x5E60,
                Intent(context, MainActivity::class.java).putExtra(WeshPulse.EXTRA_OPEN, "safe")
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val stop = PendingIntent.getService(context, 0x5E61,
                Intent(context, WeshLiveLocationService::class.java).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            return Notification.Builder(context, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_mylocation)
                .setContentTitle("Compartes tu ubicación")
                .setContentText("Con ${names.ifBlank { "tus contactos" }} hasta las ${LiveShare.clock(until)}")
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setOngoing(true)
                .setContentIntent(open)
                .addAction(Notification.Action.Builder(null, "Detener", stop).build())
                .build()
        }
    }
}
