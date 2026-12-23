package com.wesh.app

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import com.wesh.app.nexus.Merkle
import com.wesh.app.nexus.SwarmLimits
import com.wesh.app.nexus.SwarmManifest
import com.wesh.app.nexus.SwarmPlanner
import java.io.DataInputStream
import java.io.File
import java.io.InputStream
import java.util.BitSet

/**
 * Group files (WESH Swarm 1, Air 1 and Network Memory, WESH NEXT Block D).
 *
 * A file shared in a group is stored once per phone, named by the Merkle root of its chunks. Each
 * chunk is sealed with the Keystore key together with its inclusion proof, so any member that holds
 * it can pass it on and the receiver can check it against the root. A phone only serves a file to a
 * peer who is a member of a group the file was shared in, and only when it shares copies in that
 * group or posted the file itself.
 */
internal class ChatSwarm(context: Context, private val chats: ChatStore, private val groups: ChatGroups, folder: String = "swarm") {
    private val dir = File(context.applicationContext.filesDir, folder)

    /** Splits [input] into chunks, seals them with their proofs and posts the file in [group]. */
    fun share(group: String, mime: String, name: String, input: InputStream): GroupSend {
        val staging = File(dir, "staging-" + java.util.UUID.randomUUID()).apply { mkdirs() }
        try {
            val leaves = ArrayList<ByteArray>()
            var size = 0L
            val buffer = ByteArray(SwarmLimits.CHUNK)
            while (true) {
                val read = fill(input, buffer)
                if (read <= 0) break
                size += read
                require(size <= SwarmLimits.MAX_SIZE) { "El archivo supera 25 MB." }
                val chunk = buffer.copyOf(read)
                leaves += Merkle.leaf(chunk)
                File(staging, "${leaves.size - 1}").writeBytes(chunk)
            }
            require(leaves.isNotEmpty()) { "El archivo está vacío." }
            val manifest = SwarmManifest(Merkle.root(leaves), size, mime, name)
            val hex = manifest.hex()
            return groups.send(group, name) { db, id ->
                val state = state(db, manifest.root)
                if (state != "complete") {
                    if (state == null) insert(db, manifest, "complete", null)
                    val folder = File(dir, hex).apply { mkdirs() }
                    for (i in 0 until manifest.chunks) {
                        File(folder, "$i").writeBytes(seal(db, hex, i, File(staging, "$i").readBytes(), Merkle.proof(leaves, i)))
                    }
                    db.update("swarm_content", ContentValues().apply { put("state", "complete"); putNull("have") },
                        "hex(root) = ?", arrayOf(key(manifest.root)))
                    synchronized(planners) { planners.remove(hex) }
                }
                share(db, group, id, manifest.root)
            }
        } finally {
            staging.deleteRecursively()
        }
    }

    /**
     * Records a file announced in a group message, inside the message's transaction. Returns false
     * when this phone already holds a different file under the same root. A file that does not fit
     * the space limits is kept as paused, so the person can free space and start it.
     */
    fun accept(db: SQLiteDatabase, packet: WeshPacket.GroupFile): Boolean {
        val manifest = runCatching { SwarmManifest(packet.root, packet.size, packet.mime, packet.name) }.getOrNull() ?: return false
        val known = db.rawQuery("SELECT size, mime FROM swarm_content WHERE hex(root) = ?", arrayOf(key(packet.root))).use {
            if (it.moveToFirst()) it.getLong(0) to it.getString(1) else null
        }
        if (known != null) {
            if (known.first != packet.size || known.second != packet.mime) return false
        } else {
            insert(db, manifest, if (roomFor(db, packet.size)) "receiving" else "paused", BitSet().toByteArray())
        }
        share(db, packet.group, packet.id, packet.root)
        return true
    }

