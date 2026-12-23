package com.wesh.app

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import com.wesh.app.nexus.SafeKind
import com.wesh.app.nexus.SafeMessage
import com.wesh.app.nexus.SafeModel

/**
 * Chats 2.0 notices for new messages (WESH NEXT Block C). Shown only while WESH is not on screen,
 * never for a muted chat, and only once Android allowed notifications. On the lock screen Android
 * shows "Nuevo mensaje en WESH" unless the person chose to show contents there. A reply typed in
 * the notice is saved like any message and travels when there is a connection.
 */
internal object WeshMessageNotifier {
    const val CHANNEL = "wesh_messages"
    const val EXTRA_CHAT = "com.wesh.app.CHAT"
    const val EXTRA_GROUP = "com.wesh.app.GROUP"
    const val SAFE_CHANNEL = "wesh_safe"
    private const val ACTION_REPLY = "com.wesh.app.REPLY"
    internal const val ACTION_SAFE_OK = "com.wesh.app.SAFE_OK"
    private const val KEY_REPLY = "reply"

    /** Set by the chat plugin while the app is on screen. */
    @Volatile var foreground = false

    fun allowed(context: Context): Boolean =
        Build.VERSION.SDK_INT < 33 ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    /** Called after a new message from [peer] was stored. [preview] is what the notice says. */
    fun incoming(context: Context, store: ChatStore, peer: String, preview: String) {
        if (!allowed(context)) return
        if (foreground && SafeModel.parse(preview)?.kind?.urgent != true) return
        val app = context.applicationContext
        val alias = runCatching { store.contacts().firstOrNull { it.fingerprint == peer && !it.blocked }?.alias }.getOrNull() ?: return
        val safe = SafeModel.parse(preview)
        // A request for help from a contact is shown even in a muted chat, on its own channel that the
        // person can silence in Android's settings.
        if (safe?.kind?.urgent == true) return urgent(app, peer, alias, safe)
        if (runCatching { ChatLibrary(store).muted(peer) }.getOrDefault(true)) return
        val manager = app.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Mensajes", NotificationManager.IMPORTANCE_HIGH))
        val text = when (safe?.kind) {
            SafeKind.CHECK -> "Te pregunta si estás bien."
            SafeKind.OK -> "Avisa que está bien."
            SafeKind.POINT -> "Comparte un punto de encuentro: ${safe.title}"
            SafeKind.LIVE -> "Comparte su ubicación en vivo."
            else -> preview
        }
        manager.notify(peer.hashCode(), build(app, peer, alias, text.take(160), safe?.kind == SafeKind.CHECK))
    }

    private fun urgent(context: Context, peer: String, alias: String, safe: SafeMessage) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(NotificationChannel(SAFE_CHANNEL, "Avisos de ayuda de WESH Safe",
            NotificationManager.IMPORTANCE_HIGH).apply {
            description = "Cuando un contacto pide ayuda o envía un SOS por WESH."
        })
        val title = if (safe.kind == SafeKind.SOS) "$alias envió un SOS" else "$alias necesita ayuda"
        val text = safe.note.lineSequence().firstOrNull { it.isNotBlank() }?.take(160)
            ?: if (safe.location != null) "Incluye su ubicación. Ábrelo en WESH." else "Ábrelo en WESH para ver el aviso."
        manager.notify(("safe" + peer).hashCode(), Notification.Builder(context, SAFE_CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle(title)
            .setContentText(text)
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(Notification.Builder(context, SAFE_CHANNEL).setSmallIcon(android.R.drawable.stat_sys_warning)
                .setContentTitle("Aviso de ayuda en WESH").build())
            .setContentIntent(open(context, peer))
            .setAutoCancel(true)
            .build())
    }

