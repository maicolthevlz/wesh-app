package com.wesh.app.nexus

import java.security.SecureRandom
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class BackupFormatTest {
    private val pass = "frase de prueba larga".toCharArray()
    private val fast = BackupFormat.MIN_ITERATIONS

    private fun refused(block: () -> Unit): BackupFormat.Problem {
        try { block() } catch (e: BackupFormat.Refused) { return e.problem }
        fail("expected a refusal"); error("unreachable")
    }

    @Test fun roundTripRestoresTheSameBytesAndHidesThem() {
        val plain = "{\"mensaje\":\"hola desde WESH\"}".repeat(200).encodeToByteArray()
        val file = BackupFormat.seal(plain, pass, SecureRandom(), fast)
        assertTrue(BackupFormat.looksLikeBackup(file))
        assertFalse(String(file, Charsets.ISO_8859_1).contains("hola desde WESH"))
        assertArrayEquals(plain, BackupFormat.open(file, pass))
        // A fresh salt and nonce every time.
        assertNotEquals(file.toList(), BackupFormat.seal(plain, pass, SecureRandom(), fast).toList())
    }

    @Test fun wrongPassphraseAndAnyChangedByteRefuse() {
        val file = BackupFormat.seal("datos".encodeToByteArray(), pass, SecureRandom(), fast)
        assertEquals(BackupFormat.Problem.WRONG, refused { BackupFormat.open(file, "otra frase distinta".toCharArray()) })
        for (index in listOf(12, 20, 30, file.size - 1)) {
            val changed = file.copyOf().also { it[index] = (it[index].toInt() xor 1).toByte() }
            assertEquals(BackupFormat.Problem.WRONG, refused { BackupFormat.open(changed, pass) })
        }
    }

    @Test fun headerCannotWeakenTheKeyDerivation() {
        val file = BackupFormat.seal("datos".encodeToByteArray(), pass, SecureRandom(), fast)
        val weak = file.copyOf().also { it[8] = 0; it[9] = 0; it[10] = 0; it[11] = 1 }
        assertEquals(BackupFormat.Problem.FORMAT, refused { BackupFormat.open(weak, pass) })
    }

    @Test fun passphraseRulesAndForeignFiles() {
        assertEquals(BackupFormat.Problem.SHORT, BackupFormat.passphraseProblem("corta".toCharArray()))
        assertEquals(BackupFormat.Problem.WEAK, BackupFormat.passphraseProblem("aaaaaaaaaaaaaa".toCharArray()))
        assertEquals(null, BackupFormat.passphraseProblem(pass))
        assertEquals(BackupFormat.Problem.SHORT, refused { BackupFormat.seal(ByteArray(1), "corta".toCharArray()) })
        assertEquals(BackupFormat.Problem.FORMAT, refused { BackupFormat.open("{\"json\":true}".encodeToByteArray(), pass) })
    }
}
