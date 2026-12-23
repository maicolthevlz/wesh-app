package com.wesh.app

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.result.ActivityResult
import androidx.core.content.FileProvider
import com.getcapacitor.annotation.ActivityCallback
import com.wesh.app.nexus.ContentRules
import java.io.File
import java.util.concurrent.Executors
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.os.Build
import com.getcapacitor.JSArray
import com.getcapacitor.JSObject
import com.getcapacitor.Plugin
import com.getcapacitor.PluginCall
import com.getcapacitor.PluginMethod
import com.getcapacitor.annotation.CapacitorPlugin
import com.getcapacitor.PermissionState
import com.getcapacitor.annotation.Permission
import com.getcapacitor.annotation.PermissionCallback
import java.util.Locale

@CapacitorPlugin(
    name = "WeshChat",
    permissions = [
        Permission(alias = "microphone", strings = [Manifest.permission.RECORD_AUDIO]),
        Permission(alias = "camera", strings = [Manifest.permission.CAMERA]),
        Permission(alias = "notifications", strings = [Manifest.permission.POST_NOTIFICATIONS])
    ]
)
class WeshChatPlugin : Plugin() {
    private val fingerprintPattern = Regex("[0-9a-f]{64}")
    private lateinit var engine: WeshSessionEngine
    private lateinit var store: ChatStore
    private lateinit var media: ChatMedia
    private lateinit var groups: ChatGroups
    private lateinit var content: ChatContent
    private lateinit var library: ChatLibrary
    private lateinit var swarm: ChatSwarm
    private val files = Executors.newSingleThreadExecutor()
    // While this app's own engine holds a session, its state wins over the background service's.
    private val continuousListener: (WeshSessionState) -> Unit = { if (engine.state().status == "idle") publish(it) }
    private val continuousMessages: (String) -> Unit = { changed(it) }

    override fun load() {
        store = ChatStore(context.applicationContext)
        media = ChatMedia(context.applicationContext, store)
        groups = ChatGroups(store)
        content = ChatContent(store, media)
        library = ChatLibrary(store)
        swarm = ChatSwarm(context.applicationContext, store, groups)
        engine = WeshSessionEngine(context.applicationContext, {
            if (!WeshContinuous.enabled || it.status != "idle") publish(it)
            WeshNexus.sessionChanged(it)
        }, ::changed)
        WeshNexus.appEngine = engine
        WeshTyping.listener = { peer, active -> notifyListeners("typing", JSObject().put("fingerprint", peer).put("active", active)) }
        WeshCall.videoListener = { who, jpeg, turns ->
            notifyListeners("callVideo", JSObject().put("who", who).put("turns", turns).apply {
                if (jpeg == null) put("stopped", true) else put("data", android.util.Base64.encodeToString(jpeg, android.util.Base64.NO_WRAP))
            })
        }
        WeshCall.listener = { state, muted ->
            notifyListeners("callChanged", callJson(state, muted))
            if (state.phase == com.wesh.app.nexus.CallPhase.IDLE && !WeshMessageNotifier.foreground && !picking) engine.stop()
        }
        WeshContinuous.addListeners(continuousListener, continuousMessages)
        receiveShare(activity?.intent)
        receiveChat(activity?.intent)
        receiveCall(activity?.intent)
    }

    /** "Contestar" from the incoming-call notice answers at once when the microphone is already allowed. */
    private fun receiveCall(intent: Intent?) {
        val what = intent?.getStringExtra(WeshCallNotices.EXTRA_CALL) ?: return
        intent.removeExtra(WeshCallNotices.EXTRA_CALL)
        if (what == "answer" && WeshCall.state().phase == com.wesh.app.nexus.CallPhase.RINGING &&
            getPermissionState("microphone") == PermissionState.GRANTED) {
            val app = context.applicationContext
            Thread({ WeshCall.accept(app) }, "wesh-call-answer").start()
        }
    }

    private fun json(state: WeshSessionState) = JSObject().put("status", state.status)
        .put("detail", state.detail).put("peer", state.peer)
        .put("continuous", WeshContinuous.enabled)
        .put("code", state.code).put("peerAlias", state.peerAlias)
        .put("peerFingerprint", state.peerFingerprint)

    private fun state() = json(
        if (WeshContinuous.enabled && engine.state().status == "idle") WeshContinuous.state else engine.state())

    private fun publish(state: WeshSessionState) {
        notifyListeners("sessionChanged", json(state))
        // A contact added on screen joins Always On at once, without enabling it one by one.
        // Started here, while WESH is visible, because Android limits starting it from the background.
        if (state.status == "authenticated" && Build.VERSION.SDK_INT >= 29 && !WeshContinuousService.alwaysOnRunning)
            runCatching { WeshContinuousService.startAlwaysOn(context) }
    }

    @PluginMethod
    @Synchronized
    fun getState(call: PluginCall) = call.resolve(state())

    @PluginMethod
    @Synchronized
    fun getDiagnostics(call: PluginCall) {
        database(call) { diagnostics() }
    }

    @PluginMethod
    @Synchronized
    fun copyDiagnostics(call: PluginCall) {
        database(call) {
            val report = diagnostics()
            val clipboard = context.getSystemService(ClipboardManager::class.java)
                ?: error("Portapapeles no disponible.")
            clipboard.setPrimaryClip(ClipData.newPlainText("Diagnóstico WESH", report.toString(2)))
            JSObject()
        }
    }

