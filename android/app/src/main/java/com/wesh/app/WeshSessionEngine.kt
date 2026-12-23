package com.wesh.app

import android.content.Context
import android.os.SystemClock
import android.net.Network
import com.wesh.app.nexus.PresenceBeacon
import com.wesh.app.nexus.WeshPairing
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

/**
 * [status] is one of idle, connecting, listening, retrying, pairing, authenticated.
 * While pairing, [code] holds the six digits both people compare, [peerAlias] the name the
 * other phone announced and [peerFingerprint] the identity its TLS certificate proved, so a contact
 * code scanned before can be compared with it; none of them is trusted until both people confirm.
 */
internal data class WeshSessionState(
    val status: String,
    val detail: String,
    val peer: String?,
    val code: String? = null,
    val peerAlias: String? = null,
    val peerFingerprint: String? = null
)

internal class WeshSessionEngine(
    private val context: Context,
    private val onState: (WeshSessionState) -> Unit,
    private val onMessage: (String) -> Unit
) : Closeable {
    companion object {
        /** Shared, daemon: socket teardown must never run on the caller's (often main) thread. */
        private val closer = Executors.newSingleThreadExecutor { task -> Thread(task, "wesh-close").apply { isDaemon = true } }
        const val PORT = 42627
        /** How long both people have to compare the code before the introduction closes. */
        const val PAIRING_TIMEOUT_MS = 120_000L
    }

    private data class Target(
        val host: String,
        val listening: Boolean,
        val wifiDirect: Boolean,
        val network: Network?,
        val ble: WeshBleTransport.Link? = null,
        val port: Int = PORT
    )

    /** [peer] is null for an introduction, until TLS reveals the identity and pairing verifies it. */
    private class Attempt(@Volatile var peer: String?, val target: Target, val acceptNew: Boolean = true) {
        val introduction = peer == null
        val tls by lazy { WeshTls(peer) }
        @Volatile var pairing: CompletableFuture<Boolean>? = null
        @Volatile var socket: SSLSocket? = null
        @Volatile var tunnel: WeshStreamTunnel? = null
        @Volatile var server: SSLServerSocket? = null
        @Volatile var session: Session? = null
        @Volatile var retryAfter = 0L
    }

    private class Session(val socket: SSLSocket, private val output: DataOutputStream) {
        private val protocol: String? = socket.applicationProtocol
        val mesh = protocol == WeshTls.NEXUS_PROTOCOL || protocol == WeshTls.LEGACY_PROTOCOL
        val nexus = protocol == WeshTls.NEXUS_PROTOCOL
        @Volatile var remoteWilling = false
        @Volatile var announced: Boolean? = null
        /** Envelope id -> copies handed over, until the peer acknowledges it. */
        val sent = java.util.concurrent.ConcurrentHashMap<String, Int>()
        /** HyperMesh 2.0: the peer's predictability for the recipients we asked about (wesh/2 only). */
        @Volatile var vector: Map<String, Double>? = null
        val asked = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        /** WESH Media 1: files this phone is pulling from the peer in this session. */
        val inboxes = java.util.concurrent.ConcurrentHashMap<String, com.wesh.app.nexus.MediaInbox>()
        /** WESH Groups 1: what was already sent in this session and still waits for an acknowledgement. */
        val groupSent = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        /** WESH Zones history already offered to this peer in this session. */
        val zoneHistory = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        /** WESH Content 1: actions already sent in this session that still wait for an answer. */
        val contentSent = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        /** WESH Swarm 1: the last availability bitmap sent per file, so only changes travel (Delta). */
        val swarmSent = java.util.concurrent.ConcurrentHashMap<String, ByteArray>()
        /** Files this phone already asked the peer about in this session. */
        val swarmAsked = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        /** Files the peer told us it is still downloading. */
        val swarmPeerWants = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        /** WESH Zones 2.0: the last log vector sent per zone, so it only travels again when it changed. */
        val zoneSent = java.util.concurrent.ConcurrentHashMap<String, Map<String, Long>>()
        @Synchronized fun write(packet: WeshPacket) = WeshWire.write(output, packet)
    }

    private val network = Executors.newSingleThreadScheduledExecutor()
    private val outbound = Executors.newSingleThreadScheduledExecutor()
    private val store = ChatStore(context)
    private val relay = WeshRelayCoordinator(context, store)
    private val media = ChatMedia(context, store)
    private val groups = ChatGroups(store)
    private val content = ChatContent(store, media)
    private val swarm = ChatSwarm(context, store, groups)
    private val zones = ChatZones(store, groups)
    private val presence = WeshPresenceStore(context)
    @Volatile private var current: Attempt? = null
    val submittedFrames = AtomicLong()
    val receivedFrames = AtomicLong()
    val reconnects = AtomicLong()
    private var status = "idle"
    private var detail = ""
    private var code: String? = null
    private var peerAlias: String? = null
    private var peerFingerprint: String? = null


    init { outbound.scheduleWithFixedDelay(::pump, 0, 3, TimeUnit.SECONDS) }

    @Synchronized
    /**
     * Connects to [pin] or, with a null pin, opens an introduction. [acceptNew] = false lets only
     * stored contacts through an introduction, for listeners nobody is watching.
     */
    fun start(
        pin: String?,
        host: String,
        listening: Boolean,
        wifiDirect: Boolean,
        localNetwork: Network? = null,
        port: Int = PORT,
        acceptNew: Boolean = true
    ) {
        val target = Target(host, listening, wifiDirect, localNetwork, port = port)
        privateAddress(host)
        if (current?.let {
                it.introduction == (pin == null) && (pin == null || it.peer == pin) &&
                    it.target == target && it.acceptNew == acceptNew
            } == true) return
        checkPeer(pin)
        stop()
        val attempt = Attempt(pin, target, acceptNew)
        current = attempt
        update("connecting", "")
        network.execute { connect(attempt) }
    }

    @Synchronized
    fun startBluetooth(pin: String?, link: WeshBleTransport.Link, acceptNew: Boolean = true) {
        checkPeer(pin)
        stop()
        val attempt = Attempt(pin, Target("", link.owner, false, null, link), acceptNew)
        current = attempt
        update("connecting", "")
        network.execute { connect(attempt) }
    }

    /** A null pin starts an introduction, which only becomes a contact after both people confirm the code. */
    private fun checkPeer(pin: String?) {
        if (pin == null) return
        require(store.contacts().none { it.fingerprint == pin && it.blocked }) { "El contacto está bloqueado." }
        require(localIdentity().first != pin) { "Usa la huella del otro teléfono." }
    }

    /** The person on this phone compared the six digits. Ignored when no code is showing. */
    fun confirmPairing(accepted: Boolean): Boolean = current?.pairing?.complete(accepted) == true

    /**
     * WESH Live: writes a call packet to [peer] if this engine holds a wesh/2 session with it. Over
     * Bluetooth only signals and Opus audio go out: raw audio and video do not fit there.
     */
    fun callSend(peer: String, packet: WeshPacket): Boolean {
        val attempt = current ?: return false
        val session = attempt.session ?: return false
        if (attempt.peer != peer || !session.nexus) return false
        if (attempt.target.ble != null && (packet is WeshPacket.CallAudio || packet is WeshPacket.CallVideo)) return false
        return runCatching { session.write(packet); true }.getOrDefault(false)
    }

    /** Whether this engine could carry a call with [peer] now: Wi-Fi, Wi-Fi Direct or Bluetooth. */
    fun canCall(peer: String): Boolean {
        val attempt = current ?: return false
        val session = attempt.session ?: return false
        return attempt.peer == peer && session.nexus
    }

    /** Whether the session with [peer] runs over Bluetooth, where calls need Opus. */
    fun callOverBluetooth(peer: String): Boolean = current?.let { it.peer == peer && it.target.ble != null } == true

    /** Tells the peer of the current wesh/2 session that this person is or stopped typing. */
    fun typing(peer: String, active: Boolean): Boolean {
        val attempt = current ?: return false
        val session = attempt.session ?: return false
        if (attempt.peer != peer || !session.nexus) return false
        if (outbound.isShutdown) return false
        outbound.execute { runCatching { if (attempt.session === session) session.write(WeshPacket.Typing(active)) } }
        return true
    }

    fun flush() { if (!outbound.isShutdown) runCatching { outbound.execute(::pump) } }

    private fun privateAddress(host: String): InetAddress {
        val octets = host.split('.').map { it.toIntOrNull() ?: -1 }
        require(octets.size == 4 && octets.all { it in 0..255 } && octets.joinToString(".") == host) {
            "Introduce una dirección IPv4 local."
        }
        val address = InetAddress.getByAddress(octets.map(Int::toByte).toByteArray())
        require(address.isSiteLocalAddress || address.isLinkLocalAddress) { "Usa una dirección IPv4 privada." }
        return address
    }

    fun localIdentity(): Pair<String, String> =
        WeshDatabase(context.applicationContext).use { helper ->
            helper.readableDatabase.rawQuery("SELECT fingerprint, display_name FROM local_identity WHERE singleton=1", null)
                .use { row ->
                    check(row.moveToFirst()) { "Abre tu perfil antes de conectar." }
                    row.getString(0) to row.getString(1)
                }
        }

    private fun connect(attempt: Attempt) {
        if (current !== attempt) return
        try {
            if (attempt.target.wifiDirect && WifiDirectLink.state?.host != attempt.target.host) {
                synchronized(this) { if (current === attempt) { stop(); update("idle", "Se cerró el grupo Wi-Fi Direct.") } }
                return
            }
            val tls = attempt.tls
            val host = attempt.target.host
            val socket = if (attempt.target.ble != null) {
                val link = attempt.target.ble
                val tunnel = WeshStreamTunnel(link.input, link.output, link)
                synchronized(this) {
                    if (current !== attempt) { close(tunnel); return }
                    attempt.tunnel = tunnel
                }
                tls.overSocket(tunnel.socket, !link.owner)
            } else if (attempt.target.listening) {
                val server = tls.listen(attempt.target.port, privateAddress(host))
                synchronized(this) {
                    if (current !== attempt) { close(server); return }
                    attempt.server = server
                    update("listening", "")
                }
                server.soTimeout = 45000
                tls.accept(server)
            } else tls.connect(host, attempt.target.port, attempt.target.network)
            synchronized(this) {
                if (current !== attempt) { close(socket); return }
                attempt.socket = socket
            }
            exchange(attempt, socket, tls)
        } catch (_: Exception) {
            synchronized(this) {
                if (current === attempt) {
                    reconnects.incrementAndGet()
                    update("retrying", "")
                }
            }
        } finally {
            attempt.peer?.let { peer -> runCatching { swarm.forget(peer) } }
            attempt.session = null
            close(attempt.socket)
            close(attempt.server)
            close(attempt.tunnel)
            attempt.tunnel = null
            attempt.socket = null
            attempt.server = null
        }
        synchronized(this) {
            if (current === attempt && attempt.target.ble != null) {
                stop()
                update("idle", "Se cerró el enlace Bluetooth. Los mensajes pendientes siguen guardados.")
            } else if (current === attempt) {
                attempt.retryAfter = if (attempt.retryAfter == 0L) 1 else (attempt.retryAfter * 2).coerceAtMost(16)
                network.schedule({ connect(attempt) }, attempt.retryAfter, TimeUnit.SECONDS)
            }
        }
    }

    private fun exchange(attempt: Attempt, socket: SSLSocket, tls: WeshTls) {
        socket.soTimeout = 35000
        val input = DataInputStream(socket.inputStream.buffered())
        val session = Session(socket, DataOutputStream(socket.outputStream.buffered()))
        val self = localIdentity()
        session.write(WeshPacket.Hello(self.second))
        val remote = WeshWire.read(input) as? WeshPacket.Hello ?: throw IOException("Missing hello")
        val identity = tls.peerFingerprint(socket)
        if (attempt.introduction) {
            val known = store.contacts().firstOrNull { it.fingerprint == identity }
            if (known?.blocked == true || identity == self.first) throw IOException("Peer not allowed")
            if (known == null && !attempt.acceptNew) throw IOException("Not accepting new contacts")
            // A stored contact proves itself through TLS. A new identity has to pass WESH Pair 1.
            if (known == null && !pair(attempt, session, socket, input, self.first, identity, remote.alias)) return
        }
        synchronized(this) {
            if (current !== attempt) return
            if (attempt.introduction) attempt.peer = identity
            store.trust(identity, tls.peerPublicKey(socket), remote.alias)
            attempt.session = session
            attempt.retryAfter = 0L
            update("authenticated", "")
        }
        socket.soTimeout = 35000
        onMessage(identity)
        if (session.nexus) session.write(WeshPacket.PresenceKey(presence.localSecret()))
        if (session.mesh) {
            relay.encountered(identity)
            flush()
        }
        var window = SystemClock.elapsedRealtime()
        var frames = 0
        while (current === attempt) {
            val packet = WeshWire.read(input)
            val now = SystemClock.elapsedRealtime()
            if (now - window >= 5000) {
                window = now
                frames = 0
            }
            if (++frames > 400) throw IOException("Frame rate exceeded")
            receivedFrames.incrementAndGet()
            if (current !== attempt) return
            when (packet) {
                is WeshPacket.Message -> {
                    var fresh = false
                    if (!store.receive(identity, packet.id, packet.body) { _, _ -> fresh = true }) throw IOException("Rejected message")
                    session.write(WeshPacket.Receipt(packet.id))
                    submittedFrames.incrementAndGet()
                    onMessage(identity)
                    if (fresh) notifyIncoming(identity, packet.body)
                }
                is WeshPacket.Reply -> {
                    if (!session.nexus) throw IOException("Content not negotiated")
                    var fresh = false
                    if (!store.receive(identity, packet.id, packet.body, packet.target) { _, _ -> fresh = true }) throw IOException("Rejected message")
                    session.write(WeshPacket.Receipt(packet.id))
                    submittedFrames.incrementAndGet()
                    onMessage(identity)
                    if (fresh) notifyIncoming(identity, packet.body)
                }
                is WeshPacket.ContentAction -> {
                    if (!session.nexus) throw IOException("Content not negotiated")
                    // Anything this phone cannot apply is answered "not applied"; it never ends the session.
                    val applied = runCatching { content.apply(identity, packet) }.getOrDefault(false)
                    session.write(WeshPacket.ContentAck(packet.id, applied))
                    if (applied) onMessage(identity)
                }
                is WeshPacket.CallSignal -> {
                    if (!session.nexus) throw IOException("Live not negotiated")
                    WeshCall.onSignal(context, store, identity, packet)
                }
                is WeshPacket.CallAudio -> {
                    if (!session.nexus) throw IOException("Live not negotiated")
                    WeshCall.onAudio(identity, packet)
                }
                is WeshPacket.CallVideo -> {
                    if (!session.nexus) throw IOException("Live not negotiated")
                    WeshCall.onVideo(identity, packet)
                }
                is WeshPacket.CallOpus -> {
                    if (!session.nexus) throw IOException("Live not negotiated")
                    WeshCall.onOpus(identity, packet)
                }
                is WeshPacket.Typing -> {
                    if (!session.nexus) throw IOException("Content not negotiated")
                    WeshTyping.received(identity, packet.active)
                }
                is WeshPacket.ContentAck -> {
                    if (!session.nexus) throw IOException("Content not negotiated")
                    content.acknowledge(identity, packet.id, packet.applied)
                    session.contentSent.remove(packet.id)
                    onMessage(identity)
                }
                is WeshPacket.Receipt -> {
                    com.wesh.app.nexus.MediaSendProgress.shared.forget(packet.id)
                    if (store.acknowledge(identity, packet.id)) { relay.delivered(packet.id); onMessage(identity) }
                }
                is WeshPacket.RelayCard -> {
                    if (!session.mesh) throw IOException("Relay not negotiated")
                    relay.remember(identity, packet.encoded)
                    session.remoteWilling = packet.willing
                    flush()
                }
                is WeshPacket.Relay -> {
                    if (!session.mesh) throw IOException("Relay not negotiated")
                    runCatching { relay.accept(packet.encoded, packet.remaining, onMessage, identity) }.getOrNull()?.let {
                        session.write(WeshPacket.RelayAck(it))
                    }
                }
                is WeshPacket.MeshRelay -> {
                    if (!session.nexus) throw IOException("Mesh not negotiated")
                    runCatching { relay.accept(packet.encoded, packet.remaining, onMessage, identity, packet.copies) }
                        .getOrNull()?.let { session.write(WeshPacket.RelayAck(it)) }
                }
                is WeshPacket.MeshQuery -> {
                    if (!session.nexus) throw IOException("Mesh not negotiated")
                    session.write(WeshPacket.MeshVector(relay.answer(packet.destinations)))
                }
                is WeshPacket.MeshVector -> {
                    if (!session.nexus) throw IOException("Mesh not negotiated")
                    session.vector = (session.vector.orEmpty() + packet.entries.mapValues { it.value / 255.0 })
                    relay.learn(identity, packet.entries)
                    flush()
                }
                is WeshPacket.RelayAck -> {
                    if (!session.mesh) throw IOException("Relay not negotiated")
                    session.sent.remove(packet.id)?.let { relay.forwarded(packet.id, identity, it) }
                }
                is WeshPacket.PresenceKey -> {
                    if (!session.nexus) throw IOException("Presence not negotiated")
                    presence.remember(identity, packet.secret)
                }
                is WeshPacket.MediaOffer -> {
                    if (!session.nexus) throw IOException("Media not negotiated")
                    when (val answer = media.incoming(identity, packet)) {
                        ChatMedia.Incoming.Complete -> session.write(WeshPacket.Receipt(packet.id))
                        ChatMedia.Incoming.Refused -> session.write(WeshPacket.MediaRefused(packet.id))
                        ChatMedia.Incoming.Paused -> session.inboxes.remove(packet.id)
                        is ChatMedia.Incoming.Receiving -> {
                            if (session.inboxes.putIfAbsent(packet.id, answer.inbox) == null) onMessage(identity)
                            pull(session, identity, packet.id)
                        }
                    }
                }
                is WeshPacket.MediaRequest -> {
                    if (!session.nexus) throw IOException("Media not negotiated")
                    if (media.withdrawn(identity, packet.id)) {
                        session.write(WeshPacket.MediaRefused(packet.id))
                        continue
                    }
                    for (index in packet.indexes) {
                        val data = media.chunk(identity, packet.id, index) ?: throw IOException("Unknown chunk")
                        session.write(WeshPacket.MediaChunk(packet.id, index, data))
                        submittedFrames.incrementAndGet()
                    }
                    if (com.wesh.app.nexus.MediaSendProgress.shared.served(packet.id, packet.indexes)) onMessage(identity)
                }
                is WeshPacket.MediaChunk -> {
                    if (!session.nexus) throw IOException("Media not negotiated")
                    val inbox = session.inboxes[packet.id]
                        ?: if (media.halted(identity, packet.id)) continue else throw IOException("Unexpected chunk")
                    if (!inbox.accept(packet.index, packet.data.size)) throw IOException("Unexpected chunk")
                    media.store(identity, packet.id, packet.index, packet.data, inbox.bitmap())
                    if (!inbox.complete) {
                        if (inbox.received % 16 == 0) onMessage(identity)
                        pull(session, identity, packet.id)
                    } else when (media.finish(identity, packet.id)) {
                        ChatMedia.Finish.DELIVERED -> {
                            session.inboxes.remove(packet.id)
                            session.write(WeshPacket.Receipt(packet.id))
                            onMessage(identity)
                            notifyIncoming(identity, inbox.descriptor.mime.let { mime ->
                                when {
                                    mime == WeshVoiceNote.MIME -> "Nota de voz o audio"
                                    mime.startsWith("image/") -> "Foto"
                                    mime.startsWith("video/") -> "Video"
                                    else -> "Archivo"
                                }
                            })
                        }
                        ChatMedia.Finish.RETRY -> {
                            inbox.discard()
                            pull(session, identity, packet.id)
                        }
                        ChatMedia.Finish.REFUSED -> {
                            session.inboxes.remove(packet.id)
                            session.write(WeshPacket.MediaRefused(packet.id))
                            onMessage(identity)
                        }
                    }
                }
                is WeshPacket.MediaRefused -> {
                    if (!session.nexus) throw IOException("Media not negotiated")
                    session.inboxes.remove(packet.id)
                    media.stopped(identity, packet.id)
                    onMessage(identity)
                }
                is WeshPacket.GroupUpdate -> {
                    if (!session.nexus) throw IOException("Groups not negotiated")
                    groups.applyUpdate(identity, packet)?.let {
                        session.write(WeshPacket.GroupUpdateAck(packet.group, it))
                        onMessage(identity)
                    }
                }
                is WeshPacket.GroupUpdateAck -> {
                    if (!session.nexus) throw IOException("Groups not negotiated")
                    groups.updateAcknowledged(identity, packet.group, packet.version)
                    session.groupSent.remove("u:${packet.group}")
                }
                is WeshPacket.GroupMessage -> {
                    if (!session.nexus) throw IOException("Groups not negotiated")
                    // A member who was just removed may still send; that is not an attack, so no disconnect.
                    var fresh = false
                    if (groups.receive(identity, packet) { fresh = true }) {
                        session.write(WeshPacket.GroupAck(packet.group, packet.id))
                        submittedFrames.incrementAndGet()
                        onMessage(identity)
                        if (fresh) runCatching { WeshMessageNotifier.incomingGroup(context, store, groups, packet.group, identity, packet.body) }
                    }
                }
                is WeshPacket.GroupFile -> {
                    if (!session.nexus) throw IOException("Groups not negotiated")
                    var fresh = false
                    if (groups.receiveFile(identity, packet, { fresh = true }) { db -> swarm.accept(db, packet) }) {
                        session.write(WeshPacket.GroupAck(packet.group, packet.id))
                        submittedFrames.incrementAndGet()
                        onMessage(identity)
                        if (fresh) runCatching {
                            WeshMessageNotifier.incomingGroup(context, store, groups, packet.group, identity, "Archivo: ${packet.name}")
                        }
                        flush()
                    }
                }
                is WeshPacket.ZoneHave -> {
                    if (!session.nexus) throw IOException("Zones not negotiated")
                    if (!zones.shares(packet.zone, identity)) continue
                    val batch = zones.missing(packet.zone, packet.vector)
                    if (batch.isNotEmpty()) session.write(WeshPacket.ZoneOps(packet.zone, batch.map { it.bytes }))
                    announceZone(session, packet.zone)
                }
                is WeshPacket.ZoneOps -> {
                    if (!session.nexus) throw IOException("Zones not negotiated")
                    val fresh = zones.receive(packet.zone, identity, packet.ops)
                    if (fresh.isNotEmpty()) {
                        onMessage(identity)
                        announceZone(session, packet.zone)
                        fresh.mapNotNull { (it.action as? com.wesh.app.nexus.ZoneAction.Announce)?.let { a -> it.author to a.text } }
                            .lastOrNull()?.let { (author, text) ->
                                runCatching { WeshMessageNotifier.incomingGroup(context, store, groups, packet.zone, author, "Anuncio: $text") }
                            }
                    }
                }
                is WeshPacket.ZoneJoin -> {
                    if (!session.nexus) throw IOException("Zones not negotiated")
                    if (zones.onJoinRequest(identity, packet.zone)) {
                        onMessage(identity)
                        runCatching { WeshMessageNotifier.incomingGroup(context, store, groups, packet.zone, identity, "Pide entrar a la zona") }
                    }
                }
                is WeshPacket.SwarmHave -> {
                    if (!session.nexus) throw IOException("Swarm not negotiated")
                    if (!swarm.shared(identity, packet.root)) {
                        session.write(WeshPacket.SwarmRefused(packet.root))
                        continue
                    }
                    val hex = ChatSwarm.hex(packet.root)
                    val theirs = java.util.BitSet.valueOf(packet.bitmap)
                    swarm.planner(packet.root)?.let { planner ->
                        synchronized(planner) { planner.announce(identity, theirs) }
                        pullSwarm(session, identity, packet.root)
                    }
                    val chunks = swarm.manifest(packet.root)?.chunks
                    if (chunks != null && theirs.get(0, chunks).cardinality() < chunks) session.swarmPeerWants.add(hex)
                    else session.swarmPeerWants.remove(hex)
                    announceSwarm(session, identity, packet.root)
                }
                is WeshPacket.SwarmRequest -> {
                    if (!session.nexus) throw IOException("Swarm not negotiated")
                    if (!swarm.serves(identity, packet.root)) {
                        session.write(WeshPacket.SwarmRefused(packet.root))
                        continue
                    }
                    var missing = false
                    packet.indexes.forEach { index ->
                        val (data, proof) = swarm.chunk(packet.root, index) ?: run { missing = true; return@forEach }
                        session.write(WeshPacket.SwarmChunk(packet.root, index, data, proof))
                        submittedFrames.incrementAndGet()
                    }
                    // Asked for something this phone no longer holds: tell the peer what it does hold.
                    if (missing) {
                        session.swarmSent.remove(ChatSwarm.hex(packet.root))
                        announceSwarm(session, identity, packet.root)
                    }
                }
                is WeshPacket.SwarmChunk -> {
                    if (!session.nexus) throw IOException("Swarm not negotiated")
                    // Paused, complete or unknown here: late chunks are dropped quietly.
                    val planner = swarm.planner(packet.root) ?: continue
                    val manifest = swarm.manifest(packet.root) ?: continue
                    val valid = manifest.check(packet.index, packet.data, packet.proof)
                    val (outcome, bitmap, complete) = synchronized(planner) {
                        Triple(planner.received(identity, packet.index, valid), planner.bitmap(), planner.complete)
                    }
                    if (outcome == com.wesh.app.nexus.SwarmPlanner.Outcome.STORED) {
                        val done = swarm.store(packet.root, packet.index, packet.data, packet.proof, bitmap, complete)
                        if (done || synchronized(planner) { planner.received } % 16 == 0) onMessage(identity)
                    }
                    if (!complete) pullSwarm(session, identity, packet.root)
                }
                is WeshPacket.SwarmRefused -> {
                    if (!session.nexus) throw IOException("Swarm not negotiated")
                    swarm.planner(packet.root)?.let { synchronized(it) { it.forget(identity) } }
                    session.swarmPeerWants.remove(ChatSwarm.hex(packet.root))
                }
                is WeshPacket.GroupAck -> {
                    if (!session.nexus) throw IOException("Groups not negotiated")
                    session.groupSent.remove("m:${packet.id}")
                    if (groups.acknowledge(identity, packet.group, packet.id)) {
                        // A zone message handed over late: tell its time so it shows where it belongs.
                        groups.historyTime(identity, packet.group, packet.id)?.let { content.zoneTime(identity, packet.group, packet.id, it) }
                        onMessage(identity)
                    }
                }
                WeshPacket.Heartbeat -> Unit
                is WeshPacket.Hello,
                is WeshPacket.PairCommit,
                is WeshPacket.PairNonce,
                is WeshPacket.PairReveal,
                is WeshPacket.PairConfirm -> throw IOException("Unexpected ${packet::class.simpleName}")
            }
        }
    }

    /**
     * WESH Pair 1 inside an introduction session. The TLS client is the initiator. Returns true only
     * when both people pressed "Coinciden"; a rejection or timeout stops the attempt without retrying.
     */
    private fun pair(
        attempt: Attempt,
        session: Session,
        socket: SSLSocket,
        input: DataInputStream,
        self: String,
        peer: String,
        alias: String
    ): Boolean {
        if (!session.nexus) throw IOException("Pairing needs wesh/2")
        val role = if (socket.useClientMode) WeshPairing.Role.INITIATOR else WeshPairing.Role.RESPONDER
        val machine = WeshPairing.Session(role, self, peer)
        socket.soTimeout = (PAIRING_TIMEOUT_MS + 10_000).toInt()
        if (role == WeshPairing.Role.INITIATOR) session.write(machine.start().packet())
        while (machine.code == null) {
            val step = WeshWire.read(input).step() ?: throw IOException("Expected pairing step")
            if (step is WeshPairing.Step.Confirm) throw IOException("Confirmation before code")
            machine.receive(step)?.let { session.write(it.packet()) }
        }
        val decision = CompletableFuture<Boolean>()
        synchronized(this) {
            if (current !== attempt) return false
            attempt.pairing = decision
            code = WeshPairing.display(machine.code!!)
            peerAlias = alias
            peerFingerprint = peer
            update("pairing", "Comprueba que el código sea igual en los dos teléfonos.")
        }
        val accepted = try {
            decision.get(PAIRING_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (_: Exception) { false }
        session.write(machine.decide(accepted).packet())
        if (accepted) {
            val reply = WeshWire.read(input).step() as? WeshPairing.Step.Confirm ?: throw IOException("Expected confirmation")
            machine.receive(reply)
        }
        val verified = machine.outcome == WeshPairing.Outcome.VERIFIED
        synchronized(this) {
            attempt.pairing = null
            code = null
            peerAlias = null
            peerFingerprint = null
            if (!verified && current === attempt) {
                stop()
                update("idle", "No se agregó el contacto: el código no se confirmó en los dos teléfonos.")
            }
        }
        return verified
    }

    private fun WeshPairing.Step.packet(): WeshPacket = when (this) {
        is WeshPairing.Step.Commit -> WeshPacket.PairCommit(commitment)
        is WeshPairing.Step.Nonce -> WeshPacket.PairNonce(nonce)
        is WeshPairing.Step.Reveal -> WeshPacket.PairReveal(nonce)
        is WeshPairing.Step.Confirm -> WeshPacket.PairConfirm(accepted)
    }

    private fun WeshPacket.step(): WeshPairing.Step? = when (this) {
        is WeshPacket.PairCommit -> WeshPairing.Step.Commit(commitment)
        is WeshPacket.PairNonce -> WeshPairing.Step.Nonce(nonce)
        is WeshPacket.PairReveal -> WeshPairing.Step.Reveal(nonce)
        is WeshPacket.PairConfirm -> WeshPairing.Step.Confirm(accepted)
        else -> null
    }

    /** Chats 2.0: a notice for a new message, unless WESH is on screen or the chat is muted. */
    private fun notifyIncoming(peer: String, body: String) {
        val preview = if (WeshZoneShare.decode(body) != null) "Te compartió una zona" else body
        // Notes kept in step between the person's own devices arrive quietly; everything else notifies.
        val quiet = when (com.wesh.app.nexus.EverywhereSync.parse(body)) {
            is com.wesh.app.nexus.EverywhereMessage.Note, is com.wesh.app.nexus.EverywhereMessage.NoteRemoved -> true
            else -> false
        }
        if (!quiet) runCatching { WeshMessageNotifier.incoming(context, store, peer, preview) }
        // WESH Link: answered only if this phone's owner turned the gateway on for this contact.
        runCatching { ChatLink.onIncoming(context, store, media, peer, body) }
        // WESH Everywhere: notes from a device this phone's owner marked as their own.
        runCatching { ChatEverywhere.onIncoming(store, peer, body) }
    }

    private fun pump() {
        val attempt = current ?: return
        val session = attempt.session ?: return
        val peer = attempt.peer ?: return
        // Temporary messages whose time ran out leave this phone even while nobody has the chat open.
        runCatching { if (content.expire().isNotEmpty()) onMessage(peer) }
        try {
            if (attempt.target.wifiDirect && WifiDirectLink.state?.host != attempt.target.host) {
                close(session.socket)
                return
            }
            session.write(WeshPacket.Heartbeat)
            submittedFrames.incrementAndGet()
            store.pending(peer).forEach {
                if (current !== attempt || attempt.session !== session) return
                if (it.media != null) {
                    // Files need wesh/2; older peers keep them queued.
                    if (session.nexus) media.offer(peer, it.id)?.let(session::write) ?: return@forEach
                    else return@forEach
                } else if (session.nexus && it.replyTo != null) session.write(WeshPacket.Reply(it.id, it.replyTo, it.body))
                else session.write(WeshPacket.Message(it.id, it.body))
                submittedFrames.incrementAndGet()
            }
            if (session.nexus) {
                content.pending(peer).forEach {
                    if (current !== attempt || attempt.session !== session) return
                    if (session.contentSent.add(it.id)) { session.write(it); submittedFrames.incrementAndGet() }
                }
                groups.pendingUpdates(peer).forEach {
                    if (current !== attempt || attempt.session !== session) return
                    if (session.groupSent.add("u:${it.group}")) session.write(it)
                }
                groups.pendingMessages(peer).forEach {
                    if (current !== attempt || attempt.session !== session) return
                    val id = when (it) { is WeshPacket.GroupMessage -> it.id; is WeshPacket.GroupFile -> it.id; else -> return@forEach }
                    if (session.groupSent.add("m:$id")) { session.write(it); submittedFrames.incrementAndGet() }
                }
                // WESH Swarm 1: ask members about files still downloading, and keep pulling.
                swarm.wantedFrom(peer).forEach { root ->
                    if (current !== attempt || attempt.session !== session) return
                    if (session.swarmAsked.add(ChatSwarm.hex(root))) announceSwarm(session, peer, root)
                    else pullSwarm(session, peer, root)
                }
                // WESH Zones 2.0: ask the creator to let us in, and keep shared logs in step.
                zones.joinsFor(peer).forEach { zone ->
                    if (current !== attempt || attempt.session !== session) return
                    session.write(WeshPacket.ZoneJoin(zone))
                    zones.joinSent(zone)
                }
                zones.sharedWith(peer).forEach { zone ->
                    if (current !== attempt || attempt.session !== session) return
                    announceZone(session, zone)
                    // Members who joined later get this phone's own earlier messages, once per session.
                    if (session.zoneHistory.add(zone) && runCatching { groups.queueHistory(peer, zone) }.getOrDefault(0) > 0)
                        groups.pendingMessages(peer).forEach {
                            if (current !== attempt || attempt.session !== session) return
                            val id = (it as? WeshPacket.GroupMessage)?.id ?: return@forEach
                            if (session.groupSent.add("m:$id")) { session.write(it); submittedFrames.incrementAndGet() }
                        }
                }
                // Delta: a peer still downloading hears about new chunks here, and only about changes.
                session.swarmPeerWants.forEach { hex ->
                    if (current !== attempt || attempt.session !== session) return
                    ChatSwarm.parse(hex)?.let { root -> announceSwarm(session, peer, root) }
                }
            }
            if (session.mesh) {
                val enabled = relay.enabled()
                if (session.announced != enabled) {
                    session.write(WeshPacket.RelayCard(relay.card(), enabled))
                    session.announced = enabled
                }
                relay.prepare(peer)
                if (session.nexus && session.remoteWilling) {
                    // Ask once per recipient how likely the peer is to meet them before handing it copies.
                    val questions = relay.questions(peer).filter { session.asked.add(it) }
                    if (questions.isNotEmpty()) session.write(WeshPacket.MeshQuery(questions))
                }
                relay.outgoing(peer, session.remoteWilling, if (session.nexus) session.vector else null).forEach {
                    if (current !== attempt || attempt.session !== session) return
                    if (session.sent.putIfAbsent(it.entry.id, it.copies) != null) return@forEach
                    session.write(if (session.nexus) WeshPacket.MeshRelay(it.entry.encoded, it.entry.remainingHops - 1, it.copies)
                        else WeshPacket.Relay(it.entry.encoded, it.entry.remainingHops - 1))
                }
            }
        } catch (_: Exception) {
            close(session.socket)
        }
    }

    /**
     * Tells [peer] which chunks of [root] this phone can send, only if that changed since the last
     * time. A phone that does not share copies sends an empty bitmap, which only asks.
     */
    private fun announceZone(session: Session, zone: String) {
        val vector = zones.announcement(zone)
        if (session.zoneSent[zone] == vector) return
        session.zoneSent[zone] = vector
        session.write(WeshPacket.ZoneHave(zone, vector))
    }

    private fun announceSwarm(session: Session, peer: String, root: ByteArray) {
        val mine = if (swarm.serves(peer, root)) swarm.bitmap(root) else ByteArray(0)
        val hex = ChatSwarm.hex(root)
        val message = com.wesh.app.nexus.SwarmDelta.announcement(mine, session.swarmSent[hex]) ?: return
        session.swarmSent[hex] = message
        session.write(WeshPacket.SwarmHave(root, message))
        submittedFrames.incrementAndGet()
    }

    /** Up to eight chunk requests in flight per device for one group file. */
    private fun pullSwarm(session: Session, peer: String, root: ByteArray) {
        val planner = swarm.planner(root) ?: return
        val wanted = synchronized(planner) { planner.next(peer) }
        if (wanted.isNotEmpty()) session.write(WeshPacket.SwarmRequest(root, wanted))
    }

    /** Keeps up to eight chunk requests in flight for one file. */
    private fun pull(session: Session, peer: String, id: String) {
        if (!media.wanted(peer, id)) {
            // Paused or cancelled on this phone: stop asking. A cancel is announced so the sender stops too.
            if (session.inboxes.remove(id) != null && !media.paused(peer, id)) session.write(WeshPacket.MediaRefused(id))
            return
        }
        val wanted = session.inboxes[id]?.next().orEmpty()
        if (wanted.isNotEmpty()) session.write(WeshPacket.MediaRequest(id, wanted))
    }

    @Synchronized
    fun stop() {
        val attempt = current
        current = null
        attempt?.pairing?.complete(false)
        // Closing a TLS socket sends close_notify, which is network I/O: Android kills the app
        // with NetworkOnMainThreadException when stop() runs from Activity.onStop.
        val resources = listOf(attempt?.socket, attempt?.server, attempt?.tunnel, attempt?.target?.ble)
        if (resources.any { it != null }) closer.execute { resources.forEach(::close) }
        update("idle", "")
    }

    private fun close(resource: Closeable?) {
        try { resource?.close() } catch (_: IOException) { } catch (_: RuntimeException) { }
    }


    /** True when the current attempt is the radar's open listener for new introductions, not a chosen contact. */
    @Synchronized
    fun waitingForIntroductions(): Boolean = current?.let { it.introduction && it.target.listening } ?: false

    /** Kind of link the current session uses, for the planner: lan, direct, ble or null. */
    @Synchronized
    fun route(): String? = current?.target?.let { if (it.ble != null) "ble" else if (it.wifiDirect) "direct" else "lan" }

    @Synchronized
    fun state() = WeshSessionState(status, detail, current?.peer, code, peerAlias, peerFingerprint)

    private fun update(next: String, description: String) {
        status = next
        detail = description
        onState(state())
    }

    override fun close() {
        stop()
        outbound.shutdownNow()
        network.shutdownNow()
        Executors.newSingleThreadExecutor().also { cleanup ->
            cleanup.execute {
                outbound.awaitTermination(45, TimeUnit.SECONDS)
                network.awaitTermination(45, TimeUnit.SECONDS)
                relay.close()
                presence.close()
                store.close()
            }
            cleanup.shutdown()
        }
    }
}
