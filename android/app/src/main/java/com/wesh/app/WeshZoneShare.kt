package com.wesh.app

import java.security.MessageDigest

internal data class WeshZoneSnapshot(val name: String, val notes: String)

internal object WeshZoneShare {
    private const val HEADER = "WESH-ZONE/1"
    private const val MAX_BYTES = 4096

    fun encode(snapshot: WeshZoneSnapshot): String {
        require(validName(snapshot.name) && snapshot.notes.length <= 4000) { "La zona contiene datos inválidos." }
        return "$HEADER\n${snapshot.name}\n${snapshot.notes}".also {
            require(it.encodeToByteArray(throwOnInvalidSequence = true).size <= MAX_BYTES) {
                "La copia supera el límite del chat. Envía solo el nombre o acorta las notas."
            }
        }
    }

    fun decode(body: String): WeshZoneSnapshot? {
        if (!body.startsWith("$HEADER\n") || body.encodeToByteArray().size > MAX_BYTES) return null
        val parts = body.split('\n', limit = 3)
        if (parts.size != 3 || !validName(parts[1]) || parts[2].length > 4000) return null
        return WeshZoneSnapshot(parts[1], parts[2])
    }

    fun importedId(sender: String, message: String): String {
        val bytes = MessageDigest.getInstance("SHA-256")
            .digest("WESH-ZONE/1/$sender/$message".encodeToByteArray())
        return "copy-" + bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    private fun validName(name: String) =
        name.length in 1..60 && name.isNotBlank() && name == name.trim() && name.none(Char::isISOControl)
}
