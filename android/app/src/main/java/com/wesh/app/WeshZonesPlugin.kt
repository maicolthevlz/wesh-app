package com.wesh.app

import com.getcapacitor.JSArray
import com.getcapacitor.JSObject
import com.getcapacitor.Plugin
import com.getcapacitor.PluginCall
import com.getcapacitor.PluginMethod
import com.getcapacitor.annotation.CapacitorPlugin
import com.wesh.app.nexus.ZoneAction
import com.wesh.app.nexus.ZoneFormatException
import com.wesh.app.nexus.ZoneRole
import java.util.UUID
import java.util.concurrent.Executors

/**
 * WESH Zones 2.0 for the WebView. A zone's chat and files go through WeshChat with the zone's id,
 * because a zone is a group; this plugin covers the shared log (Studio tools, announcements, roles,
 * moderation), invitations and membership.
 */
@CapacitorPlugin(name = "WeshZones")
class WeshZonesPlugin : Plugin() {
    private lateinit var store: ChatStore
    private lateinit var groups: ChatGroups
    private lateinit var zones: ChatZones
    private val worker = Executors.newSingleThreadExecutor()
    private val fingerprintPattern = Regex("[0-9a-f]{64}")
    private val uuidPattern = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")

    override fun load() {
        store = ChatStore(context.applicationContext)
        groups = ChatGroups(store)
        zones = ChatZones(store, groups)
    }

    @PluginMethod
    fun listZones(call: PluginCall) = run(call) {
        runCatching { zones.migrateLegacy() }
        val self = selfOrNull()
        val items = JSArray()
        zones.zones().forEach { z ->
            items.put(JSObject().put("id", z.state.id).put("name", z.state.name).put("active", z.active)
                .put("members", z.state.members.size).put("description", z.view.description)
                .put("expiresAt", z.view.expiresAt).put("ended", z.view.ended(System.currentTimeMillis()))
                .put("role", self?.let { role(z.view.role(it), z.state.admin == it) } ?: "member")
                .put("requests", z.requests.size)
                .put("announcement", z.view.announcements.firstOrNull()?.text))
        }
        val invites = JSArray()
        zones.pendingInvites().forEach { (zone, admin) ->
            invites.put(JSObject().put("zone", zone).put("admin", admin).put("adminName", alias(admin)))
        }
        JSObject().put("zones", items).put("invites", invites)
    }

    @PluginMethod
    fun createZone(call: PluginCall) = run(call) {
        val name = call.getString("name")?.trim().orEmpty()
        val description = call.getString("description")?.trim().orEmpty()
        val expiresAt = call.getDouble("expiresAt")?.toLong() ?: 0L
        val state = zones.create(name, description, expiresAt)
        JSObject().put("id", state.id)
    }

