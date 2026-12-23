package com.wesh.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import com.getcapacitor.JSArray
import com.getcapacitor.JSObject
import com.getcapacitor.PermissionState
import com.getcapacitor.Plugin
import com.getcapacitor.PluginCall
import com.getcapacitor.PluginMethod
import com.getcapacitor.annotation.CapacitorPlugin
import com.getcapacitor.annotation.Permission
import com.getcapacitor.annotation.PermissionCallback
import com.wesh.app.nexus.SafeKind
import com.wesh.app.nexus.SafeLocation
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * WESH Safe (WESH NEXT Block F). Location is read once, only when the person asks to include it in
 * a message or a meeting point. Live location runs only after the person starts it, for at most an
 * hour, with a visible notice and a button to stop ([WeshLiveLocationService]).
 */
@CapacitorPlugin(
    name = "WeshSafe",
    permissions = [
        Permission(alias = "location", strings = [Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION])
    ]
)
class WeshSafePlugin : Plugin() {
    private val fingerprintPattern = Regex("[0-9a-f]{64}")
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var store: ChatStore
    private lateinit var safe: ChatSafe

    // WESH Pulse: a widget, tile or launcher shortcut can ask WESH to open on Safe, Chats or Radar.
    @Volatile private var pendingOpen: String? = null

    override fun load() {
        store = ChatStore(context.applicationContext)
        safe = ChatSafe(store)
        pendingOpen = target(activity?.intent)
        WeshPulse.publishShortcuts(context.applicationContext)
        WeshPulse.refresh(context.applicationContext)
    }

    private fun target(intent: Intent?): String? {
        val value = intent?.getStringExtra(WeshPulse.EXTRA_OPEN) ?: return null
        intent.removeExtra(WeshPulse.EXTRA_OPEN)
        return value.takeIf { it in WeshPulse.TARGETS }
    }

    override fun handleOnNewIntent(intent: Intent) {
        val open = target(intent) ?: return
        pendingOpen = null
        notifyListeners("open", JSObject().put("target", open), true)
    }

    /** The screen a widget, tile or shortcut asked for when WESH started, once. */
    @PluginMethod
    fun takeOpen(call: PluginCall) {
        val open = pendingOpen
        pendingOpen = null
        call.resolve(JSObject().put("target", open))
    }

    @PluginMethod
    fun state(call: PluginCall) = run(call) {
        val emergency = safe.emergencyContacts().map { it.fingerprint }.toSet()
        JSObject()
            .put("contacts", JSArray().apply {
                store.contacts().filter { !it.blocked }.forEach {
                    put(JSObject().put("fingerprint", it.fingerprint).put("alias", it.alias).put("emergency", it.fingerprint in emergency))
                }
            })
            .put("points", JSArray().apply { safe.points().forEach { put(point(it)) } })
            .put("hasInfo", safe.profile() != null)
            .put("location", getPermissionState("location")?.toString()?.lowercase())
            .put("maxContacts", ChatSafe.MAX_CONTACTS)
    }

    @PluginMethod
    fun setEmergency(call: PluginCall) {
        val peer = peer(call) ?: return
        run(call) { safe.setEmergency(peer, call.getBoolean("on", false) == true); JSObject() }
    }

    /** The person's own emergency information, read only when they open it. */
    @PluginMethod
    fun readInfo(call: PluginCall) = run(call) { JSObject().put("info", safe.profile().orEmpty()) }

    @PluginMethod
    fun saveInfo(call: PluginCall) = run(call) { safe.setProfile(call.getString("info").orEmpty()); JSObject() }

    /**
     * kind: sos, help, check, ok or point. to: a list of fingerprints, or absent for every emergency
     * contact. location: a reading from [locate], included only when the person chose to share it.
     */
    @PluginMethod
    fun send(call: PluginCall) {
        val kind = SafeKind.of(call.getString("kind")) ?: return call.reject("Tipo de aviso desconocido.", "SAFE_KIND")
        val to = call.getArray("to")?.let { array ->
            (0 until array.length()).map { array.getString(it).lowercase() }.also { list ->
                if (list.any { !fingerprintPattern.matches(it) }) return call.reject("Contacto no válido.", "SAFE_TO")
            }
        }
        run(call) {
            val place = location(call.getObject("location"))
            val pointId = call.getString("point")
            val point = pointId?.let(safe::point)
            val sent = if (kind == SafeKind.POINT) {
                val chosen = point ?: error("Elige un punto de encuentro.")
                safe.send(kind, chosen.note, chosen.name, chosen.location, false, to)
            } else safe.send(kind, call.getString("note").orEmpty(), "", place, call.getBoolean("info", false) == true, to)
            if (sent.isNotEmpty()) {
                WeshNexus.appEngine?.flush()
                WeshContinuousService.flush()
            }
            JSObject().put("sent", JSArray().apply {
                sent.forEach { put(JSObject().put("fingerprint", it.peer).put("alias", it.alias).put("id", it.message.id).put("time", it.message.time)) }
            })
        }
    }

