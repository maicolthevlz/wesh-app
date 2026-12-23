package com.wesh.app

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class BackupPayloadTest {
    private val key = ByteArray(65) { (it * 7).toByte() }
    private val print = BackupPayload.sha256(key)
    private val id = "0f8fad5b-d9cb-469f-a165-70867728950e"

    private fun sample() = BackupContent(
        1_700_000_000_000, "Ana",
        listOf(BackupContact(print, key, "Luis", false)),
        listOf(BackupMessage(print, id, true, "Hola, ¿llegaste?", 1_700_000_000_500, null, true)),
        listOf(BackupNote(id, "Compras\n- café", 1_700_000_000_900))
    )

    @Test fun roundTripKeepsContactsAndMessages() {
        val back = BackupPayload.decode(BackupPayload.encode(sample()))
        assertEquals("Ana", back.alias)
        assertEquals(print, back.contacts.single().fingerprint)
        assertTrue(back.contacts.single().publicKey.contentEquals(key))
        assertEquals(sample().messages, back.messages)
        assertEquals(sample().notes, back.notes)
    }

    @Test fun refusesAContactWhoseKeyDoesNotMatch() {
        val json = JSONObject(BackupPayload.encode(sample()).decodeToString())
        json.getJSONArray("contacts").getJSONObject(0).put("fingerprint", "a".repeat(64))
        refused(json)
    }

    @Test fun refusesMessagesForStrangersAndOversizedBodies() {
        val stranger = JSONObject(BackupPayload.encode(sample()).decodeToString())
        stranger.getJSONArray("messages").getJSONObject(0).put("peer", "b".repeat(64))
        refused(stranger)
        val big = JSONObject(BackupPayload.encode(sample()).decodeToString())
        big.getJSONArray("messages").getJSONObject(0).put("body", "x".repeat(4097))
        refused(big)
        val note = JSONObject(BackupPayload.encode(sample()).decodeToString())
        note.getJSONArray("notes").getJSONObject(0).put("text", "   ")
        refused(note)
        val other = JSONObject(BackupPayload.encode(sample()).decodeToString()).put("version", 2)
        refused(other)
    }

    private fun refused(json: JSONObject) {
        try { BackupPayload.decode(json.toString().encodeToByteArray()) } catch (_: IllegalArgumentException) { return }
        fail("expected a refusal")
    }
}
