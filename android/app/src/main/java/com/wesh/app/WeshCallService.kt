package com.wesh.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder

/**
 * Keeps a WESH call going when the person leaves the app: a foreground service of type microphone,
 * with an ongoing notice to come back or hang up. It is started while WESH is on screen (placing or
 * answering the call), which is when Android lets an app hold the microphone in the background.
 */
class WeshCallService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val alias = intent?.getStringExtra(EXTRA_ALIAS).orEmpty().ifBlank { "tu contacto" }
        val notice = WeshCallNotices.ongoing(this, alias)
        try {
            if (Build.VERSION.SDK_INT >= 30) startForeground(WeshCallNotices.ONGOING_ID, notice, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            else startForeground(WeshCallNotices.ONGOING_ID, notice)
            running = true
        } catch (_: RuntimeException) {
            // Android refused (for example, WESH was no longer on screen): the call stays tied to the app.
            running = false
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        running = false
        super.onDestroy()
    }

    companion object {
        private const val EXTRA_ALIAS = "alias"

        /** True while the service holds the call in the foreground. */
        @Volatile var running = false
            private set

        fun start(context: Context, alias: String) {
            val app = context.applicationContext
            runCatching {
                app.startForegroundService(Intent(app, WeshCallService::class.java).putExtra(EXTRA_ALIAS, alias))
            }
        }

        fun stop(context: Context) {
            val app = context.applicationContext
            runCatching { app.stopService(Intent(app, WeshCallService::class.java)) }
            running = false
        }
    }
}

/** Notices for calls: the incoming call that rings with WESH closed, and the call in progress. */
internal object WeshCallNotices {
    const val INCOMING_CHANNEL = "wesh_calls_incoming"
    const val ONGOING_CHANNEL = "wesh_call_live"
    const val INCOMING_ID = 0x5E5C
    const val ONGOING_ID = 0x5E5D
    const val EXTRA_CALL = "wesh.call"
    const val ACTION_DECLINE = "com.wesh.app.call.DECLINE"
    const val ACTION_HANGUP = "com.wesh.app.call.HANGUP"

    /** Rings for [alias] with a full-screen notice. False when notices are off: then the caller hears busy. */
    fun ring(context: Context, name: String): Boolean {
        val app = context.applicationContext
        val alias = name.ifBlank { "un contacto" }
        if (!WeshMessageNotifier.allowed(app)) return false
        val manager = app.getSystemService(NotificationManager::class.java) ?: return false
        manager.createNotificationChannel(NotificationChannel(INCOMING_CHANNEL, "Llamadas entrantes", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "Suena cuando un contacto te llama por WESH con la app cerrada."
        })
        val open = activity(app, "ring", 1)
        manager.notify(INCOMING_ID, Notification.Builder(app, INCOMING_CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_phone_call)
            .setContentTitle("Llamada de $alias")
            .setContentText("Llamada por WESH")
            .setCategory(Notification.CATEGORY_CALL)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(Notification.Builder(app, INCOMING_CHANNEL).setSmallIcon(android.R.drawable.stat_sys_phone_call)
                .setContentTitle("Llamada por WESH").build())
            .setOngoing(true)
            .setContentIntent(open)
            .setFullScreenIntent(open, true)
            .addAction(Notification.Action.Builder(null, "Contestar", activity(app, "answer", 2)).build())
            .addAction(Notification.Action.Builder(null, "Rechazar", broadcast(app, ACTION_DECLINE, 3)).build())
            .build())
        return true
    }

    fun stopRinging(context: Context) {
        context.applicationContext.getSystemService(NotificationManager::class.java)?.cancel(INCOMING_ID)
    }

    fun ongoing(context: Context, alias: String): Notification {
        val manager = context.getSystemService(NotificationManager::class.java)
        // Default importance keeps the notice (and its "Colgar") on top instead of among the silenced ones; it makes no sound.
        manager?.createNotificationChannel(NotificationChannel(ONGOING_CHANNEL, "Llamada en curso", NotificationManager.IMPORTANCE_DEFAULT).apply {
            setSound(null, null)
            enableVibration(false)
        })
        manager?.deleteNotificationChannel("wesh_calls")
        return Notification.Builder(context, ONGOING_CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_phone_call)
            .setContentTitle("Llamada con $alias")
            .setContentText("Toca para volver a WESH")
            .setCategory(Notification.CATEGORY_CALL)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setOngoing(true)
            .setUsesChronometer(true)
            .setContentIntent(activity(context, "show", 4))
            .addAction(Notification.Action.Builder(null, "Colgar", broadcast(context, ACTION_HANGUP, 5)).build())
            .build()
    }

    private fun activity(context: Context, what: String, code: Int): PendingIntent = PendingIntent.getActivity(context, code,
        Intent(context, MainActivity::class.java).putExtra(EXTRA_CALL, what)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    private fun broadcast(context: Context, action: String, code: Int): PendingIntent = PendingIntent.getBroadcast(context, code,
        Intent(context, WeshCallReceiver::class.java).setAction(action), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
}

/** "Rechazar" and "Colgar" from the call notices. Not exported: only WESH's own notices reach it. */
class WeshCallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            WeshCallNotices.ACTION_DECLINE -> WeshCall.hangup("Rechazaste la llamada.")
            WeshCallNotices.ACTION_HANGUP -> WeshCall.hangup()
        }
    }
}