    /** Files this phone still wants that [peer] may hold: shared in a group where both are members. */
    fun wantedFrom(peer: String): List<ByteArray> = chats.storage.readableDatabase.rawQuery(
        """SELECT DISTINCT c.root FROM swarm_content c
            JOIN swarm_shares s ON s.root = c.root
            JOIN chat_groups g ON g.id = s.group_id AND g.active = 1
            JOIN group_members m ON m.group_id = g.id AND m.fingerprint = ? AND m.member = 1
            WHERE c.state = 'receiving' ORDER BY c.created_at_ms LIMIT 16""",
        arrayOf(peer)
    ).use { c -> buildList { while (c.moveToNext()) add(c.getBlob(0)) } }

    /**
     * True when this phone may send chunks of [root] to [peer]: the file was shared in a group where
     * both are members, and this phone posted it or shares copies in that group.
     */
    fun serves(peer: String, root: ByteArray): Boolean = chats.storage.readableDatabase.rawQuery(
        """SELECT 1 FROM swarm_shares s
            JOIN chat_groups g ON g.id = s.group_id AND g.active = 1
            JOIN group_members m ON m.group_id = g.id AND m.fingerprint = ? AND m.member = 1
            JOIN group_messages x ON x.group_id = s.group_id AND x.id = s.message_id
            WHERE hex(s.root) = ? AND (g.serve_copies = 1 OR x.direction = 'outgoing') LIMIT 1""",
        arrayOf(peer, key(root))
    ).use { it.moveToFirst() }

    /** True when [peer] may ask about [root] at all: it was shared in a group where both are members. */
    fun shared(peer: String, root: ByteArray): Boolean = chats.storage.readableDatabase.rawQuery(
        """SELECT 1 FROM swarm_shares s
            JOIN chat_groups g ON g.id = s.group_id AND g.active = 1
            JOIN group_members m ON m.group_id = g.id AND m.fingerprint = ? AND m.member = 1
            WHERE hex(s.root) = ? LIMIT 1""",
        arrayOf(peer, key(root))
    ).use { it.moveToFirst() }

    fun manifest(root: ByteArray): SwarmManifest? = row(root)?.let { SwarmManifest(root, it.size, it.mime, "archivo") }

    /** Which chunks are here. A complete file has every bit set. */
    fun bitmap(root: ByteArray): ByteArray {
        val row = row(root) ?: return ByteArray(0)
        return when (row.state) {
            "complete" -> BitSet().apply { set(0, SwarmLimits.chunks(row.size)) }.toByteArray()
            else -> row.have ?: ByteArray(0)
        }
    }

    /** The planner of a download in progress, shared by every session. Null unless still receiving. */
    fun planner(root: ByteArray): SwarmPlanner? {
        val row = row(root)?.takeIf { it.state == "receiving" } ?: return null
        val hex = hex(root)
        return synchronized(planners) {
            planners.getOrPut(hex) { SwarmPlanner(SwarmLimits.chunks(row.size), BitSet.valueOf(row.have ?: ByteArray(0))) }
        }
    }

    /** Releases what [peer] was asked for in every download, when its session ends. */
    fun forget(peer: String) = synchronized(planners) { planners.values.forEach { it.forget(peer) } }

    /** One stored chunk with its proof, or null when it is not here. */
    fun chunk(root: ByteArray, index: Int): Pair<ByteArray, List<ByteArray>>? {
        val row = row(root) ?: return null
        if (index !in 0 until SwarmLimits.chunks(row.size)) return null
        if (row.state != "complete" && !BitSet.valueOf(row.have ?: ByteArray(0))[index]) return null
        val hex = hex(root)
        val file = File(File(dir, hex), "$index").takeIf(File::isFile) ?: return null
        val payload = runCatching { ChatCipher.decrypt(file.readBytes(), SCOPE, hex, "chunk:$index") }.getOrNull() ?: return null
        return unpack(payload)
    }