    @PluginMethod
    fun getZone(call: PluginCall) = run(call) {
        val id = zoneId(call)
        val z = zones.zone(id) ?: throw ChatZones.ZoneException("La zona ya no está en este teléfono.")
        val self = selfOrNull() ?: throw ChatZones.ZoneException("Abre tu perfil antes de usar zonas.")
        val v = z.view
        val names = mutableMapOf<String, String>()
        fun name(fp: String) = names.getOrPut(fp) { if (fp == self) "Tú" else alias(fp) }
        val members = JSArray()
        z.state.members.sortedWith(compareBy({ it != z.state.admin }, { name(it) })).forEach { fp ->
            members.put(JSObject().put("fingerprint", fp).put("name", name(fp)).put("self", fp == self)
                .put("role", role(v.role(fp), fp == z.state.admin)).put("contact", fp == self || isContact(fp)))
        }
        val notes = JSArray()
        v.notes.forEach { n ->
            notes.put(JSObject().put("id", n.id).put("title", n.title).put("text", n.text).put("version", n.version)
                .put("creator", name(n.creator)).put("editor", name(n.editor)).put("updatedAt", n.updatedAt)
                .put("mine", n.creator == self)
                .put("previous", n.previous?.let { JSObject().put("editor", name(it.editor)).put("text", it.text) }))
        }
        val lists = JSArray()
        v.lists.forEach { l ->
            val items = JSArray()
            l.items.forEach { items.put(JSObject().put("id", it.id).put("text", it.text).put("done", it.done).put("author", name(it.author))) }
            lists.put(JSObject().put("id", l.id).put("title", l.title).put("creator", name(l.creator)).put("mine", l.creator == self).put("items", items))
        }
        val polls = JSArray()
        v.polls.forEach { p ->
            val options = JSArray()
            val tally = p.tally()
            p.options.forEachIndexed { i, text ->
                options.put(JSObject().put("text", text).put("votes", tally[i])
                    .put("voters", JSArray(p.votes.filterValues { i in it }.keys.map(::name))))
            }
            polls.put(JSObject().put("id", p.id).put("question", p.question).put("multiple", p.multiple).put("closed", p.closed)
                .put("creator", name(p.creator)).put("mine", p.creator == self).put("options", options)
                .put("myVote", JSArray(p.votes[self].orEmpty().sorted())).put("voters", p.votes.size))
        }
        val events = JSArray()
        v.events.forEach { e ->
            events.put(JSObject().put("id", e.id).put("title", e.title).put("start", e.start).put("end", e.end).put("place", e.place)
                .put("creator", name(e.creator)).put("mine", e.creator == self)
                .put("going", e.answers.values.count { it == 1 }).put("maybe", e.answers.values.count { it == 2 })
                .put("notGoing", e.answers.values.count { it == 3 }).put("myAnswer", e.answers[self] ?: 0))
        }
        val announcements = JSArray()
        v.announcements.forEach { a ->
            announcements.put(JSObject().put("id", a.id).put("text", a.text).put("author", name(a.author)).put("time", a.time))
        }
        val requests = JSArray()
        z.requests.forEach { fp -> requests.put(JSObject().put("fingerprint", fp).put("name", name(fp))) }
        JSObject().put("id", id).put("name", z.state.name).put("active", z.active)
            .put("role", role(v.role(self), z.state.admin == self)).put("description", v.description)
            .put("expiresAt", v.expiresAt).put("ended", v.ended(System.currentTimeMillis()))
            .put("members", members).put("notes", notes).put("lists", lists).put("polls", polls)
            .put("events", events).put("announcements", announcements).put("requests", requests)
            .put("hidden", JSArray(v.hidden.toList())).put("operations", z.ops)
            .put("invite", ChatZones.inviteCode(z.state.admin, id))
    }

    /** One change to the shared log; the type names the tool and the rest are its fields. */
    @PluginMethod
    fun zoneAction(call: PluginCall) = run(call) {
        val action = action(call)
        zones.act(zoneId(call), action)
        flush()
        JSObject().put("ok", true).put("target", target(action))
    }

    @PluginMethod
    fun addMembers(call: PluginCall) = run(call) {
        val id = zoneId(call)
        val wanted = call.getArray("members")?.toList<String>().orEmpty().map { it.lowercase() }
        if (wanted.isEmpty() || !wanted.all(fingerprintPattern::matches)) throw ChatZones.ZoneException("Elige al menos un contacto.")
        val state = groups.state(id)?.takeIf { it.zone } ?: throw ChatZones.ZoneException("La zona ya no está en este teléfono.")
        groups.change(id, members = state.members + wanted)
        flush()
        JSObject()
    }

    @PluginMethod
    fun expel(call: PluginCall) = run(call) {
        zones.expel(zoneId(call), member(call, "member"))
        flush()
        JSObject()
    }

    @PluginMethod
    fun answerRequest(call: PluginCall) = run(call) {
        zones.answer(zoneId(call), member(call, "requester"), call.getBoolean("accept", false) == true)
        flush()
        JSObject()
    }

    @PluginMethod
    fun renameZone(call: PluginCall) = run(call) {
        groups.change(zoneId(call), name = call.getString("name")?.trim().orEmpty())
        flush()
        JSObject()
    }

    @PluginMethod
    fun joinZone(call: PluginCall) = run(call) {
        val zone = zones.requestJoin(call.getString("code").orEmpty())
        flush()
        JSObject().put("zone", zone)
    }

    @PluginMethod
    fun withdrawInvite(call: PluginCall) = run(call) {
        zones.withdrawInvite(zoneId(call))
        JSObject()
    }

    @PluginMethod
    fun forgetZone(call: PluginCall) = run(call) {
        zones.forget(zoneId(call))
        JSObject()
    }

