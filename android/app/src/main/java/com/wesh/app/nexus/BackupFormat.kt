package com.wesh.app.nexus

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * WESH Everywhere (WESH NEXT Block F): the file format of an encrypted backup.
 *
 * Nothing new is invented here. The key comes from the person's passphrase with PBKDF2-HMAC-SHA256
 * and a random salt, and the content is compressed and then sealed with AES-256-GCM. The whole
 * header is the GCM associated data, so changing the iteration count, the salt or the nonce makes
 * the file fail to open instead of opening with weaker settings.
 *
 * Layout: "WESHBK1\n" (8 bytes) · iterations (4 bytes, big endian) · salt (16) · nonce (12) ·
 * ciphertext with its 16-byte tag.
 */
object BackupFormat {
    private val MAGIC = "WESHBK1\n".encodeToByteArray()
    const val ITERATIONS = 310_000
    const val MIN_ITERATIONS = 100_000
    const val MAX_ITERATIONS = 5_000_000
    const val MIN_PASSPHRASE = 12
    const val MAX_PASSPHRASE = 256
    /** Upper bound of the decompressed content, so a crafted file can't fill the phone's memory. */
    const val MAX_PLAIN = 24 * 1024 * 1024
    /** Upper bound of the file itself. */
    const val MAX_FILE = 26 * 1024 * 1024
    private const val SALT = 16
    private const val NONCE = 12
    private const val TAG_BITS = 128
    private const val HEADER = 8 + 4 + SALT + NONCE

    enum class Problem(val text: String) {
        SHORT("Usa una frase de al menos 12 caracteres."),
        LONG("La frase no puede pasar de 256 caracteres."),
        WEAK("La frase repite un solo carácter. Elige otra."),
        FORMAT("Este archivo no es una copia de seguridad de WESH."),
        WRONG("La frase no abre esta copia, o el archivo cambió después de guardarse."),
        TOO_BIG("La copia es demasiado grande para abrirse en este teléfono.")
    }

    class Refused(val problem: Problem) : Exception(problem.text)

    fun passphraseProblem(passphrase: CharArray): Problem? = when {
        passphrase.size < MIN_PASSPHRASE -> Problem.SHORT
        passphrase.size > MAX_PASSPHRASE -> Problem.LONG
        passphrase.all { it == passphrase[0] } -> Problem.WEAK
        else -> null
    }

    fun looksLikeBackup(head: ByteArray): Boolean =
        head.size >= MAGIC.size && MAGIC.indices.all { head[it] == MAGIC[it] }

    fun seal(
        plain: ByteArray, passphrase: CharArray,
        random: SecureRandom = SecureRandom(), iterations: Int = ITERATIONS
    ): ByteArray {
        passphraseProblem(passphrase)?.let { throw Refused(it) }
        require(iterations in MIN_ITERATIONS..MAX_ITERATIONS)
        if (plain.size > MAX_PLAIN) throw Refused(Problem.TOO_BIG)
        val salt = ByteArray(SALT).also(random::nextBytes)
        val nonce = ByteArray(NONCE).also(random::nextBytes)
        val header = ByteBuffer.allocate(HEADER).put(MAGIC).putInt(iterations).put(salt).put(nonce).array()
        val packed = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(plain) } }.toByteArray()
        val key = derive(passphrase, salt, iterations)
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, nonce))
            cipher.updateAAD(header)
            return header + cipher.doFinal(packed)
        } finally {
            key.fill(0); packed.fill(0)
        }
    }

    fun open(file: ByteArray, passphrase: CharArray): ByteArray {
        if (file.size > MAX_FILE) throw Refused(Problem.TOO_BIG)
        if (file.size < HEADER + TAG_BITS / 8 || !looksLikeBackup(file)) throw Refused(Problem.FORMAT)
        val buffer = ByteBuffer.wrap(file, MAGIC.size, HEADER - MAGIC.size)
        val iterations = buffer.int
        if (iterations !in MIN_ITERATIONS..MAX_ITERATIONS) throw Refused(Problem.FORMAT)
        val salt = ByteArray(SALT).also { buffer.get(it) }
        val nonce = ByteArray(NONCE).also { buffer.get(it) }
        if (passphrase.isEmpty() || passphrase.size > MAX_PASSPHRASE) throw Refused(Problem.WRONG)
        val key = derive(passphrase, salt, iterations)
        val packed = try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, nonce))
            cipher.updateAAD(file, 0, HEADER)
            cipher.doFinal(file, HEADER, file.size - HEADER)
        } catch (_: AEADBadTagException) {
            throw Refused(Problem.WRONG)
        } finally {
            key.fill(0)
        }
        try {
            return inflate(packed)
        } finally {
            packed.fill(0)
        }
    }

    private fun inflate(packed: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        try {
            GZIPInputStream(ByteArrayInputStream(packed)).use { input ->
                val chunk = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(chunk)
                    if (read < 0) break
                    if (out.size() + read > MAX_PLAIN) throw Refused(Problem.TOO_BIG)
                    out.write(chunk, 0, read)
                }
            }
        } catch (refused: Refused) {
            throw refused
        } catch (_: java.io.IOException) {
            throw Refused(Problem.FORMAT)
        }
        return out.toByteArray()
    }

    private fun derive(passphrase: CharArray, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(passphrase, salt, iterations, 256)
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }
}