    /** Real receipts for Safe messages already sent: delivered only when the other phone confirmed it. */
    @PluginMethod
    fun receipts(call: PluginCall) {
        val items = call.getArray("items") ?: return call.reject("Faltan los mensajes.", "SAFE_INVALID")
        run(call) {
            val wanted = (0 until minOf(items.length(), ChatSafe.MAX_CONTACTS)).map { items.getJSONObject(it) }
                .map { it.getString("fingerprint").lowercase() to it.getString("id") }
                .filter { fingerprintPattern.matches(it.first) }
            JSObject().put("items", JSArray().apply {
                wanted.groupBy({ it.first }, { it.second }).forEach { (peer, ids) ->
                    val found = runCatching { store.messages(peer) }.getOrDefault(emptyList()).filter { it.id in ids }
                    found.forEach { put(JSObject().put("fingerprint", peer).put("id", it.id).put("delivered", it.delivered)) }
                }
            })
        }
    }

    @PluginMethod
    fun addPoint(call: PluginCall) = run(call) {
        point(safe.addPoint(call.getString("name").orEmpty(), call.getString("note").orEmpty(), location(call.getObject("location"))))
    }

    @PluginMethod
    fun removePoint(call: PluginCall) = run(call) { safe.removePoint(call.getString("id").orEmpty()); JSObject() }

    /** Shares where this phone is with [to] (or every emergency contact) for 15, 30 or 60 minutes. */
    @PluginMethod
    fun startLive(call: PluginCall) {
        if (getPermissionState("location") == PermissionState.GRANTED) beginLive(call)
        else requestPermissionForAlias("location", call, "onLivePermission")
    }

    @PermissionCallback
    private fun onLivePermission(call: PluginCall) {
        if (getPermissionState("location") == PermissionState.GRANTED) beginLive(call)
        else call.reject("Sin permiso de ubicación no se puede compartir dónde estás.", "PERMISSION_DENIED")
    }

    private fun beginLive(call: PluginCall) {
        val minutes = call.getInt("minutes") ?: 0
        if (!com.wesh.app.nexus.LiveShare.durationOk(minutes)) return call.reject("Elige 15, 30 o 60 minutos.", "SAFE_INVALID")
        val to = call.getArray("to")?.let { array ->
            (0 until array.length()).map { array.getString(it).lowercase() }.also { list ->
                if (list.any { !fingerprintPattern.matches(it) }) return call.reject("Contacto no válido.", "SAFE_TO")
            }
        }
        val manager = context.getSystemService(LocationManager::class.java)
        if (manager == null || listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
                .none { runCatching { manager.isProviderEnabled(it) }.getOrDefault(false) })
            return call.reject("La ubicación del teléfono está apagada.", "LOCATION_OFF")
        run(call) {
            val contacts = store.contacts().filter { !it.blocked }
            val chosen = if (to == null) safe.emergencyContacts() else to.distinct().map { peer ->
                contacts.firstOrNull { it.fingerprint == peer } ?: error("El contacto no existe.")
            }
            check(chosen.isNotEmpty()) { "Primero elige tus contactos de emergencia." }
            check(chosen.size <= com.wesh.app.nexus.LiveShare.MAX_PEERS) {
                "Puedes compartir tu ubicación en vivo con hasta ${com.wesh.app.nexus.LiveShare.MAX_PEERS} contactos a la vez."
            }
            val names = chosen.joinToString(", ") { it.alias }
            WeshLiveLocationService.start(context, minutes, chosen.map { it.fingerprint }, names)
            liveJson(minutes * 60_000L + System.currentTimeMillis(), names)
        }
    }

    @PluginMethod
    fun liveState(call: PluginCall) {
        val live = WeshLiveLocationService.state
        call.resolve(if (live == null) JSObject().put("active", false) else liveJson(live.until, live.names)
            .put("updates", live.updates).apply { live.lastSentAt?.let { put("lastSentAt", it) } })
    }