    private fun diagnostics(): JSObject {
        val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
        val wifiPermission = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.NEARBY_WIFI_DEVICES
            else Manifest.permission.ACCESS_FINE_LOCATION
        val blePermission = if (Build.VERSION.SDK_INT >= 31) Manifest.permission.BLUETOOTH_SCAN
            else Manifest.permission.ACCESS_FINE_LOCATION
        val pending = WeshDatabase(context.applicationContext).use { helper ->
            helper.readableDatabase.rawQuery("SELECT count(*) FROM outbox", null).use { cursor ->
                cursor.moveToFirst()
                cursor.getInt(0)
            }
        }
        return JSObject().put("androidApi", Build.VERSION.SDK_INT)
            .put("tls13Supported", Build.VERSION.SDK_INT >= 29)
            .put("wifiEnabled", wifi?.isWifiEnabled == true)
            .put("wifiPermission", context.checkSelfPermission(wifiPermission) == PackageManager.PERMISSION_GRANTED)
            .put("bleAvailable", context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE))
            .put("blePermission", context.checkSelfPermission(blePermission) == PackageManager.PERMISSION_GRANTED)
            .put("wifiDirectGroup", WifiDirectLink.state != null)
            .put("session", state().getString("status"))
            .put("pendingMessages", pending)
            .put("sentFrames", engine.submittedFrames.get())
            .put("receivedFrames", engine.receivedFrames.get())
            .put("reconnects", engine.reconnects.get())
    }

    @PluginMethod
    @Synchronized
    fun startSession(call: PluginCall) {
        val pin = fingerprint(call) ?: return
        if (Build.VERSION.SDK_INT < 29) {
            call.reject("El chat seguro requiere Android 10 o posterior.", "TLS_UNSUPPORTED")
            return
        }
        val status = engine.state().status
        // The radar's own introduction listener gives way to a session started by hand.
        if (WeshContinuous.enabled || (status != "idle" && !(status == "listening" && WeshNexus.active))) {
            call.reject("Cierra la sesión actual para iniciar otra.", "BUSY")
            return
        }
        try {
            when (call.getString("role")) {
                "direct" -> {
                    val link = WifiDirectLink.state ?: error("Conecta primero el grupo Wi-Fi Direct.")
                    engine.start(pin, link.host, link.groupOwner, true)
                }
                "bluetooth" -> engine.startBluetooth(pin, WeshBleTransport.state
                    ?: error("Conecta primero un dispositivo desde Radar."))
                "host", "join" -> {
                    val listening = call.getString("role") == "host"
                    val typed = call.getString("host")?.trim().orEmpty()
                    // Listening needs this phone's own address: take it from Wi-Fi instead of asking for it.
                    val host = if (listening && typed.isEmpty()) wifiIpv4()
                        ?: error("Conéctate a una red Wi-Fi para escuchar.") else typed
                    engine.start(pin, host, listening, false)
                    if (listening && typed.isEmpty())
                        return call.resolve(state().put("detail", "El otro teléfono debe conectar a $host"))
                }
                else -> error("Selecciona cómo conectar.")
            }
            call.resolve(state())
        } catch (error: Exception) {
            call.reject(error.message ?: "No se pudo preparar la conexión.", "SESSION_SETUP")
        }
    }

    /** Private IPv4 of this phone on its Wi-Fi network, or null without one. */
    @Suppress("DEPRECATION")
    private fun wifiIpv4(): String? {
        val manager = context.getSystemService(android.net.ConnectivityManager::class.java) ?: return null
        return manager.allNetworks.firstNotNullOfOrNull { network ->
            val caps = manager.getNetworkCapabilities(network)
            if (caps == null || !caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) return@firstNotNullOfOrNull null
            manager.getLinkProperties(network)?.linkAddresses?.map { it.address }
                ?.firstOrNull { it is java.net.Inet4Address && it.isSiteLocalAddress }?.hostAddress
        }
    }

    /** Answer to the six-digit comparison: "Coinciden" (true) or "No coinciden" (false). */
    @PluginMethod
    fun confirmPairing(call: PluginCall) {
        val accepted = call.getBoolean("accepted") ?: return call.reject("Indica si el código coincide.")
        // While Always On runs, its engine handles introductions from the radar too.
        if ((WeshNexus.engine ?: engine).confirmPairing(accepted)) call.resolve(state())
        else call.reject("No hay un código pendiente.", "NO_PAIRING")
    }

    @PluginMethod
    fun startContinuous(call: PluginCall) {
        val pin = fingerprint(call) ?: return
        try {
            check(WeshReleasePolicy.experimental(context))
            check(Build.VERSION.SDK_INT >= 29) { "La conexión continua requiere Android 10 o posterior." }
            check(store.contacts().any { it.fingerprint == pin && !it.blocked }) {
                "Primero verifica a este contacto."
            }
            engine.stop()
            WeshContinuousService.start(context, pin)
            call.resolve()
        } catch (_: Exception) {
            call.reject("No se pudo activar WESH. Abre la app y comprueba que el contacto esté verificado.", "CONTINUOUS")
        }
    }

    /**
     * Always On 2.0. One consent covers every trusted contact; [setAlwaysOn] only leaves a
     * single contact out or brings it back.
     */
    @PluginMethod
    @Synchronized
    fun setAlwaysOnEnabled(call: PluginCall) {
        val enabled = call.getBoolean("enabled") ?: return call.reject("Indica si activas Siempre conectado.")
        try {
            check(!enabled || Build.VERSION.SDK_INT >= 29) { "Siempre conectado requiere Android 10 o posterior." }
            WeshContinuousService.setAlwaysOnEnabled(context, enabled)
            call.resolve(alwaysOn())
        } catch (error: IllegalStateException) {
            call.reject(error.message ?: "No se pudo cambiar Siempre conectado.", "ALWAYS_ON")
        } catch (_: Exception) {
            call.reject("No se pudo cambiar Siempre conectado. Abre WESH e inténtalo de nuevo.", "ALWAYS_ON")
        }
    }

    @PluginMethod
    @Synchronized
    fun setAlwaysOn(call: PluginCall) {
        val pin = fingerprint(call) ?: return
        val included = call.getBoolean("enabled") ?: return call.reject("Indica si incluyes a este contacto.")
        try {
            WeshContinuousService.setAlwaysOn(context, pin, included)
            call.resolve(alwaysOn())
        } catch (_: Exception) {
            call.reject("No se pudo cambiar Siempre conectado. Abre WESH e inténtalo de nuevo.", "ALWAYS_ON")
        }
    }

    @PluginMethod
    fun getAlwaysOn(call: PluginCall) {
        try { call.resolve(alwaysOn()) } catch (_: Exception) { call.reject("No se pudo leer Siempre conectado.", "ALWAYS_ON") }
    }

    @PluginMethod
    @Synchronized
    fun pauseAlwaysOn(call: PluginCall) {
        WeshContinuousService.pauseAlwaysOn(context)
        call.resolve(alwaysOn())
    }

    private fun alwaysOn(): JSObject {
        val settings = WeshContinuousService.alwaysOnSettings(context)
        val contacts = com.getcapacitor.JSArray()
        WeshContinuousService.alwaysOnContacts(context).sorted().forEach { contacts.put(it) }
        val excluded = com.getcapacitor.JSArray()
        settings.excluded.sorted().forEach { excluded.put(it) }
        return JSObject().put("enabled", settings.enabled).put("decided", settings.decided)
            .put("supported", Build.VERSION.SDK_INT >= 29)
            .put("contacts", contacts).put("excluded", excluded)
            .put("running", WeshContinuousService.alwaysOnRunning)
            .put("bluetooth", backgroundBluetooth())
    }

    /** Whether Always On can also use Bluetooth with WESH closed: ready, permission or android. */
    private fun backgroundBluetooth(): String = when {
        !WeshNexusBle.supported -> "android"
        listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_ADVERTISE,
            Manifest.permission.BLUETOOTH_CONNECT).any {
            context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        } -> "permission"
        else -> "ready"
    }

    @PluginMethod
    @Synchronized
    fun stopSession(call: PluginCall) {
        if (WeshContinuous.enabled || WeshContinuousService.rememberedPeer(context) != null)
            WeshContinuousService.pause(context)
        else engine.stop()
        call.resolve(state())
    }

    @PluginMethod
    fun getMesh(call: PluginCall) = database(call) {
        WeshRelayCoordinator(context, store).use {
            val stats = it.stats()
            JSObject().put("enabled", it.enabled()).put("queued", stats.queued).put("bytes", stats.bytes)
        }
    }

    @PluginMethod
    fun setMesh(call: PluginCall) = database(call) {
        WeshRelayCoordinator(context, store).use {
            it.setEnabled(call.getBoolean("enabled") == true)
            engine.flush()
            WeshContinuousService.flush()
            JSObject().put("enabled", it.enabled())
        }
    }

    @PluginMethod
    fun exportRadio(call: PluginCall) {
        try {
            check(WeshReleasePolicy.experimental(context))
            WeshRelayCoordinator(context, store).use {
                val result = it.exportRadio(call.getInt("index") ?: 0)
                val clipboard = context.getSystemService(ClipboardManager::class.java)
                    ?: error("Portapapeles no disponible.")
                clipboard.setPrimaryClip(ClipData.newPlainText("Sobre cifrado WESH", result.first))
                call.resolve(JSObject().put("count", result.second))
            }
        } catch (error: Exception) { call.reject(error.message ?: "No se pudo preparar el sobre.", "RADIO_EXPORT") }
    }

    @PluginMethod
    fun importRadio(call: PluginCall) {
        try {
            check(WeshReleasePolicy.experimental(context))
            WeshRelayCoordinator(context, store).use {
                val id = it.importRadio(call.getString("armor")?.trim().orEmpty(), ::changed)
                engine.flush()
                WeshContinuousService.flush()
                call.resolve(JSObject().put("id", id))
            }
        } catch (_: Exception) { call.reject("Sobre inválido, vencido, no verificado o sin consentimiento.", "RADIO_IMPORT") }
    }

    @PluginMethod
    fun listContacts(call: PluginCall) = database(call) {
        val preferences = library.preferences()
        val drafts = library.drafts()
        val now = System.currentTimeMillis()
        JSObject().put("contacts", JSArray().apply {
            store.contacts().forEach { contact ->
                val preference = preferences[contact.fingerprint]
                put(JSObject().put("fingerprint", contact.fingerprint)
                    .put("alias", contact.alias).put("blocked", contact.blocked)
                    .put("archived", preference?.archived == true)
                    .put("muted", preference?.mutedUntil?.let { it == 0L || it > now } == true)
                    .apply { preference?.mutedUntil?.takeIf { it > now }?.let { put("mutedUntil", it) } }
                    .apply { drafts[contact.fingerprint]?.let { put("draft", it) } })
            }
        })
    }

    /** Chats 2.0: archive a chat, or mute it for 8 hours, a week or until undone. Only this phone knows. */
    @PluginMethod
    fun setChatPreference(call: PluginCall) {
        val pin = fingerprint(call) ?: return
        database(call) {
            call.getBoolean("archived")?.let { library.setArchived(pin, it) }
            call.getString("muted")?.let {
                val now = System.currentTimeMillis()
                library.setMuted(pin, when (it) {
                    "off" -> null
                    "8h" -> now + 8 * 3_600_000L
                    "week" -> now + 7 * 86_400_000L
                    "always" -> 0L
                    else -> throw IllegalArgumentException(it)
                })
            }
            JSObject().put("ok", true)
        }
    }

    /** Keeps unsent text for a chat on this phone. Blank text removes the draft. */
    @PluginMethod
    fun saveDraft(call: PluginCall) {
        val pin = fingerprint(call) ?: return
        database(call) {
            library.setDraft(pin, call.getString("body").orEmpty())
            JSObject().put("saved", true)
        }
    }

    @PluginMethod
    fun setMessageFlag(call: PluginCall) = contentAction(call) { pin, id ->
        library.setFlag(pin, id, call.getString("flag").orEmpty(), call.getBoolean("on", false) == true)
    }

    /** Searches messages on this phone, in one chat or all of them; with only, lists starred or pinned messages. */
    @PluginMethod
    fun searchMessages(call: PluginCall) {
        val peer = call.getString("fingerprint")?.takeIf { it.isNotEmpty() }?.let { fingerprint(call) ?: return }
        val only = call.getString("only")?.takeIf { it == "starred" || it == "pinned" }
        val query = call.getString("query").orEmpty()
        if (only == null && query.trim().length !in 2..100) return call.reject("Escribe al menos 2 letras para buscar.", "SEARCH_SHORT")
        files.execute {
            try {
                call.resolve(JSObject().put("results", JSArray().apply {
                    library.search(query, peer, only).forEach {
                        put(JSObject().put("fingerprint", it.peer).put("alias", it.alias).put("id", it.id)
                            .put("body", it.body).put("outgoing", it.outgoing).put("time", it.time))
                    }
                }))
            } catch (_: Exception) {
                call.reject("No se pudo buscar en los mensajes.", "CHAT_STORE")
            }
        }
    }

    @PluginMethod
    fun listMedia(call: PluginCall) {
        val pin = fingerprint(call) ?: return
        database(call) {
            JSObject().put("messages", JSArray().apply { store.mediaMessages(pin).forEach { put(message(it)) } })
        }
    }

    @PluginMethod
    fun listMessages(call: PluginCall) {
        val pin = fingerprint(call) ?: return
        database(call) {
            val courier = courierContext(pin)
            WeshMessageNotifier.clear(context, pin)
            content.expire()
            val reactions = content.reactions(pin)
            val deletes = content.deleteStates(pin)
            val flags = library.flags(pin)
            val now = System.currentTimeMillis()
            JSObject().put("messages", JSArray().apply {
                store.messages(pin).forEach { entry ->
                    put(message(entry, courier).apply {
                        reactions[entry.id]?.let { mine -> put("reactions", JSObject().apply { mine.forEach { (who, emoji) -> put(who, emoji) } }) }
                        deletes[entry.id]?.let { put("deleteState", it.name.lowercase()) }
                        put("canEdit", ContentRules.canEdit(entry.outgoing, entry.time, now, entry.deleted, entry.media != null))
                        flags[entry.id]?.let { (pinned, starred) ->
                            if (pinned != null) put("pinned", true)
                            if (starred != null) put("starred", true)
                        }
                    })
                }
            }).put("timer", content.timer(pin)).put("typing", WeshTyping.active(pin))
        }
    }

    /** Temporary messages: 0 (off), 86400, 604800 or 7776000 seconds. Both phones get the new timer. */
    @PluginMethod
    fun setChatTimer(call: PluginCall) {
        val pin = fingerprint(call) ?: return
        database(call) {
            val seconds = call.getInt("seconds")?.toLong() ?: throw IllegalArgumentException("seconds")
            require(seconds in ContentRules.TIMERS)
            content.setTimer(pin, seconds)
            WeshNexus.engine?.flush()
            engine.flush()
            JSObject().put("timer", seconds)
        }
    }

    /** Tells the other phone "escribiendo…" while a session with it is open. Nothing is stored. */
    @PluginMethod
    fun setTyping(call: PluginCall) {
        val pin = fingerprint(call) ?: return
        val active = call.getBoolean("active", false) == true
        val sent = listOfNotNull(WeshNexus.appEngine, WeshNexus.serviceEngine).distinct().count { it.typing(pin, active) } > 0
        call.resolve(JSObject().put("sent", sent))
    }

    @PluginMethod
    fun sendMessage(call: PluginCall) {
        val pin = fingerprint(call) ?: return
        database(call) {
            val body = call.getString("body")?.trim().orEmpty()
            require(body.isNotBlank() && body.toByteArray(Charsets.UTF_8).size <= 4096)
            val replyTo = call.getString("replyTo")?.takeIf { it.isNotEmpty() }
            // Scheduled: from a minute ahead to 30 days ahead; it leaves on its own at that time.
            // Capacitor's getDouble drops whole numbers this large, so read the JSON number itself.
            val sendAt = (call.data.opt("sendAt") as? Number)?.toLong()?.also {
                val now = System.currentTimeMillis()
                require(it in now + 50_000..now + 30L * 24 * 60 * 60 * 1000) { "Elige una hora entre un minuto y 30 días desde ahora." }
            }
            val queued = store.queue(pin, body, replyTo, sendAt)
            engine.flush()
            WeshContinuousService.flush()
            message(queued)
        }
    }

    /** Takes back a scheduled message before it leaves this phone. */
    @PluginMethod
    fun cancelScheduled(call: PluginCall) {
        val pin = fingerprint(call) ?: return
        database(call) {
            val id = call.getString("id").orEmpty()
            val cancelled = store.cancelScheduled(pin, id)
            if (cancelled) changed(pin)
            JSObject().put("cancelled", cancelled)
        }
    }

    /** WESH Content 1: sets this person's reaction on a message, or removes it with an empty one. */
    @PluginMethod
    fun reactToMessage(call: PluginCall) = contentAction(call) { pin, id ->
        content.react(pin, id, call.getString("emoji").orEmpty())
    }

    @PluginMethod
    fun editMessage(call: PluginCall) = contentAction(call) { pin, id ->
        content.edit(pin, id, call.getString("body")?.trim().orEmpty())
    }

    /** With forEveryone, asks the other phone to delete the person's own message too; otherwise only here. */
    @PluginMethod
    fun deleteMessage(call: PluginCall) = contentAction(call) { pin, id ->
        if (call.getBoolean("forEveryone", false) == true) content.requestDelete(pin, id) else content.hide(pin, id)
    }

    private fun contentAction(call: PluginCall, block: (String, String) -> Unit) {
        val pin = fingerprint(call) ?: return
        val id = call.getString("messageId").orEmpty()
        try {
            block(pin, id)
        } catch (error: IllegalStateException) {
            return call.reject(error.message ?: "No se pudo cambiar el mensaje.", "CONTENT_REFUSED")
        } catch (_: Exception) {
            return call.reject("No se pudo cambiar el mensaje.", "CHAT_STORE")
        }
        engine.flush()
        WeshContinuousService.flush()
        changed(pin)
        call.resolve(JSObject().put("ok", true))
    }

    /** WESH Groups 1: groups this phone belongs to (or left), newest first. */
    @PluginMethod
    fun listGroups(call: PluginCall) = database(call) {
        val self = engine.localIdentity().first
        val aliases = store.contacts().associate { it.fingerprint to it.alias }
        JSObject().put("groups", JSArray().apply {
            val now = System.currentTimeMillis()
            // Zones keep their chat here too; the list marks them so Chats can leave them to the Zones screen.
            (groups.groups() + groups.groups(zones = true)).forEach { summary ->
                put(groupJson(summary.state, self, aliases).put("active", summary.active).put("lastTime", summary.lastTime)
                    .put("muted", summary.mutedUntil?.let { it == 0L || it > now } == true)
                    .put("serveCopies", groups.servesCopies(summary.state.id)))
            }
        })
    }

    @PluginMethod
    fun createGroup(call: PluginCall) = database(call) {
        val members = memberList(call) ?: error("members")
        val state = groups.create(call.getString("name").orEmpty(), members, call.getBoolean("channel", false) == true)
        engine.flush()
        WeshContinuousService.flush()
        groupJson(state, state.admin, store.contacts().associate { it.fingerprint to it.alias }).put("active", true)
    }

    /** Admin only: rename the group or change who is in it. */
    @PluginMethod
    fun changeGroup(call: PluginCall) = database(call) {
        val state = groups.change(groupId(call), call.getString("name"), memberList(call))
        engine.flush()
        WeshContinuousService.flush()
        groupJson(state, state.admin, store.contacts().associate { it.fingerprint to it.alias }).put("active", true)
    }

    @PluginMethod
    fun forgetGroup(call: PluginCall) = database(call) {
        groups.forget(groupId(call))
        // Group files nobody refers to any more leave the phone too.
        swarm.sweep()
        JSObject()
    }

    @PluginMethod
    fun listGroupMessages(call: PluginCall) = database(call) {
        val aliases = store.contacts().associate { it.fingerprint to it.alias }
        WeshMessageNotifier.clear(context, groupId(call))
        JSObject().put("messages", JSArray().apply {
            groups.messages(groupId(call)).forEach { put(groupMessage(it, aliases)) }
        })
    }

    @PluginMethod
    fun sendGroupMessage(call: PluginCall) = database(call) {
        val body = call.getString("body")?.trim().orEmpty()
        val sent = groups.send(groupId(call), body)
        engine.flush()
        WeshContinuousService.flush()
        groupMessage(sent.message, emptyMap()).put("unreachable", JSArray(sent.unreachable))
    }

    /** Mutes a group or channel on this phone for 8 hours, a week or until undone. */
    @PluginMethod
    fun setGroupMuted(call: PluginCall) = database(call) {
        val now = System.currentTimeMillis()
        groups.setMuted(groupId(call), when (call.getString("muted")) {
            "off" -> null
            "8h" -> now + 8 * 3_600_000L
            "week" -> now + 7 * 86_400_000L
            "always" -> 0L
            else -> throw IllegalArgumentException("muted")
        })
        JSObject().put("ok", true)
    }

    private fun groupId(call: PluginCall): String =
        call.getString("group")?.trim().orEmpty().also { require(it.length == 36) }

    private fun memberList(call: PluginCall): Set<String>? {
        val array = call.getArray("members") ?: return null
        return (0 until array.length()).map { array.getString(it).trim().lowercase(Locale.ROOT) }
            .also { list -> require(list.all(fingerprintPattern::matches)) }.toSet()
    }

    private fun groupJson(state: com.wesh.app.nexus.GroupState, self: String, aliases: Map<String, String>) =
        JSObject().put("id", state.id).put("name", state.name).put("version", state.version)
            .put("channel", state.channel).put("zone", state.zone).put("canPost", com.wesh.app.nexus.GroupRules.canPost(state, self))
            .put("admin", state.admin == self).put("adminAlias", aliases[state.admin])
            .put("members", JSArray().apply {
                state.members.sorted().forEach { member ->
                    put(JSObject().put("fingerprint", member).put("alias", aliases[member])
                        .put("self", member == self).put("contact", member in aliases))
                }
            })

    private fun groupMessage(entry: GroupChatMessage, aliases: Map<String, String>) = JSObject()
        .put("id", entry.id).put("body", entry.body).put("outgoing", entry.outgoing).put("time", entry.time)
        .put("sender", entry.sender).put("senderAlias", aliases[entry.sender])
        .put("delivered", entry.delivered).put("recipients", entry.recipients)
        .apply {
            entry.file?.let { file ->
                put("file", JSObject().put("root", file.root).put("mime", file.mime).put("size", file.size)
                    .put("state", file.state).put("received", file.received).put("chunks", file.chunks))
            }
        }

    /** WESH Air 1: picks a file and posts it in a group. Members pull it from whoever holds it. */
    @PluginMethod
    fun sendGroupFile(call: PluginCall) {
        runCatching { groupId(call) }.onFailure { return call.reject("Selecciona un grupo.") }
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
        picking = true
        startActivityForResult(call, intent, "groupFilePicked")
    }

    @ActivityCallback
    fun groupFilePicked(call: PluginCall, result: ActivityResult) {
        picking = false
        val group = runCatching { groupId(call) }.getOrNull() ?: return call.reject("Selecciona un grupo.")
        val uri = result.data?.data
        if (result.resultCode != Activity.RESULT_OK || uri == null) return call.resolve(JSObject().put("sent", false))
        files.execute {
            try {
                val info = describe(uri)
                if (info.size != null && info.size > com.wesh.app.nexus.SwarmLimits.MAX_SIZE) {
                    return@execute call.reject("El archivo supera 25 MB.", "FILE_TOO_LARGE")
                }
                val sent = context.contentResolver.openInputStream(uri)!!.use { swarm.share(group, info.mime, info.name, it) }
                engine.flush()
                WeshContinuousService.flush()
                call.resolve(JSObject().put("sent", true).put("unreachable", JSArray(sent.unreachable))
                    .put("message", groupMessage(groups.messages(group).first { it.id == sent.message.id }, emptyMap())))
            } catch (error: IllegalArgumentException) {
                call.reject(error.message ?: "No se pudo adjuntar el archivo.", "FILE_REJECTED")
            } catch (error: IllegalStateException) {
                call.reject(error.message ?: "No se pudo adjuntar el archivo.", "FILE_REJECTED")
            } catch (error: Exception) {
                android.util.Log.w("WeshChat", "group file failed: ${error.javaClass.simpleName}")
                call.reject("No se pudo adjuntar el archivo.", "FILE_FAILED")
            }
        }
    }

    /** Pauses or resumes a group file download. What arrived stays. */
    @PluginMethod
    fun pauseGroupFile(call: PluginCall) {
        try {
            val changed = swarm.pause(call.getString("root").orEmpty(), call.getBoolean("paused", true) == true)
            if (changed) { engine.flush(); WeshContinuousService.flush() }
            call.resolve(JSObject().put("changed", changed))
        } catch (error: IllegalStateException) {
            call.reject(error.message ?: "No se pudo reanudar.", "NO_SPACE")
        } catch (_: Exception) {
            call.reject("No se pudo completar la operación con los archivos del grupo.", "CHAT_STORE")
        }
    }

    /** Frees the space a group file takes here. It can be downloaded again from a member who keeps a copy. */
    @PluginMethod
    fun releaseGroupFile(call: PluginCall) = database(call) {
        JSObject().put("released", swarm.release(call.getString("root").orEmpty()))
    }

    /** Network Memory: whether this phone passes its copies of a group's files to other members. */
    @PluginMethod
    fun setServeCopies(call: PluginCall) = database(call) {
        groups.setServeCopies(groupId(call), call.getBoolean("serve", true) == true)
        JSObject().put("ok", true)
    }

    /** Decrypts a complete group file into the cache and offers it to another app. */
    @PluginMethod
    fun openGroupFile(call: PluginCall) {
        val group = runCatching { groupId(call) }.getOrNull() ?: return call.reject("Selecciona un grupo.")
        val id = call.getString("messageId") ?: return call.reject("Falta el mensaje.")
        files.execute {
            try {
                val folder = File(File(context.cacheDir, "exports"), java.util.UUID.randomUUID().toString()).apply { mkdirs() }
                val target = File(folder, "archivo")
                val (mime, name) = swarm.export(group, id, target) ?: return@execute call.reject("El archivo todavía no está completo.")
                val named = File(folder, name).also { target.renameTo(it) }
                val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", named)
                val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                activity.runOnUiThread {
                    runCatching { activity.startActivity(Intent.createChooser(intent, name)) }
                        .onSuccess { call.resolve() }.onFailure { call.reject("Ninguna app puede abrir este archivo.") }
                }
            } catch (_: Exception) {
                call.reject("No se pudo abrir el archivo.")
            }
        }
    }

    /** Opens Android's file picker; the chosen file is sealed and queued for the contact. */
    @PluginMethod
    fun sendFile(call: PluginCall) {
        fingerprint(call) ?: return
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
        when {
            call.getBoolean("once", false) == true -> intent.setType("image/*")
            call.getBoolean("multiple", false) == true -> intent.setType("*/*")
                .putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("image/*", "video/*"))
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            else -> intent.setType("*/*")
        }
        picking = true
        startActivityForResult(call, intent, "filePicked")
    }

    @ActivityCallback
    fun filePicked(call: PluginCall, result: ActivityResult) {
        picking = false
        val peer = fingerprint(call) ?: return
        val data = result.data
        val uris = buildList {
            data?.clipData?.let { clip -> for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let(::add) }
            if (isEmpty()) data?.data?.let(::add)
        }.take(MAX_ALBUM)
        if (result.resultCode != Activity.RESULT_OK || uris.isEmpty()) {
            call.resolve(JSObject().put("sent", false))
            return
        }
        val compress = call.getBoolean("compress", false) == true
        when {
            call.getBoolean("once", false) == true -> files.execute { queueOncePhoto(call, peer, uris.first()) }
            uris.size > 1 -> files.execute { queueAlbum(call, peer, uris, compress) }
            else -> files.execute { queueUri(call, peer, uris.first(), compress) }
        }
    }

    /** Several photos and videos at once, as an album. Each one travels and is confirmed on its own. */
    private fun queueAlbum(call: PluginCall, peer: String, uris: List<Uri>, compress: Boolean) {
        val queued = JSArray()
        var failed = 0
        for (uri in uris) {
            runCatching { queueOne(peer, uri, compress) }.onSuccess { queued.put(message(it)) }.onFailure {
                failed++
                android.util.Log.w("WeshChat", "album item failed: ${it.javaClass.simpleName}")
            }
        }
        if (queued.length() > 0) { engine.flush(); WeshContinuousService.flush(); changed(peer) }
        if (queued.length() == 0) return call.reject("No se pudo adjuntar ninguna foto.", "FILE_FAILED")
        call.resolve(JSObject().put("sent", true).put("count", queued.length()).put("failed", failed).put("messages", queued))
    }

    /** A photo for one view: re-encoded as a JPEG without its metadata, then queued. */
    private fun queueOncePhoto(call: PluginCall, peer: String, uri: Uri) {
        val staging = File(File(context.cacheDir, "staging").apply { mkdirs() }, java.util.UUID.randomUUID().toString())
        try {
            context.contentResolver.openInputStream(uri)!!.use { input -> staging.outputStream().use { input.copyTo(it) } }
            val jpeg = ImagePreview.jpeg(staging, 1600, 85) ?: return call.reject("Esa imagen no se pudo leer.", "FILE_REJECTED")
            val queued = media.queue(peer, com.wesh.app.nexus.MediaLimits.ONCE_IMAGE_MIME, "Foto de una vista.jpg", jpeg.inputStream())
            engine.flush()
            WeshContinuousService.flush()
            changed(peer)
            call.resolve(JSObject().put("sent", true).put("message", message(queued)))
        } catch (error: Exception) {
            android.util.Log.w("WeshChat", "once photo failed: ${error.javaClass.simpleName}")
            call.reject("No se pudo adjuntar la foto.", "FILE_FAILED")
        } finally {
            staging.delete()
        }
    }

    /**
     * Reads [uri] and queues it. With [compress], a photo is re-encoded as a JPEG up to 2048 px (which
     * also drops its location and other metadata) when that makes it smaller.
     */
    private fun queueOne(peer: String, uri: Uri, compress: Boolean): ChatMessage {
        val info = describe(uri)
        require(info.size == null || info.size <= com.wesh.app.nexus.MediaLimits.MAX_SIZE) { "El archivo supera 25 MB." }
        if (compress && info.mime.startsWith("image/") && info.mime != "image/gif") {
            val staging = File(File(context.cacheDir, "staging").apply { mkdirs() }, java.util.UUID.randomUUID().toString())
            try {
                context.contentResolver.openInputStream(uri)!!.use { input -> staging.outputStream().use { input.copyTo(it) } }
                val smaller = ImagePreview.jpeg(staging, 2048, 82)?.takeIf { it.size < staging.length() }
                if (smaller != null) {
                    val name = info.name.substringBeforeLast('.').ifBlank { "foto" }.take(115) + ".jpg"
                    return media.queue(peer, "image/jpeg", name, smaller.inputStream())
                }
            } finally {
                staging.delete()
            }
        }
        return context.contentResolver.openInputStream(uri)!!.use { media.queue(peer, info.mime, info.name, it) }
    }

    /** Reads [uri] in a stream (never whole into memory), seals it and queues it for [peer]. */
    private fun queueUri(call: PluginCall, peer: String, uri: Uri, compress: Boolean = false): Boolean {
        try {
            val info = describe(uri)
            if (info.size != null && info.size > com.wesh.app.nexus.MediaLimits.MAX_SIZE) {
                call.reject("El archivo supera 25 MB.", "FILE_TOO_LARGE")
                return false
            }
            val queued = queueOne(peer, uri, compress)
            engine.flush()
            WeshContinuousService.flush()
            changed(peer)
            call.resolve(JSObject().put("sent", true).put("message", message(queued)))
            return true
        } catch (error: IllegalArgumentException) {
            call.reject(error.message ?: "No se pudo adjuntar el archivo.", "FILE_REJECTED")
        } catch (error: Exception) {
            // Class only: the message can carry the file name or URI.
            android.util.Log.w("WeshChat", "file failed: ${error.javaClass.simpleName}")
            call.reject("No se pudo adjuntar el archivo.", "FILE_FAILED")
        }
        return false
    }

    private data class SharedFile(val name: String, val mime: String, val size: Long?)

    private fun describe(uri: Uri): SharedFile {
        val resolver = context.contentResolver
        val mime = resolver.getType(uri)?.lowercase(Locale.ROOT)
            ?.takeIf { com.wesh.app.nexus.MediaLimits.MIME.matches(it) } ?: "application/octet-stream"
        val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst() && !it.isNull(0)) it.getString(0) else null
        }.orEmpty().filterNot { it.isISOControl() || it == '/' || it == '\\' }.take(120).ifBlank { "archivo" }
        val size = resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use {
            if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null
        }
        return SharedFile(name, mime, size)
    }

    // Voice notes: the microphone is asked for only when the person first records, and recording
    // stops and is thrown away whenever the app leaves the screen.
    private val voice by lazy { WeshVoiceNote(context.applicationContext) }

    @PluginMethod
    fun startVoice(call: PluginCall) {
        fingerprint(call) ?: return
        if (getPermissionState("microphone") == PermissionState.GRANTED) beginVoice(call)
        else requestPermissionForAlias("microphone", call, "onMicrophonePermission")
    }

    @PermissionCallback
    private fun onMicrophonePermission(call: PluginCall) {
        if (getPermissionState("microphone") == PermissionState.GRANTED) beginVoice(call)
        else call.reject("WESH necesita el micrófono para grabar notas de voz.", "PERMISSION_DENIED")
    }

    private fun beginVoice(call: PluginCall) {
        val peer = fingerprint(call) ?: return
        try {
            check(store.contacts().any { it.fingerprint == peer && !it.blocked })
            voice.start(peer)
            call.resolve(JSObject().put("recording", true).put("maxMs", WeshVoiceNote.MAX_MS))
        } catch (_: Exception) {
            call.reject("No se pudo empezar a grabar.", "VOICE_FAILED")
        }
    }

    /** Stops recording; sends the note if asked and it lasted long enough, otherwise discards it. */
    @PluginMethod
    fun stopVoice(call: PluginCall) {
        val send = call.getBoolean("send", false) == true
        val once = call.getBoolean("once", false) == true
        val result = voice.stop() ?: return call.resolve(JSObject().put("sent", false))
        val (recording, length) = result
        if (!send) {
            recording.file.delete()
            return call.resolve(JSObject().put("sent", false))
        }
        files.execute {
            try {
                val name = "Nota de voz ${length / 60_000}:${"%02d".format((length / 1000) % 60)}.m4a"
                val queued = recording.file.inputStream().use { media.queue(recording.peer,
                    if (once) com.wesh.app.nexus.MediaLimits.ONCE_MIME else WeshVoiceNote.MIME, name, it) }
                engine.flush()
                WeshContinuousService.flush()
                changed(recording.peer)
                call.resolve(JSObject().put("sent", true).put("message", message(queued)))
            } catch (_: Exception) {
                call.reject("No se pudo enviar la nota de voz.", "VOICE_FAILED")
            } finally {
                recording.file.delete()
            }
        }
    }

    // WESH Live 1: voice calls with a contact over the open Wi-Fi session.
    @Volatile private var askingForCall = false

    private fun callJson(state: com.wesh.app.nexus.CallState, muted: Boolean) = JSObject()
        .put("phase", state.phase.name.lowercase()).put("reason", state.reason).put("muted", muted)
        .apply {
            state.peer?.let { peer -> put("fingerprint", peer); store.contacts().firstOrNull { it.fingerprint == peer }?.let { put("alias", it.alias) } }
            if (state.phase == com.wesh.app.nexus.CallPhase.ACTIVE) {
                put("activeForMs", android.os.SystemClock.elapsedRealtime() - state.since)
                put("codec", WeshCall.codec()).put("bluetooth", WeshCall.overBluetooth())
                val video = WeshCall.video()
                put("video", JSObject().put("possible", video.possible).put("mine", video.mine)
                    .put("theirs", video.theirs).put("front", video.front))
                WeshCall.lastCameraProblem?.let { put("cameraProblem", it); WeshCall.lastCameraProblem = null }
            }
        }

    @PluginMethod
    fun callState(call: PluginCall) {
        val pin = call.getString("fingerprint")
        call.resolve(callJson(WeshCall.state(), WeshCall.muted()).apply { if (pin != null) put("canCall", WeshCall.canCall(pin)) })
    }

    @PluginMethod
    fun startCall(call: PluginCall) {
        fingerprint(call) ?: return
        if (getPermissionState("microphone") == PermissionState.GRANTED) placeCall(call)
        else { askingForCall = true; requestPermissionForAlias("microphone", call, "onCallPermission") }
    }

    @PluginMethod
    fun acceptCall(call: PluginCall) {
        if (getPermissionState("microphone") == PermissionState.GRANTED) answerCall(call)
        else { askingForCall = true; requestPermissionForAlias("microphone", call, "onAnswerPermission") }
    }

    @PermissionCallback
    private fun onCallPermission(call: PluginCall) {
        askingForCall = false
        if (getPermissionState("microphone") != PermissionState.GRANTED)
            return call.reject("WESH necesita el micrófono para las llamadas.", "PERMISSION_DENIED")
        placeCall(call)
    }

    @PermissionCallback
    private fun onAnswerPermission(call: PluginCall) {
        askingForCall = false
        if (getPermissionState("microphone") != PermissionState.GRANTED) {
            WeshCall.hangup("No se aceptó porque WESH no tiene permiso del micrófono.")
            return call.reject("WESH necesita el micrófono para las llamadas.", "PERMISSION_DENIED")
        }
        answerCall(call)
    }

    private fun placeCall(call: PluginCall) {
        val peer = fingerprint(call) ?: return
        if (store.contacts().none { it.fingerprint == peer && !it.blocked }) return call.reject("Contacto no disponible.", "CALL_FAILED")
        WeshCall.call(context, peer)?.let { return call.reject(it, "CALL_FAILED") }
        call.resolve(callJson(WeshCall.state(), WeshCall.muted()))
    }

    private fun answerCall(call: PluginCall) {
        WeshCall.accept(context)?.let { return call.reject(it, "CALL_FAILED") }
        call.resolve(callJson(WeshCall.state(), WeshCall.muted()))
    }

    @PluginMethod
    fun endCall(call: PluginCall) {
        WeshCall.hangup()
        call.resolve(callJson(WeshCall.state(), WeshCall.muted()))
    }

    /** Turns this phone's camera on or off in the active call; [front] picks the camera. */
    @PluginMethod
    fun setCallVideo(call: PluginCall) {
        val on = call.getBoolean("on") ?: return call.reject("Indica si enciendes la cámara.")
        if (on && getPermissionState("camera") != PermissionState.GRANTED) {
            askingForCall = true
            return requestPermissionForAlias("camera", call, "onCameraPermission")
        }
        switchCamera(call)
    }

    @PermissionCallback
    private fun onCameraPermission(call: PluginCall) {
        askingForCall = false
        if (getPermissionState("camera") != PermissionState.GRANTED)
            return call.reject("WESH necesita la cámara para la videollamada.", "PERMISSION_DENIED")
        switchCamera(call)
    }

    private fun switchCamera(call: PluginCall) {
        val on = call.getBoolean("on") == true
        val front = call.getBoolean("front") ?: WeshCall.video().front
        WeshCall.setCamera(context, on, front)?.let { return call.reject(it, "VIDEO_FAILED") }
        call.resolve(callJson(WeshCall.state(), WeshCall.muted()))
    }

    @PluginMethod
    fun muteCall(call: PluginCall) {
        WeshCall.setMuted(call.getBoolean("muted", false) == true)
        call.resolve(callJson(WeshCall.state(), WeshCall.muted()))
    }

    override fun handleOnPause() {
        voice.discard()
        audio.pause()
        // The camera is only lent while WESH is on screen; the call itself goes on (unless asking a permission).
        if (!askingForCall) WeshCall.pauseCamera()
        // A call placed or answered with WESH on screen goes on in the background under its own service.
        // One still ringing goes on ringing as a notice; without notices it ends as before.
        val ringing = WeshCall.state().let { it.phase == com.wesh.app.nexus.CallPhase.RINGING && it.peer != null }
        val keep = WeshCallService.running ||
            (ringing && WeshCallNotices.ring(context, store.contacts().firstOrNull { it.fingerprint == WeshCall.state().peer }?.alias.orEmpty()))
        if (!askingForCall && !keep) WeshCall.hangup("La llamada terminó al salir de WESH.")
        WeshMessageNotifier.foreground = false
        super.handleOnPause()
    }

    // Chats 2.0 notices: asked for only when the person turns them on from Chats.
    @PluginMethod
    fun notificationState(call: PluginCall) {
        call.resolve(JSObject().put("state", when {
            WeshMessageNotifier.allowed(context) -> "granted"
            else -> getPermissionState("notifications")?.toString()?.lowercase() ?: "prompt"
        }))
    }

    @PluginMethod
    fun enableNotifications(call: PluginCall) {
        if (WeshMessageNotifier.allowed(context)) return call.resolve(JSObject().put("state", "granted"))
        requestPermissionForAlias("notifications", call, "onNotificationPermission")
    }

    @PermissionCallback
    private fun onNotificationPermission(call: PluginCall) {
        call.resolve(JSObject().put("state", if (WeshMessageNotifier.allowed(context)) "granted" else "denied"))
    }

    /** A chat opened from a message notice, waiting for the web view to show it. */
    @Volatile private var openedChat: String? = null
    @Volatile private var openedGroup: String? = null
    private val groupPattern = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

    @PluginMethod
    fun pendingChat(call: PluginCall) {
        val peer = openedChat
        val group = openedGroup
        openedChat = null
        openedGroup = null
        call.resolve(JSObject().apply { peer?.let { put("fingerprint", it) }; group?.let { put("group", it) } })
    }

    private fun receiveChat(intent: Intent?) {
        intent?.getStringExtra(WeshMessageNotifier.EXTRA_GROUP)?.takeIf { groupPattern.matches(it) }?.let { group ->
            intent.removeExtra(WeshMessageNotifier.EXTRA_GROUP)
            openedGroup = group
            notifyListeners("chatOpened", JSObject().put("group", group), true)
            return
        }
        val peer = intent?.getStringExtra(WeshMessageNotifier.EXTRA_CHAT)?.takeIf { fingerprintPattern.matches(it) } ?: return
        intent.removeExtra(WeshMessageNotifier.EXTRA_CHAT)
        openedChat = peer
        notifyListeners("chatOpened", JSObject().put("fingerprint", peer), true)
    }

    // WESH Drop: a file handed over from Android's Share menu waits here until the person picks a contact.
    @Volatile private var shared: Uri? = null

    override fun handleOnNewIntent(intent: Intent) {
        super.handleOnNewIntent(intent)
        receiveShare(intent)
        receiveChat(intent)
        receiveCall(intent)
    }

    private fun receiveShare(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND) return
        @Suppress("DEPRECATION")
        val uri = (if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            else intent.getParcelableExtra(Intent.EXTRA_STREAM)) ?: return
        // Only content the sharing app granted us; never a file path inside WESH itself.
        if (uri.scheme != "content" || uri.authority == "${context.packageName}.fileprovider") return
        shared = uri
        intent.action = Intent.ACTION_MAIN
        files.execute {
            runCatching { describe(uri) }.getOrNull()?.let {
                notifyListeners("shareReceived", shareJson(it), true)
            }
        }
    }

    private fun shareJson(info: SharedFile) = JSObject().put("name", info.name).put("mime", info.mime)
        .put("size", info.size).put("tooLarge", (info.size ?: 0) > com.wesh.app.nexus.MediaLimits.MAX_SIZE)

    /** The file waiting from the Share menu, if any. */
    @PluginMethod
    fun pendingShare(call: PluginCall) {
        val uri = shared ?: return call.resolve(JSObject().put("pending", false))
        files.execute {
            val info = runCatching { describe(uri) }.getOrNull()
            if (info == null) { shared = null; call.resolve(JSObject().put("pending", false)) }
            else call.resolve(shareJson(info).put("pending", true))
        }
    }

    @PluginMethod
    fun sendShared(call: PluginCall) {
        val peer = fingerprint(call) ?: return
        val uri = shared ?: return call.reject("Ya no hay un archivo para enviar.", "NO_SHARE")
        files.execute { if (queueUri(call, peer, uri)) shared = null }
    }

    @PluginMethod
    fun clearShare(call: PluginCall) {
        shared = null
        call.resolve()
    }

    /** WESH Drop: stops a file in either direction and frees its space. */
    @PluginMethod
    fun cancelFile(call: PluginCall) {
        val peer = fingerprint(call) ?: return
        val id = call.getString("messageId") ?: return call.reject("Falta el mensaje.")
        database(call) {
            val changed = media.cancel(peer, id)
            if (changed) { engine.flush(); WeshContinuousService.flush(); changed(peer) }
            JSObject().put("cancelled", changed)
        }
    }

    /** WESH Drop: pauses or resumes an incoming file; what arrived is kept. */
    @PluginMethod
    fun pauseFile(call: PluginCall) {
        val peer = fingerprint(call) ?: return
        val id = call.getString("messageId") ?: return call.reject("Falta el mensaje.")
        database(call) {
            val changed = media.pause(peer, id, call.getBoolean("paused", true) == true)
            if (changed) { engine.flush(); WeshContinuousService.flush(); changed(peer) }
            JSObject().put("changed", changed)
        }
    }

    /** Decrypts a received (or sent) file into the app cache and offers it to another app. */
    @PluginMethod
    fun openFile(call: PluginCall) {
        val peer = fingerprint(call) ?: return
        val id = call.getString("messageId") ?: return call.reject("Falta el mensaje.")
        files.execute {
            try {
                val folder = File(File(context.cacheDir, "exports"), java.util.UUID.randomUUID().toString()).apply { mkdirs() }
                val target = File(folder, "archivo")
                val (mime, name) = media.export(peer, id, target)
                    ?: return@execute call.reject("El archivo no está completo o ya no está en este teléfono.")
                if (com.wesh.app.nexus.MediaLimits.once(mime)) {
                    folder.deleteRecursively()
                    return@execute call.reject("Lo que se envía para una sola vez solo se abre dentro de WESH.", "ONCE_ONLY")
                }
                val named = File(folder, name).also { target.renameTo(it) }
                val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", named)
                val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                activity.runOnUiThread {
                    runCatching { activity.startActivity(Intent.createChooser(intent, name)) }
                        .onSuccess { call.resolve() }.onFailure { call.reject("Ninguna app puede abrir este archivo.") }
                }
            } catch (_: Exception) {
                call.reject("No se pudo abrir el archivo.")
            }
        }
    }

    /**
     * A received or sent photo, as a JPEG to show inside the chat: small for the message, larger for
     * the full-screen viewer. Decrypted only in the cache, and deleted before answering.
     */
    @PluginMethod
    fun previewImage(call: PluginCall) {
        val peer = fingerprint(call) ?: return
        val id = call.getString("messageId") ?: return call.reject("Falta el mensaje.")
        val edge = if (call.getBoolean("full", false) == true) 1600 else 480
        files.execute {
            val source = File(File(context.cacheDir, "previews").apply { mkdirs() }, java.util.UUID.randomUUID().toString())
            try {
                val full = call.getBoolean("full", false) == true
                val (mime, _) = media.export(peer, id, source)
                    ?: return@execute call.reject("La imagen ya no está en este teléfono o no está completa.", "NOT_READY")
                val once = com.wesh.app.nexus.MediaLimits.once(mime)
                // A photo for one view has no small preview: it only shows full screen, once.
                if (once && !full) return@execute call.reject("Esta foto se ve una sola vez.", "ONCE_ONLY")
                val answer = JSObject()
                val jpeg = when {
                    mime.startsWith("video/") -> ImagePreview.videoFrame(source, edge)?.let { (frame, length) ->
                        answer.put("duration", length); frame }
                    mime.startsWith("image/") -> ImagePreview.jpeg(source, edge)
                    else -> return@execute call.reject("No es una foto ni un video.", "NOT_IMAGE")
                } ?: return@execute call.reject("No se pudo mostrar la imagen.", "PREVIEW_FAILED")
                if (once) spend(peer, id)
                call.resolve(answer.put("url", "data:image/jpeg;base64," +
                    android.util.Base64.encodeToString(jpeg, android.util.Base64.NO_WRAP)))
            } catch (error: Exception) {
                android.util.Log.w("WeshChat", "preview failed: ${error.javaClass.simpleName}")
                call.reject("No se pudo mostrar la imagen.", "PREVIEW_FAILED")
            } finally {
                source.delete()
            }
        }
    }

    // Audio and voice notes play inside the chat. A received once-only note is marked as played and
    // its sealed copy deleted as soon as it starts: only the copy that is playing remains.
    private val audio by lazy {
        WeshAudioPlayer { status ->
            notifyListeners("audioChanged", JSObject().put("messageId", status.messageId).put("playing", status.playing)
                .put("position", status.positionMs).put("duration", status.durationMs).put("ended", status.ended)
                .put("once", status.once).put("speed", status.speed.toDouble()))
        }
    }
    private val main = android.os.Handler(android.os.Looper.getMainLooper())

    @PluginMethod
    fun playAudio(call: PluginCall) {
        val peer = fingerprint(call) ?: return
        val id = call.getString("messageId") ?: return call.reject("Falta el mensaje.")
        files.execute {
            val source = File(File(context.cacheDir, "playing").apply { mkdirs() }, java.util.UUID.randomUUID().toString())
            try {
                val (mime, _) = media.export(peer, id, source) ?: run {
                    source.delete()
                    return@execute call.reject("Este audio no está completo o ya se escuchó.", "NOT_READY")
                }
                if (!mime.startsWith("audio/")) {
                    source.delete()
                    return@execute call.reject("No es un audio.", "NOT_AUDIO")
                }
                val once = mime == com.wesh.app.nexus.MediaLimits.ONCE_MIME
                main.post {
                    try {
                        audio.play(id, source, once, (call.getFloat("speed") ?: 1f))
                        call.resolve(JSObject().put("playing", true).put("once", once))
                        if (once) files.execute { spend(peer, id) }
                    } catch (error: Exception) {
                        android.util.Log.w("WeshChat", "audio failed: ${error.javaClass.simpleName}")
                        call.reject("No se pudo reproducir el audio.", "AUDIO_FAILED")
                    }
                }
            } catch (error: Exception) {
                source.delete()
                android.util.Log.w("WeshChat", "audio export failed: ${error.javaClass.simpleName}")
                call.reject("No se pudo reproducir el audio.", "AUDIO_FAILED")
            }
        }
    }

    /** A received once-only file was opened: it is deleted here and its author is told. */
    private fun spend(peer: String, id: String) {
        if (!media.consume(peer, id)) return
        runCatching { content.played(peer, id) }
        engine.flush()
        WeshContinuousService.flush()
        changed(peer)
    }

    /** Blocks screenshots and screen recording while a once-only photo is on screen. */
    @PluginMethod
    fun setSecure(call: PluginCall) {
        val on = call.getBoolean("on", false) == true
        activity.runOnUiThread {
            if (on) activity.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
            else activity.window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
            call.resolve()
        }
    }

    // Videos play in the chat's viewer from a decrypted copy in the cache, deleted when it closes.
    private val videoCopies = java.util.Collections.synchronizedList(ArrayList<File>())

    @PluginMethod
    fun openVideo(call: PluginCall) {
        val peer = fingerprint(call) ?: return
        val id = call.getString("messageId") ?: return call.reject("Falta el mensaje.")
        files.execute {
            val folder = File(context.cacheDir, "playing").apply { mkdirs() }
            val source = File(folder, java.util.UUID.randomUUID().toString())
            try {
                val (mime, _) = media.export(peer, id, source) ?: run {
                    source.delete()
                    return@execute call.reject("El video no está completo.", "NOT_READY")
                }
                if (!mime.startsWith("video/")) {
                    source.delete()
                    return@execute call.reject("No es un video.", "NOT_VIDEO")
                }
                val named = File(folder, source.name + "." + (android.webkit.MimeTypeMap.getSingleton()
                    .getExtensionFromMimeType(mime) ?: "mp4")).also { source.renameTo(it) }
                videoCopies += named
                call.resolve(JSObject().put("path", named.absolutePath).put("mime", mime))
            } catch (error: Exception) {
                source.delete()
                android.util.Log.w("WeshChat", "video failed: ${error.javaClass.simpleName}")
                call.reject("No se pudo abrir el video.", "VIDEO_FAILED")
            }
        }
    }

    @PluginMethod
    fun closeVideo(call: PluginCall) {
        dropVideos()
        call.resolve()
    }

    private fun dropVideos() {
        synchronized(videoCopies) { videoCopies.forEach { it.delete() }; videoCopies.clear() }
    }

    /** Pauses or resumes the audio that is loaded for [messageId]. */
    @PluginMethod
    fun toggleAudio(call: PluginCall) {
        val id = call.getString("messageId").orEmpty()
        main.post { call.resolve(JSObject().put("loaded", audio.toggle(id))) }
    }

    @PluginMethod
    fun seekAudio(call: PluginCall) {
        val id = call.getString("messageId").orEmpty()
        val position = call.getInt("position", 0) ?: 0
        main.post { call.resolve(JSObject().put("loaded", audio.seek(id, position))) }
    }

    @PluginMethod
    fun setAudioSpeed(call: PluginCall) {
        val speed = call.getFloat("speed") ?: 1f
        main.post { audio.setSpeed(speed); call.resolve() }
    }

    /** Loudness outline of a voice note or audio, 48 values from 0 to 100, to draw it in the chat. */
    @PluginMethod
    fun audioWaveform(call: PluginCall) {
        val peer = fingerprint(call) ?: return
        val id = call.getString("messageId") ?: return call.reject("Falta el mensaje.")
        files.execute {
            val source = File(File(context.cacheDir, "waves").apply { mkdirs() }, java.util.UUID.randomUUID().toString())
            try {
                val (mime, _) = media.export(peer, id, source) ?: return@execute call.reject("El audio no está aquí.", "NOT_READY")
                if (!mime.startsWith("audio/")) return@execute call.reject("No es un audio.", "NOT_AUDIO")
                val bars = AudioWaveform.bars(source) ?: return@execute call.reject("No se pudo leer el audio.", "AUDIO_FAILED")
                call.resolve(JSObject().put("bars", JSArray(bars)))
            } catch (error: Exception) {
                android.util.Log.w("WeshChat", "waveform failed: ${error.javaClass.simpleName}")
                call.reject("No se pudo leer el audio.", "AUDIO_FAILED")
            } finally {
                source.delete()
            }
        }
    }

    @PluginMethod
    fun stopAudio(call: PluginCall) {
        main.post { audio.stop(); call.resolve() }
    }

    @PluginMethod
    fun importZone(call: PluginCall) {
        val peer = fingerprint(call) ?: return
        val messageId = call.getString("messageId") ?: return call.reject("Selecciona una copia.")
        database(call) {
            WeshDatabase(context.applicationContext).use { helper ->
                val db = helper.writableDatabase
                db.beginTransaction()
                try {
                    val snapshot = db.rawQuery("""
                        SELECT m.conversation_id, m.body FROM messages m
                        JOIN conversations c ON c.id = m.conversation_id
                        JOIN contacts p ON p.fingerprint = c.peer_fingerprint
                        WHERE p.fingerprint = ? AND m.id = ? AND m.direction = 'incoming'
                          AND p.verified_at_ms IS NOT NULL AND p.blocked_at_ms IS NULL
                    """.trimIndent(), arrayOf(peer, messageId)).use { row ->
                        check(row.moveToFirst())
                        WeshZoneShare.decode(ChatCipher.decrypt(row.getBlob(1), row.getString(0),
                            messageId, "incoming").decodeToString()) ?: error("Invalid snapshot")
                    }
                    val id = WeshZoneShare.importedId(peer, messageId)
                    val inserted = !db.rawQuery("SELECT 1 FROM private_zones WHERE id = ?", arrayOf(id))
                        .use { it.moveToFirst() }
                    if (inserted) {
                        db.insertOrThrow("private_zones", null, ContentValues().apply {
                            put("id", id)
                            put("name", snapshot.name)
                            put("created_at_ms", System.currentTimeMillis())
                            if (snapshot.notes.isNotEmpty()) put("notes", ChatCipher.encrypt(
                                db, snapshot.notes.encodeToByteArray(), "private-zone", id, "notes"))
                        })
                    }
                    db.setTransactionSuccessful()
                    JSObject().put("id", id).put("inserted", inserted)
                } finally {
                    db.endTransaction()
                }
            }
        }
    }

    @PluginMethod
    fun setBlocked(call: PluginCall) {
        val pin = fingerprint(call) ?: return
        val blocked = call.getBoolean("blocked") ?: return call.reject("Indica el estado de bloqueo.")
        database(call) {
            store.setBlocked(pin, blocked)
            synchronized(this) {
                if (blocked && engine.state().peer == pin) engine.stop()
                WeshNexus.serviceEngine?.let { if (blocked && it.state().peer == pin) it.stop() }
                // Blocked contacts leave Always On by themselves; stop the service if nobody is left.
                if (blocked) runCatching { WeshContinuousService.startAlwaysOn(context) }
                if (blocked && !WeshContinuousService.alwaysOnRunning && (WeshContinuous.state.peer == pin ||
                        WeshContinuousService.rememberedPeer(context) == pin)) WeshContinuousService.pause(context)
            }
            JSObject()
        }
    }

    private fun database(call: PluginCall, operation: () -> JSObject) {
        try {
            call.resolve(operation())
        } catch (error: Exception) {
            // Debug builds name the failure in logcat; release builds keep the generic message only.
            if (context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0) android.util.Log.w("WeshChat", "Local store operation failed", error)
            call.reject("No se pudo completar la operación con los mensajes o contactos locales.", "CHAT_STORE")
        }
    }

    private fun fingerprint(call: PluginCall): String? {
        val value = call.getString("fingerprint")?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (fingerprintPattern.matches(value)) return value
        call.reject("Introduce los 64 caracteres hexadecimales de la huella del otro teléfono.", "PEER_PIN")
        return null
    }

    private class CourierContext(val searching: Boolean, val blocked: Boolean, val carriers: (String) -> Int)

    private fun courierContext(pin: String): CourierContext {
        val blocked = store.contacts().any { it.fingerprint == pin && it.blocked }
        val searching = WeshNexus.active || WeshContinuousService.alwaysOnRunning
        // Intermediary copies exist only where HyperMesh is enabled (lab builds today).
        val relay = if (WeshReleasePolicy.experimental(context)) relayStore else null
        return CourierContext(searching, blocked) { id -> relay?.let { runCatching { it.carriers(id) }.getOrDefault(0) } ?: 0 }
    }

    private var relayHandle: WeshRelayStore? = null
    private val relayStore: WeshRelayStore
        get() = relayHandle ?: WeshRelayStore(context.applicationContext).also { relayHandle = it }

    private fun message(entry: ChatMessage, courier: CourierContext? = null) = JSObject().put("id", entry.id)
        .put("body", entry.body).put("outgoing", entry.outgoing)
        .put("delivered", entry.delivered).put("time", entry.time).apply {
            entry.replyTo?.let { put("replyTo", it) }
            entry.scheduledFor?.let { put("scheduledFor", it) }
            if (entry.edited) put("edited", true)
            if (entry.deleted) put("deleted", true)
            entry.media?.let { put("media", JSObject().put("mime", it.mime).put("size", it.size)
                .put("state", it.state).put("received", it.receivedBytes).apply {
                    if (it.played) put("played", true)
                    if (entry.outgoing && it.state == "sending" && !entry.delivered)
                        put("sent", com.wesh.app.nexus.MediaSendProgress.shared.bytes(entry.id, it.size))
                }) }
            if (entry.outgoing && courier != null) put("courier", com.wesh.app.nexus.CourierStatus.of(
                entry.delivered, entry.time, System.currentTimeMillis(),
                if (entry.delivered) 0 else courier.carriers(entry.id), courier.searching,
                courier.blocked || entry.media?.state == "refused" || entry.media?.state == "cancelled").code)
            WeshZoneShare.decode(entry.body)?.let {
                put("zone", JSObject().put("name", it.name).put("includesNotes", it.notes.isNotEmpty()))
            }
            com.wesh.app.nexus.SafeModel.parse(entry.body)?.let { safe ->
                put("safe", JSObject().put("kind", safe.kind.name.lowercase()).put("title", safe.title).put("note", safe.note).apply {
                    safe.location?.let { put("latitude", it.latitude).put("longitude", it.longitude).put("accuracy", it.accuracyM) }
                })
            }
        }

    private fun changed(peer: String) = notifyListeners("chatChanged", JSObject().put("fingerprint", peer))

    override fun handleOnResume() {
        WeshMessageNotifier.foreground = true
        if (Build.VERSION.SDK_INT >= 29 && !WeshContinuousService.alwaysOnRunning)
            runCatching { WeshContinuousService.startAlwaysOn(context) }
        if (!WeshReleasePolicy.experimental(context)) return
        if (Build.VERSION.SDK_INT < 29 || WeshContinuous.enabled || engine.state().status != "idle") return
        val peer = WeshContinuousService.rememberedPeer(context) ?: return
        runCatching {
            if (store.contacts().any { it.fingerprint == peer && !it.blocked })
                WeshContinuousService.start(context, peer)
        }
    }

    override fun handleOnStop() {
        // The system file picker covers WESH for a moment: keep the session so the chosen file goes out at once.
        if (!picking) {
            // The session carries a call that goes on in the background; it closes when the call ends.
            if (WeshCall.state().phase == com.wesh.app.nexus.CallPhase.IDLE) engine.stop()
            audio.stop()
        }
    }

    /** True while Android's document picker, opened by WESH to attach a file, is on screen. */
    @Volatile private var picking = false

    private companion object {
        /** Photos and videos chosen at once for an album. */
        const val MAX_ALBUM = 30
    }

    override fun handleOnDestroy() {
        WeshContinuous.removeListeners(continuousListener, continuousMessages)
        if (WeshNexus.appEngine === engine) WeshNexus.appEngine = null
        WeshTyping.listener = null
        WeshCall.listener = null
        WeshCall.hangup()
        audio.stop()
        dropVideos()
        engine.close()
        store.close()
        relayHandle?.close()
    }
}
