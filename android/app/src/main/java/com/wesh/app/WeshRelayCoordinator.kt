package com.wesh.app

import android.content.Context
import android.util.Base64
import com.wesh.app.nexus.MeshGuard
import com.wesh.app.nexus.MeshRouter
import kotlin.math.roundToInt
import java.security.KeyStore
import java.util.UUID
import java.io.Closeable

/**
 * Durable opportunistic forwarding. Only an authenticated destination receipt marks delivery.
 *
 * HyperMesh 2.0 (lab only): copies are limited and routed by delivery predictability
 * ([MeshRouter]); abusive peers are rate limited, held to a per-sender quota and banned after
 * repeated invalid envelopes ([MeshGuard]). Peers that only speak wesh-relay/1 get direct
 * deliveries and nothing else.
 */
internal class WeshRelayCoordinator(private val context: Context, private val chats: ChatStore) : Closeable {
    private val queue = WeshRelayStore(context)
    private val prefs = context.getSharedPreferences("wesh.relay", Context.MODE_PRIVATE)
    private val router by lazy { MeshRouter(System::currentTimeMillis).also { it.restore(queue.loadPredictability()) } }
    private val guard = MeshGuard(System::currentTimeMillis)

    /** One envelope to send and the copy budget it carries. */
    data class Outgoing(val entry: RelayEntry, val copies: Int)