    @PluginMethod
    fun stopLive(call: PluginCall) {
        WeshLiveLocationService.stop(context)
        call.resolve(JSObject().put("active", false))
    }

    private fun liveJson(until: Long, names: String) = JSObject().put("active", true).put("until", until).put("names", names)

    /** One location reading, after asking for the permission if needed. */
    @PluginMethod
    fun locate(call: PluginCall) {
        if (getPermissionState("location") == PermissionState.GRANTED) readLocation(call)
        else requestPermissionForAlias("location", call, "onLocationPermission")
    }

    @PermissionCallback
    private fun onLocationPermission(call: PluginCall) {
        if (getPermissionState("location") == PermissionState.GRANTED) readLocation(call)
        else call.reject("Sin permiso de ubicación no se puede incluir dónde estás. Puedes enviar el aviso sin ella.", "PERMISSION_DENIED")
    }

    @SuppressLint("MissingPermission")
    private fun readLocation(call: PluginCall) {
        val manager = context.getSystemService(LocationManager::class.java)
            ?: return call.reject("Este teléfono no tiene ubicación.", "LOCATION_UNAVAILABLE")
        val providers = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.FUSED_PROVIDER)
            .filter { runCatching { manager.isProviderEnabled(it) }.getOrDefault(false) }
        if (providers.isEmpty()) return call.reject("La ubicación del teléfono está apagada.", "LOCATION_OFF")
        val done = AtomicBoolean(false)
        val main = Handler(Looper.getMainLooper())
        val cancel = CancellationSignal()
        fun finish(found: Location?) {
            if (!done.compareAndSet(false, true)) return
            cancel.cancel()
            if (found == null) return call.reject("No se pudo saber dónde estás. Prueba al aire libre o envía el aviso sin ubicación.", "LOCATION_TIMEOUT")
            call.resolve(JSObject().put("latitude", found.latitude).put("longitude", found.longitude)
                .put("accuracy", if (found.hasAccuracy()) found.accuracy.toInt() else null).put("time", found.time))
        }
        main.postDelayed({
            // A recent last fix is better than nothing, and it is still the person's own reading.
            val recent = providers.mapNotNull { runCatching { manager.getLastKnownLocation(it) }.getOrNull() }
                .filter { System.currentTimeMillis() - it.time < 10 * 60_000 }.maxByOrNull { it.time }
            finish(recent)
        }, TIMEOUT_MS)
        val provider = providers.first()
        if (Build.VERSION.SDK_INT >= 30) {
            manager.getCurrentLocation(provider, cancel, context.mainExecutor) { finish(it) }
        } else {
            @Suppress("DEPRECATION")
            manager.requestSingleUpdate(provider, { finish(it) }, Looper.getMainLooper())
        }
    }

    private fun location(value: JSObject?): SafeLocation? {
        if (value == null) return null
        val latitude = value.getDouble("latitude")
        val longitude = value.getDouble("longitude")
        val accuracy = if (value.has("accuracy") && !value.isNull("accuracy")) value.getInt("accuracy") else null
        return SafeLocation(latitude, longitude, accuracy?.coerceIn(0, 100_000), null)
    }

    private fun point(entry: ChatSafe.Point) = JSObject().put("id", entry.id).put("name", entry.name).put("note", entry.note)
        .put("created", entry.created).apply {
            entry.location?.let { put("latitude", it.latitude).put("longitude", it.longitude).put("accuracy", it.accuracyM) }
        }

    private fun peer(call: PluginCall): String? {
        val value = call.getString("fingerprint")?.trim()?.lowercase().orEmpty()
        if (fingerprintPattern.matches(value)) return value
        call.reject("Contacto no válido.", "SAFE_TO")
        return null
    }

    private fun run(call: PluginCall, block: () -> JSObject) {
        worker.execute {
            try {
                call.resolve(block())
            } catch (error: IllegalStateException) {
                call.reject(error.message ?: "No se pudo completar.", "SAFE_REFUSED")
            } catch (error: IllegalArgumentException) {
                call.reject(error.message ?: "Datos no válidos.", "SAFE_INVALID")
            } catch (_: Exception) {
                call.reject("No se pudo completar la operación de WESH Safe.", "SAFE_STORE")
            }
        }
    }

    override fun handleOnDestroy() {
        worker.shutdown()
        store.close()
    }

    companion object { private const val TIMEOUT_MS = 30_000L }
}