    /**
     * A new message in a group or channel. The title is the group's name and the text says who wrote
     * it. There is no reply from the notice here: the group is opened instead.
     */
    fun incomingGroup(context: Context, store: ChatStore, groups: ChatGroups, group: String, sender: String, body: String) {
        if (foreground || !allowed(context)) return
        val app = context.applicationContext
        val state = groups.state(group) ?: return
        if (groups.muted(group)) return
        val alias = runCatching { store.contacts().firstOrNull { it.fingerprint == sender }?.alias }.getOrNull() ?: "Alguien del grupo"
        val manager = app.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Mensajes", NotificationManager.IMPORTANCE_HIGH))
        val hidden = Notification.Builder(app, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle("Nuevo mensaje en WESH")
            .build()
        val text = if (state.channel) body.take(160) else "$alias: ${body.take(160)}"
        manager.notify(group.hashCode(), Notification.Builder(app, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(state.name)
            .setContentText(text)
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(hidden)
            .setContentIntent(PendingIntent.getActivity(app, group.hashCode(),
                Intent(app, MainActivity::class.java).putExtra(EXTRA_GROUP, group)
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
            .setAutoCancel(true)
            .build())
    }

    /** A call that rang while WESH was not on screen, or that nobody answered. */
    fun missedCall(context: Context, store: ChatStore, peer: String) {
        if (!allowed(context)) return
        val app = context.applicationContext
        val alias = runCatching { store.contacts().firstOrNull { it.fingerprint == peer && !it.blocked }?.alias }.getOrNull() ?: return
        if (runCatching { ChatLibrary(store).muted(peer) }.getOrDefault(true)) return
        val manager = app.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Mensajes", NotificationManager.IMPORTANCE_HIGH))
        manager.notify(("call" + peer).hashCode(), Notification.Builder(app, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_missed_call)
            .setContentTitle("Llamada perdida")
            .setContentText("$alias te llamó por WESH.")
            .setCategory(Notification.CATEGORY_MISSED_CALL)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(Notification.Builder(app, CHANNEL).setSmallIcon(android.R.drawable.stat_notify_missed_call)
                .setContentTitle("Llamada perdida en WESH").build())
            .setContentIntent(open(app, peer))
            .setAutoCancel(true)
            .build())
    }

    /** Replaces the notice after a reply so the person sees it was kept, not that it arrived. */
    fun replied(context: Context, peer: String, alias: String) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.notify(peer.hashCode(), Notification.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(alias)
            .setContentText("Respuesta guardada. Se envía cuando haya conexión.")
            .setContentIntent(open(context, peer))
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setAutoCancel(true)
            .build())
    }

    fun clear(context: Context, peer: String) {
        context.getSystemService(NotificationManager::class.java)?.cancel(peer.hashCode())
    }

    private fun build(context: Context, peer: String, alias: String, preview: String, safeCheck: Boolean = false): Notification {
        val reply = Intent(context, WeshReplyReceiver::class.java).setAction(ACTION_REPLY).putExtra(EXTRA_CHAT, peer)
        // RemoteInput needs a mutable intent; it is explicit, to a receiver that is not exported.
        val replyIntent = PendingIntent.getBroadcast(context, peer.hashCode(), reply,
            PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0))
        val action = Notification.Action.Builder(null, "Responder", replyIntent)
            .addRemoteInput(RemoteInput.Builder(KEY_REPLY).setLabel("Responder a $alias").build())
            .build()
        val hidden = Notification.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle("Nuevo mensaje en WESH")
            .build()
        return Notification.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(alias)
            .setContentText(preview)
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(hidden)
            .setContentIntent(open(context, peer))
            .addAction(action)
            .apply {
                if (safeCheck) addAction(Notification.Action.Builder(null, "Estoy bien", PendingIntent.getBroadcast(context,
                    ("ok" + peer).hashCode(), Intent(context, WeshReplyReceiver::class.java).setAction(ACTION_SAFE_OK)
                        .putExtra(EXTRA_CHAT, peer), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)).build())
            }
            .setAutoCancel(true)
            .build()
    }

    private fun open(context: Context, peer: String): PendingIntent = PendingIntent.getActivity(context, peer.hashCode(),
        Intent(context, MainActivity::class.java).putExtra(EXTRA_CHAT, peer)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    internal fun replyText(intent: Intent): String? =
        RemoteInput.getResultsFromIntent(intent)?.getCharSequence(KEY_REPLY)?.toString()?.trim()?.takeIf { it.isNotEmpty() }
}

/** Saves a reply typed in a message notice. Not exported: only WESH's own notices reach it. */
class WeshReplyReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val peer = intent.getStringExtra(WeshMessageNotifier.EXTRA_CHAT) ?: return
        val text = if (intent.action == WeshMessageNotifier.ACTION_SAFE_OK)
            SafeModel.encode(SafeMessage(SafeKind.OK, "", "", null))
        else WeshMessageNotifier.replyText(intent) ?: return
        if (text.encodeToByteArray().size > 4096) return
        val pending = goAsync()
        Thread {
            try {
                ChatStore(context.applicationContext).use { store ->
                    val alias = store.contacts().firstOrNull { it.fingerprint == peer && !it.blocked }?.alias ?: return@use
                    store.queue(peer, text)
                    WeshMessageNotifier.replied(context, peer, alias)
                }
                WeshNexus.appEngine?.flush()
                WeshContinuousService.flush()
            } catch (_: Exception) {
                // Nothing is claimed: the notice stays as it was.
            } finally {
                pending.finish()
            }
        }.start()
    }
}