    companion object {
        private val keyLock = Any()
        private const val HOPS = 5
        private const val TTL = WeshRelayEnvelope.MAX_TTL_MS
    }
    fun enabled() = WeshReleasePolicy.experimental(context) && prefs.getBoolean("enabled", false)
    fun setEnabled(value: Boolean) { check(!value || WeshReleasePolicy.experimental(context)); check(prefs.edit().putBoolean("enabled", value).commit()) }
    fun stats() = queue.stats()
    private fun identity() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        .getEntry("wesh.identity.signing.v1", null) as KeyStore.PrivateKeyEntry
    private fun fingerprint() = java.security.MessageDigest.getInstance("SHA-256")
        .digest(identity().certificate.publicKey.encoded).joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun encode(bytes: ByteArray) = Base64.encodeToString(bytes, Base64.NO_WRAP)
    private fun decode(value: String) = Base64.decode(value, Base64.NO_WRAP)
    private fun keys(): WeshRelayEnvelope.EncryptionKeyPair = synchronized(keyLock) {
        val saved = prefs.getString("key", null)
        if (saved != null) {
            val material = ChatCipher.decrypt(decode(saved), "relay", "key", "hpke")
            require(material.size == 97)
            try { WeshRelayEnvelope.EncryptionKeyPair(material.copyOfRange(0,65), material.copyOfRange(65,97)) }
            finally { material.fill(0) }
        } else {
            val pair = WeshRelayEnvelope.generateKeyPair()
            val encrypted = WeshDatabase(context).use { db ->
                val material = pair.publicKey + pair.privateKey
                try { ChatCipher.encrypt(db.writableDatabase, material, "relay", "key", "hpke") }
                finally { material.fill(0) }
            }
            check(prefs.edit().putString("key", encode(encrypted)).commit())
            pair
        }
    }
    fun card(): ByteArray {
        val identity = identity()
        val pair = keys()
        return try { WeshRelayEnvelope.signKeyCard(identity.certificate.publicKey.encoded, identity.privateKey, pair.publicKey) }
        finally { pair.privateKey.fill(0) }
    }
    fun remember(peer: String, card: ByteArray) {
        require(chats.contacts().any { it.fingerprint == peer && !it.blocked })
        val publicKey = WeshRelayEnvelope.readKeyCard(card, peer)
        synchronized(keyLock) {
            val old = remoteCard(peer)
            require(old == null || WeshRelayEnvelope.readKeyCard(old, peer).contentEquals(publicKey))
            if (old == null) check(prefs.edit().putString("card.$peer", encode(card)).commit())
        }
    }
    private fun remoteCard(peer: String): ByteArray? = prefs.getString("card.$peer", null)?.let(::decode)
    private fun seal(id: String, peer: String, body: String, expiry: Long) {
        if (queue.contains(id) || expiry <= System.currentTimeMillis()) return
        val card = remoteCard(peer) ?: return
        val identity = identity()
        val encoded = WeshRelayEnvelope.seal(id, body, identity.certificate.publicKey.encoded,
            identity.privateKey, peer, card, expiry, HOPS)
        val meta = WeshRelayEnvelope.inspect(encoded)
        queue.storeEnvelope(id, meta.sender, peer, expiry, HOPS, HOPS, encoded, router.initialCopies)
    }
    @Synchronized
    fun prepare(except: String? = null) {
        if (!enabled()) return
        chats.contacts().filter { !it.blocked && it.fingerprint != except && remoteCard(it.fingerprint) != null }
            .take(100).forEach { peer ->
                chats.pending(peer.fingerprint).filter { it.media == null }.take(20).forEach { message ->
                    if (message.body.toByteArray(Charsets.UTF_8).size <= 4094)
                        seal(message.id, peer.fingerprint, "M\n"+message.body, message.time + TTL)
                }
            }
    }
    /**
     * What to send [peer] now. [vector] is the peer's reported predictability for the recipients we
     * asked about, or null if it has not answered (or only speaks wesh-relay/1): then only the
     * envelopes addressed to the peer itself go out.
     */
    fun outgoing(peer: String, willing: Boolean, vector: Map<String, Double>?): List<Outgoing> {
        if (!enabled()) return emptyList()
        val blocked = chats.contacts().filter { it.blocked }.map { it.fingerprint }.toSet()
        val entries = queue.pendingForPeer(peer).filter { it.sender !in blocked && it.recipient !in blocked }
            .associateBy { it.id }
        val items = entries.values.map(::item)
        return router.order(items, peer).asSequence().mapNotNull { item ->
            val known = vector?.let { it[item.recipient] ?: 0.0 }
            val action = if (!willing && item.recipient != peer) MeshRouter.Action.Skip
                else router.decide(item, peer, known)
            val entry = entries.getValue(item.id)
            when (action) {
                MeshRouter.Action.Deliver -> Outgoing(entry, entry.copies.coerceIn(1, router.initialCopies))
                is MeshRouter.Action.Spray -> Outgoing(entry, action.copies)
                MeshRouter.Action.Handoff -> Outgoing(entry, 1)
                MeshRouter.Action.Skip -> null
            }
        }.take(4).toList()
    }

    /** Recipients worth asking [peer] about before handing it copies. */
    fun questions(peer: String): List<String> {
        if (!enabled()) return emptyList()
        return router.questions(queue.pendingForPeer(peer).map(::item), peer)
    }

    /** Our predictability for what [peer] asked, quantised for the wire. */
    fun answer(destinations: List<String>): Map<String, Int> {
        if (!enabled()) return emptyMap()
        return router.vector(destinations).mapValues { (it.value * 255).roundToInt().coerceIn(0, 255) }
    }

    /** A session with a contact authenticated: it counts as an encounter for routing. */
    fun encountered(peer: String) {
        if (!enabled()) return
        router.encountered(peer)
        persist()
    }

    fun learn(peer: String, vector: Map<String, Int>) {
        if (!enabled()) return
        router.learn(peer, fingerprint(), vector.mapValues { it.value / 255.0 })
        persist()
    }

    private fun persist() = runCatching { queue.savePredictability(router.export()) }

    // Receipts are sealed with name-based (version 3) ids; messages use random (version 4) ids.
    private fun item(entry: RelayEntry) = MeshRouter.Item(entry.id, entry.sender, entry.recipient,
        entry.copies, entry.id.getOrNull(14) == '3', entry.expiresAt)