    private fun action(call: PluginCall): ZoneAction {
        fun text(key: String) = call.getString(key)?.replace("\r\n", "\n").orEmpty()
        fun ref(key: String) = call.getString(key)?.takeIf(uuidPattern::matches) ?: throw ChatZones.ZoneException("Falta el elemento.")
        fun fresh() = UUID.randomUUID().toString()
        fun time(key: String) = call.getDouble(key)?.toLong() ?: throw ChatZones.ZoneException("Falta la fecha.")
        return when (call.getString("type")) {
            "note" -> ZoneAction.NoteSet(call.getString("note")?.takeIf(uuidPattern::matches) ?: fresh(),
                text("title").trim(), text("text"), call.getString("base").orEmpty())
            "noteRemove" -> ZoneAction.NoteRemove(ref("note"))
            "list" -> ZoneAction.ListCreate(fresh(), text("title").trim())
            "listRemove" -> ZoneAction.ListRemove(ref("list"))
            "item" -> ZoneAction.ItemAdd(ref("list"), fresh(), text("text").trim())
            "itemSet" -> ZoneAction.ItemSet(ref("item"), text("text").trim(), call.getBoolean("done", false) == true)
            "itemRemove" -> ZoneAction.ItemRemove(ref("item"))
            "poll" -> ZoneAction.PollCreate(fresh(), text("question").trim(),
                call.getArray("options")?.toList<String>().orEmpty().map(String::trim).filter(String::isNotEmpty),
                call.getBoolean("multiple", false) == true)
            "vote" -> ZoneAction.Vote(ref("poll"), call.getArray("choices")?.toList<Int>().orEmpty().toSet())
            "pollClose" -> ZoneAction.PollClose(ref("poll"))
            "event" -> ZoneAction.EventSet(call.getString("event")?.takeIf(uuidPattern::matches) ?: fresh(),
                text("title").trim(), time("start"), time("end"), text("place").trim())
            "eventRemove" -> ZoneAction.EventRemove(ref("event"))
            "rsvp" -> ZoneAction.Rsvp(ref("event"), call.getInt("answer") ?: 0)
            "announce" -> ZoneAction.Announce(fresh(), text("text").trim())
            "role" -> ZoneAction.Role(member(call, "member"), call.getBoolean("moderator", false) == true)
            "hide" -> ZoneAction.Hide(ref("target"), call.getBoolean("hidden", true) == true)
            "meta" -> ZoneAction.Meta(text("description").trim(), call.getDouble("expiresAt")?.toLong() ?: 0L)
            else -> throw ChatZones.ZoneException("Acción desconocida.")
        }
    }

    private fun target(action: ZoneAction): String? = when (action) {
        is ZoneAction.NoteSet -> action.note
        is ZoneAction.ListCreate -> action.list
        is ZoneAction.ItemAdd -> action.item
        is ZoneAction.PollCreate -> action.poll
        is ZoneAction.EventSet -> action.event
        is ZoneAction.Announce -> action.id
        else -> null
    }

    private fun role(role: ZoneRole, admin: Boolean) = when {
        admin -> "admin"
        role == ZoneRole.MODERATOR -> "moderator"
        else -> "member"
    }

    private fun flush() {
        WeshNexus.appEngine?.flush()
        WeshContinuousService.flush()
    }

    private fun zoneId(call: PluginCall): String =
        call.getString("id")?.takeIf(uuidPattern::matches) ?: throw ChatZones.ZoneException("Selecciona una zona.")

    private fun member(call: PluginCall, key: String): String =
        call.getString(key)?.lowercase()?.takeIf(fingerprintPattern::matches) ?: throw ChatZones.ZoneException("Selecciona a una persona.")

    private fun isContact(fp: String) = runCatching { store.contacts().any { it.fingerprint == fp && !it.blocked } }.getOrDefault(false)

    private fun alias(fp: String) = runCatching { store.contacts().firstOrNull { it.fingerprint == fp && !it.blocked }?.alias }
        .getOrNull() ?: "Miembro ${fp.take(6)}"

    private fun selfOrNull(): String? = runCatching {
        store.storage.readableDatabase.rawQuery("SELECT fingerprint FROM local_identity WHERE singleton = 1", null)
            .use { if (it.moveToFirst()) it.getString(0) else null }
    }.getOrNull()

    private fun run(call: PluginCall, operation: () -> JSObject) {
        worker.execute {
            try {
                call.resolve(operation())
            } catch (error: ChatZones.ZoneException) {
                call.reject(error.message, "ZONE")
            } catch (error: ZoneFormatException) {
                call.reject("Revisa lo que escribiste: ${error.message}", "ZONE_INPUT")
            } catch (error: IllegalArgumentException) {
                call.reject(error.message?.takeIf { it.length < 120 && !it.contains("Failed requirement") }
                    ?: "Revisa los datos de la zona.", "ZONE_INPUT")
            } catch (_: Exception) {
                call.reject("No se pudo completar el cambio en esta zona.", "ZONE_STORAGE")
            }
        }
    }
}