    /** Seals one checked chunk and records it. Returns true when the file is now complete. */
    fun store(root: ByteArray, index: Int, data: ByteArray, proof: List<ByteArray>, have: ByteArray, complete: Boolean): Boolean =
        chats.write { db ->
            val hex = hex(root)
            if (state(db, root) != "receiving") return@write false
            File(File(dir, hex).apply { mkdirs() }, "$index").writeBytes(seal(db, hex, index, data, proof))
            val values = ContentValues()
            if (complete) { values.put("state", "complete"); values.putNull("have") } else values.put("have", have)
            db.update("swarm_content", values, "hex(root) = ? AND state = 'receiving'", arrayOf(key(root)))
            if (complete) synchronized(planners) { planners.remove(hex) }
            complete
        }

    /** Groups that show [root], to refresh their chats. */
    fun groupsOf(root: ByteArray): List<String> = chats.storage.readableDatabase.rawQuery(
        "SELECT DISTINCT group_id FROM swarm_shares WHERE hex(root) = ?", arrayOf(key(root))
    ).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }

    /** Pauses or resumes a download. Resuming checks the space limits again. */
    fun pause(rootHex: String, paused: Boolean): Boolean = chats.write { db ->
        val root = parse(rootHex) ?: return@write false
        if (!paused && state(db, root) == "paused" && !roomFor(db, size(db, root))) error("No hay espacio para este archivo en WESH.")
        val changed = db.update("swarm_content", ContentValues().apply { put("state", if (paused) "paused" else "receiving") },
            "hex(root) = ? AND state = ?", arrayOf(key(root), if (paused) "receiving" else "paused")) > 0
        if (changed) synchronized(planners) { planners.remove(rootHex) }
        changed
    }

    /**
     * Frees the space a group file takes on this phone. The message stays and the file can be
     * downloaded again from any member who still shares a copy.
     */
    fun release(rootHex: String): Boolean = chats.write { db ->
        val root = parse(rootHex) ?: return@write false
        val changed = db.update("swarm_content", ContentValues().apply { put("state", "paused"); put("have", BitSet().toByteArray()) },
            "hex(root) = ?", arrayOf(key(root))) > 0
        if (changed) {
            File(dir, rootHex).deleteRecursively()
            synchronized(planners) { planners.remove(rootHex) }
        }
        changed
    }

    /** Decrypts a complete group file into [target]. Returns its type and the name it was posted with. */
    fun export(group: String, messageId: String, target: File): Pair<String, String>? {
        val db = chats.storage.readableDatabase
        val root = db.rawQuery("SELECT root FROM swarm_shares WHERE group_id = ? AND message_id = ?", arrayOf(group, messageId))
            .use { if (it.moveToFirst()) it.getBlob(0) else null } ?: return null
        val row = row(root)?.takeIf { it.state == "complete" } ?: return null
        val name = groups.messages(group).firstOrNull { it.id == messageId }?.body ?: return null
        val manifest = SwarmManifest(root, row.size, row.mime, "archivo")
        target.outputStream().use { out ->
            for (i in 0 until manifest.chunks) {
                val (data, proof) = chunk(root, i) ?: return null
                // A chunk damaged on this phone never reaches the exported file.
                if (!manifest.check(i, data, proof)) return null
                out.write(data)
            }
        }
        return row.mime to name
    }

    /** Removes files that no message refers to any more, with their chunks. */
    fun sweep() = chats.write { db ->
        val orphans = db.rawQuery("SELECT root FROM swarm_content WHERE root NOT IN (SELECT root FROM swarm_shares)", null)
            .use { c -> buildList { while (c.moveToNext()) add(c.getBlob(0)) } }
        orphans.forEach { root ->
            db.delete("swarm_content", "hex(root) = ?", arrayOf(key(root)))
            File(dir, hex(root)).deleteRecursively()
            synchronized(planners) { planners.remove(hex(root)) }
        }
        orphans.size
    }

    private class Row(val mime: String, val size: Long, val have: ByteArray?, val state: String)

    private fun row(root: ByteArray): Row? = chats.storage.readableDatabase.rawQuery(
        "SELECT mime, size, have, state FROM swarm_content WHERE hex(root) = ?", arrayOf(key(root))
    ).use { if (it.moveToFirst()) Row(it.getString(0), it.getLong(1), if (it.isNull(2)) null else it.getBlob(2), it.getString(3)) else null }

    private fun state(db: SQLiteDatabase, root: ByteArray): String? =
        db.rawQuery("SELECT state FROM swarm_content WHERE hex(root) = ?", arrayOf(key(root))).use { if (it.moveToFirst()) it.getString(0) else null }

    private fun size(db: SQLiteDatabase, root: ByteArray): Long =
        db.rawQuery("SELECT size FROM swarm_content WHERE hex(root) = ?", arrayOf(key(root))).use { if (it.moveToFirst()) it.getLong(0) else 0L }

    private fun insert(db: SQLiteDatabase, manifest: SwarmManifest, state: String, have: ByteArray?) {
        db.insertOrThrow("swarm_content", null, ContentValues().apply {
            put("root", manifest.root)
            put("mime", manifest.mime)
            put("name", ChatCipher.encrypt(db, manifest.name.encodeToByteArray(), SCOPE, manifest.hex(), "swarm-name"))
            put("size", manifest.size)
            if (have != null) put("have", have)
            put("state", state)
            put("created_at_ms", System.currentTimeMillis())
        })
    }

    private fun share(db: SQLiteDatabase, group: String, id: String, root: ByteArray) {
        db.insertWithOnConflict("swarm_shares", null, ContentValues().apply {
            put("group_id", group)
            put("message_id", id)
            put("root", root)
        }, SQLiteDatabase.CONFLICT_IGNORE)
    }

    /** Group files: 300 MB in total on this phone, and 100 MB of free space left over. */
    private fun roomFor(db: SQLiteDatabase, size: Long): Boolean {
        val used = db.rawQuery("SELECT COALESCE(SUM(size), 0) FROM swarm_content WHERE state IN ('receiving', 'complete')", null)
            .use { it.moveToFirst(); it.getLong(0) }
        return used + size <= TOTAL && dir.apply { mkdirs() }.usableSpace > size + RESERVE
    }

    private fun seal(db: SQLiteDatabase, hex: String, index: Int, data: ByteArray, proof: List<ByteArray>): ByteArray {
        val payload = java.io.ByteArrayOutputStream(1 + proof.size * 32 + data.size).apply {
            write(proof.size)
            proof.forEach(::write)
            write(data)
        }.toByteArray()
        return ChatCipher.encrypt(db, payload, SCOPE, hex, "chunk:$index")
    }

    private fun unpack(payload: ByteArray): Pair<ByteArray, List<ByteArray>>? = runCatching {
        val input = DataInputStream(payload.inputStream())
        val count = input.readUnsignedByte()
        require(count <= SwarmLimits.MAX_PROOF)
        val proof = List(count) { ByteArray(32).also(input::readFully) }
        input.readBytes() to proof
    }.getOrNull()

    private fun fill(input: InputStream, buffer: ByteArray): Int {
        var total = 0
        while (total < buffer.size) {
            val count = input.read(buffer, total, buffer.size - total)
            if (count < 0) break
            total += count
        }
        return total
    }

    companion object {
        /** One planner per download for the whole process, whichever engine holds the session. */
        private val planners = HashMap<String, SwarmPlanner>()
        private const val SCOPE = "swarm"
        private const val TOTAL = 300L * 1024 * 1024
        private const val RESERVE = 100L * 1024 * 1024

        fun hex(root: ByteArray) = root.joinToString("") { "%02x".format(it) }

        /** SQLite's hex() spelling, to compare BLOB roots through string arguments. */
        private fun key(root: ByteArray) = hex(root).uppercase()

        fun parse(hex: String): ByteArray? =
            if (Regex("[0-9a-f]{64}").matches(hex)) ByteArray(32) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() } else null
    }
}