    /** [peer] confirmed holding [given] of our copies. */
    fun forwarded(id: String, peer: String, given: Int = 1) {
        if (!queue.markForwarded(id, peer)) return
        val entry = queue.get(id) ?: return
        if (entry.recipient != peer) queue.setCopies(id, (entry.copies - given).coerceAtLeast(0))
    }
    fun delivered(id: String) { queue.remove(id) }

    @Synchronized
    fun accept(encoded: ByteArray, remaining: Int, changed: (String) -> Unit, from: String? = null, copies: Int = 1): String? {
        if (!WeshReleasePolicy.experimental(context)) return null
        if (from != null && guard.banned(from)) return null
        val meta = try { WeshRelayEnvelope.inspect(encoded) } catch (error: Exception) {
            from?.let(guard::strike)
            throw error
        }
        if (remaining !in 0 until meta.maxHops) { from?.let(guard::strike); return null }
        val local = fingerprint()
        val blocked = chats.contacts().filter { it.blocked }.map { it.fingerprint }.toSet()
        if (meta.sender == local || meta.sender in blocked || meta.recipient in blocked) return null
        if (meta.recipient != local) {
            if (!enabled() || remaining == 0) return null
            if (from != null && guard.admit(from, meta.sender, queue.heldFrom(meta.sender)) != MeshGuard.Verdict.ACCEPT) return null
            val result = queue.storeEnvelope(meta.id, meta.sender, meta.recipient, meta.expiresAt, meta.maxHops, remaining, encoded,
                copies.coerceIn(1, WeshRelayStore.MAX_COPIES))
            if (result == RelayPutResult.REJECTED) { from?.let(guard::strike); return null }
            // Never hand the envelope back to the phone that gave it to us.
            if (result == RelayPutResult.STORED && from != null) queue.markForwarded(meta.id, from)
            return meta.id
        }
        if (!chats.contacts().any { it.fingerprint == meta.sender && !it.blocked }) return null
        val pair = keys()
        val opened = try { WeshRelayEnvelope.open(encoded, local, pair) } catch (error: Exception) {
            from?.let(guard::strike)
            throw error
        } finally { pair.privateKey.fill(0) }
        val body = opened.body
        when {
            body.startsWith("M\n") -> {
                if (!chats.receive(meta.sender, meta.id, body.substring(2))) return null
                val receipt = UUID.nameUUIDFromBytes(("wesh-receipt:"+local+":"+meta.sender+":"+meta.id).toByteArray()).toString()
                seal(receipt, meta.sender, "R\n"+meta.id, System.currentTimeMillis()+TTL)
                changed(meta.sender)
            }
            body.startsWith("R\n") -> {
                val id = body.substring(2)
                if (UUID.fromString(id).toString() != id) return null
                if (!chats.acknowledge(meta.sender, id)) return null
                queue.remove(id)
                changed(meta.sender)
            }
            else -> return null
        }
        return meta.id
    }

    fun exportRadio(index: Int): Pair<String, Int> {
        check(enabled()) { "Activa HyperMesh primero." }
        prepare()
        val blocked = chats.contacts().filter { it.blocked }.map { it.fingerprint }.toSet()
        val items = queue.pending().filter { it.remainingHops > 0 && it.sender !in blocked && it.recipient !in blocked }
        val item = items.getOrNull(index)
            ?: error("No hay sobres cifrados listos. Verifica el contacto por una sesión WESH primero.")
        return ("WESH1:"+encode(byteArrayOf((item.remainingHops-1).toByte())+item.encoded)) to items.size
    }
    fun importRadio(armor: String, changed: (String) -> Unit): String {
        require(armor.startsWith("WESH1:") && armor.length <= 22000)
        val frame = decode(armor.substring(6))
        require(frame.size in 2..16385)
        return accept(frame.copyOfRange(1,frame.size), frame[0].toInt(), changed)
            ?: error("Sobre rechazado, vencido o sin consentimiento.")
    }
    override fun close() = queue.close()
}
