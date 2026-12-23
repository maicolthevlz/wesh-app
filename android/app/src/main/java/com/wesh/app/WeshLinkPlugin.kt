package com.wesh.app

import com.getcapacitor.JSArray
import com.getcapacitor.JSObject
import com.getcapacitor.Plugin
import com.getcapacitor.PluginCall
import com.getcapacitor.PluginMethod
import com.getcapacitor.annotation.CapacitorPlugin
import com.wesh.app.nexus.LinkMessage
import com.wesh.app.nexus.LinkPolicy
import java.util.concurrent.Executors

/**
 * WESH Link (WESH NEXT Block F). As a gateway: sites, contacts and daily limits the owner chose.
 * As a requester: one page asked of a contact who offers Link. Both travel as chat messages.
 */
@CapacitorPlugin(name = "WeshLink")
class WeshLinkPlugin : Plugin() {
    private val fingerprintPattern = Regex("[0-9a-f]{64}")
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var store: ChatStore
    private lateinit var link: ChatLink

    override fun load() {
        store = ChatStore(context.applicationContext)
        link = ChatLink(store)
    }

    @PluginMethod
    fun state(call: PluginCall) = run(call) {
        val settings = link.settings()
        JSObject()
            .put("enabled", settings.enabled)
            .put("dailyRequests", settings.dailyRequests)
            .put("dailyBytes", settings.dailyBytes)
            .put("unmeteredOnly", settings.unmeteredOnly)
            .put("requestChoices", JSArray(LinkPolicy.DAILY_REQUEST_CHOICES))
            .put("byteChoices", JSArray(LinkPolicy.DAILY_BYTE_CHOICES))
            .put("maxSites", LinkPolicy.MAX_HOSTS)
            .put("sites", JSArray(link.sites()))
            .put("contacts", JSArray().apply {
                link.members().forEach {
                    put(JSObject().put("fingerprint", it.fingerprint).put("alias", it.alias).put("allowed", it.allowed)
                        .put("requests", it.requests).put("bytes", it.bytes))
                }
            })
    }

    /**
     * enabled, dailyRequests, dailyBytes, unmeteredOnly. Turning Link on or off sends each allowed
     * contact a message saying so, as the settings screen explains.
     */
    @PluginMethod
    fun save(call: PluginCall) = run(call) {
        val current = link.settings()
        val next = ChatLink.Settings(
            call.getBoolean("enabled", current.enabled) == true,
            call.getInt("dailyRequests") ?: current.dailyRequests,
            call.getDouble("dailyBytes")?.toLong() ?: current.dailyBytes,
            call.getBoolean("unmeteredOnly", current.unmeteredOnly) == true,
        )
        link.saveSettings(next)
        if (next.enabled != current.enabled) {
            val text = if (next.enabled) LinkMessage.offer(link.sites(), next.dailyRequests) else LinkMessage.WITHDRAW
            val told = link.members().filter { it.allowed }.onEach { runCatching { store.queue(it.fingerprint, text) } }
            if (told.isNotEmpty()) flush()
        }
        JSObject()
    }

    @PluginMethod
    fun addSite(call: PluginCall) = run(call) { JSObject().put("site", link.addSite(call.getString("site").orEmpty())) }

    @PluginMethod
    fun removeSite(call: PluginCall) = run(call) { link.removeSite(call.getString("site").orEmpty()); JSObject() }

    /**
     * Lets a contact use this phone's Link, or stops it. When [notify] is true the contact gets a
     * chat message saying so, with the sites and the daily limit.
     */
    @PluginMethod
    fun setContact(call: PluginCall) {
        val peer = peer(call) ?: return
        run(call) {
            val allowed = call.getBoolean("allowed", false) == true
            link.setAllowed(peer, allowed)
            if (call.getBoolean("notify", false) == true) {
                val settings = link.settings()
                val text = if (allowed && settings.enabled) LinkMessage.offer(link.sites(), settings.dailyRequests) else LinkMessage.WITHDRAW
                store.queue(peer, text)
                flush()
            }
            JSObject()
        }
    }

    /** Asks a contact's phone for one page. The contact sees the address. */
    @PluginMethod
    fun request(call: PluginCall) {
        val peer = peer(call) ?: return
        val target = LinkPolicy.target(call.getString("url").orEmpty())
            ?: return call.reject(LinkPolicy.Refusal.BAD_URL.text, "LINK_URL")
        run(call) {
            val message = store.queue(peer, LinkMessage.request(target))
            flush()
            JSObject().put("id", message.id).put("url", target.url)
        }
    }

    private fun flush() {
        WeshNexus.appEngine?.flush()
        WeshContinuousService.flush()
    }

    private fun peer(call: PluginCall): String? {
        val peer = call.getString("fingerprint")?.lowercase()
        if (peer == null || !fingerprintPattern.matches(peer)) {
            call.reject("Contacto no válido.", "LINK_INVALID")
            return null
        }
        return peer
    }

    private fun run(call: PluginCall, block: () -> JSObject) {
        worker.execute {
            try {
                call.resolve(block())
            } catch (e: IllegalArgumentException) {
                call.reject(e.message ?: "Dato no válido.", "LINK_INVALID")
            } catch (e: IllegalStateException) {
                call.reject(e.message ?: "No se pudo guardar.", "LINK_REFUSED")
            } catch (e: Exception) {
                call.reject("No se pudo guardar.", "LINK_STORE")
            }
        }
    }

    override fun handleOnDestroy() {
        worker.shutdown()
        store.close()
    }
}
