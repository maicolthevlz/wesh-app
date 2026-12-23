package com.wesh.app

import android.os.Build
import android.os.Handler
import android.os.Looper
import com.getcapacitor.JSArray
import com.getcapacitor.JSObject
import com.getcapacitor.Plugin
import com.getcapacitor.PluginCall
import com.getcapacitor.PluginMethod
import com.getcapacitor.annotation.CapacitorPlugin
import com.wesh.app.nexus.DeviceRegistry
import com.wesh.app.nexus.NexusAvailability
import com.wesh.app.nexus.NexusTransport
import com.wesh.app.nexus.WeshInvite
import java.util.concurrent.Executors

/**
 * Radar for people, not radios. JavaScript sees people (a contact's name, or "Teléfono cercano"),
 * a signal level and whether they accept new contacts; transports and endpoints stay native and
 * only show up in Advanced diagnostics through [getTransports].
 */
@CapacitorPlugin(name = "WeshNexus")
class WeshNexusPlugin : Plugin() {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private var emitScheduled = false
    private val peopleListener: () -> Unit = { main.post(::scheduleEmit) }
    private val failureListener: (String) -> Unit = { message ->
        main.post { notifyListeners("connectFailed", JSObject().put("message", message)) }
    }

    override fun load() {
        WeshNexus.addPeopleListener(peopleListener)
        WeshNexus.addFailureListener(failureListener)
    }

    @PluginMethod
    fun start(call: PluginCall) {
        if (Build.VERSION.SDK_INT < 29) {
            call.reject("El radar automático requiere Android 10 o posterior.", "UNSUPPORTED")
            return
        }
        val open = call.getBoolean("open", true) == true
        worker.execute {
            try {
                WeshNexus.start(context, open, WeshNexus.OWNER_APP)
                WeshNexusLan.acquire(context, WeshNexus.OWNER_APP)
                call.resolve(snapshot())
            } catch (_: Exception) {
                call.reject("Abre tu perfil antes de buscar personas cerca.", "NEXUS_START")
            }
        }
    }

    @PluginMethod
    fun stop(call: PluginCall) {
        WeshNexusLan.release(WeshNexus.OWNER_APP)
        WeshNexus.stop(WeshNexus.OWNER_APP)
        call.resolve()
    }

    @PluginMethod
    fun getPeople(call: PluginCall) = call.resolve(snapshot())

    @PluginMethod
    fun connect(call: PluginCall) {
        val key = call.getString("key") ?: return call.reject("Elige a una persona.", "NEXUS_PERSON")
        worker.execute {
            try {
                WeshNexus.connect(key)
                call.resolve()
            } catch (error: IllegalStateException) {
                call.reject(error.message ?: "No se pudo conectar.", "NEXUS_CONNECT")
            } catch (error: IllegalArgumentException) {
                call.reject(error.message ?: "No se pudo conectar.", "NEXUS_CONNECT")
            } catch (_: Exception) {
                call.reject("No se pudo conectar con esa persona.", "NEXUS_CONNECT")
            }
        }
    }

    /** Advanced diagnostics only: which transports exist on this phone and why the rest do not. */
    @PluginMethod
    fun getTransports(call: PluginCall) {
        val list = JSArray()
        val availability = WeshNexus.availability()
        NexusTransport.entries.forEach { transport ->
            list.put(JSObject().put("transport", transport.name)
                .put("availability", (availability[transport] ?: NexusAvailability.NOT_IMPLEMENTED).name))
        }
        call.resolve(JSObject().put("transports", list).put("active", WeshNexus.active)
            .put("open", WeshNexus.openToIntroductions).put("lan", WeshNexus.lanRoute != null))
    }

    /** "WESH:1:<fingerprint>" for a QR code or a link; scanning it still requires the six-digit check. */
    @PluginMethod
    fun getInvite(call: PluginCall) {
        worker.execute {
            try {
                val fingerprint = WeshDatabase(context.applicationContext).use { helper ->
                    helper.readableDatabase.rawQuery("SELECT fingerprint FROM local_identity WHERE singleton=1", null)
                        .use { check(it.moveToFirst()); it.getString(0) }
                }
                call.resolve(JSObject().put("invite", WeshInvite.encode(fingerprint)))
            } catch (_: Exception) {
                call.reject("Abre tu perfil primero.", "NEXUS_INVITE")
            }
        }
    }

    private fun scheduleEmit() {
        if (emitScheduled) return
        emitScheduled = true
        main.postDelayed({
            emitScheduled = false
            notifyListeners("peopleChanged", snapshot())
        }, 300)
    }

    private fun snapshot(): JSObject {
        val list = JSArray()
        if (WeshNexus.active) WeshNexus.registry.people().filterNot { it.blocked }.forEach { list.put(person(it)) }
        return JSObject().put("people", list).put("active", WeshNexus.active)
            .put("open", WeshNexus.openToIntroductions)
    }

    private fun person(person: DeviceRegistry.Person) = JSObject()
        .put("key", person.key)
        .put("name", person.alias ?: "Teléfono cercano")
        .put("contact", person.contact)
        .put("open", person.openToIntroductions)
        .put("connectable", person.connectable)
        .put("signal", signal(person))

    /** Three plain levels instead of dBm: what a person can act on ("acércate"). */
    private fun signal(person: DeviceRegistry.Person): String {
        if (NexusTransport.LAN in person.transports) return "red"
        val rssi = person.bestRssi ?: return "media"
        return when {
            rssi >= -65 -> "cerca"
            rssi >= -82 -> "media"
            else -> "lejos"
        }
    }

    override fun handleOnStop() {
        WeshNexusLan.release(WeshNexus.OWNER_APP)
        WeshNexus.stop(WeshNexus.OWNER_APP)
    }

    override fun handleOnDestroy() {
        WeshNexusLan.release(WeshNexus.OWNER_APP)
        WeshNexus.stop(WeshNexus.OWNER_APP)
        WeshNexus.removePeopleListener(peopleListener)
        WeshNexus.removeFailureListener(failureListener)
        worker.shutdown()
    }
}
