package com.wesh.app.nexus

import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Rotating, resolvable presence beacon (WESH Presence 1).
 *
 * Every identity keeps a 32-byte presence secret. The advertised id is
 * HMAC-SHA256(secret, "wesh/presence/1/<epoch>") truncated to 8 bytes and changes every
 * [EPOCH_MS]. Verified contacts receive the secret inside an authenticated TLS session and can
 * recognise the device. Anyone else sees an unlinkable random-looking id that only lets Nexus
 * merge sightings of the same device across Bluetooth, LAN and Wi-Fi Direct during one epoch.
 *
 * Wire form, 10 bytes, fits the 13 free bytes of a legacy BLE scan response:
 * `[version=1][flags][8-byte id]`.
 */
object PresenceBeacon {
    const val VERSION = 1
    const val EPOCH_MS = 15L * 60 * 1000
    const val ID_BYTES = 8
    const val SECRET_BYTES = 32
    const val WIRE_BYTES = 2 + ID_BYTES

    const val FLAG_OPEN_TO_INTRODUCTIONS = 1
    const val FLAG_RELAY_WILLING = 2
    const val FLAG_ENERGY_SAVER = 4
    private const val KNOWN_FLAGS = FLAG_OPEN_TO_INTRODUCTIONS or FLAG_RELAY_WILLING or FLAG_ENERGY_SAVER

    data class Advert(val id: String, val flags: Int) {
        init {
            require(id.length == ID_BYTES * 2 && id.all { it in '0'..'9' || it in 'a'..'f' }) { "Invalid presence id" }
            require(flags and KNOWN_FLAGS.inv() == 0) { "Unknown presence flags" }
        }
        val openToIntroductions get() = flags and FLAG_OPEN_TO_INTRODUCTIONS != 0
        val relayWilling get() = flags and FLAG_RELAY_WILLING != 0
    }

    fun newSecret(random: SecureRandom = SecureRandom()): ByteArray = ByteArray(SECRET_BYTES).also(random::nextBytes)

    fun epoch(nowMs: Long): Long = Math.floorDiv(nowMs, EPOCH_MS)

    fun id(secret: ByteArray, epoch: Long): String {
        require(secret.size == SECRET_BYTES) { "Presence secret must be 32 bytes" }
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(secret, "HmacSHA256")) }
        return hex(mac.doFinal("wesh/presence/$VERSION/$epoch".toByteArray(Charsets.US_ASCII)).copyOf(ID_BYTES))
    }

    fun advert(secret: ByteArray, nowMs: Long, flags: Int): Advert = Advert(id(secret, epoch(nowMs)), flags)

    fun encode(advert: Advert): ByteArray = ByteArray(WIRE_BYTES).also { out ->
        out[0] = VERSION.toByte()
        out[1] = advert.flags.toByte()
        unhex(advert.id).copyInto(out, 2)
    }

    /** Returns null for anything that is not a well-formed version 1 beacon. Never throws. */
    fun decode(bytes: ByteArray?): Advert? {
        if (bytes == null || bytes.size != WIRE_BYTES || bytes[0].toInt() != VERSION) return null
        val flags = bytes[1].toInt() and 0xff
        if (flags and KNOWN_FLAGS.inv() != 0) return null
        return Advert(hex(bytes.copyOfRange(2, WIRE_BYTES)), flags)
    }

    /** DNS-SD TXT and Wi-Fi Direct service records carry the same 10 bytes as lowercase hex. */
    fun encodeText(advert: Advert): String = hex(encode(advert))

    fun decodeText(text: String?): Advert? =
        if (text == null || text.length != WIRE_BYTES * 2 || text.any { it !in '0'..'9' && it !in 'a'..'f' }) null
        else decode(unhex(text))

    /**
     * Recognises verified contacts from their current advert. Accepts the previous and next epoch
     * to tolerate clock skew between phones. Rebuilds its table lazily once per epoch.
     */
    class Resolver(secrets: Map<String, ByteArray>) {
        private val secrets = secrets.mapValues { it.value.copyOf() }
        private var tableEpoch = Long.MIN_VALUE
        private var table = emptyMap<String, String>()

        init {
            this.secrets.values.forEach { require(it.size == SECRET_BYTES) }
        }

        @Synchronized
        fun resolve(advert: Advert, nowMs: Long): String? {
            val current = epoch(nowMs)
            if (current != tableEpoch) {
                table = buildMap {
                    for ((fingerprint, secret) in secrets) for (offset in -1L..1L) put(id(secret, current + offset), fingerprint)
                }
                tableEpoch = current
            }
            return table[advert.id]
        }
    }

    /** Stable, non-reversible handle for logs and diagnostics. Never log raw ids or secrets. */
    fun fingerprintOf(secret: ByteArray): String =
        hex(MessageDigest.getInstance("SHA-256").digest(secret)).take(12)

    internal fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }

    internal fun unhex(text: String): ByteArray {
        require(text.length % 2 == 0)
        return ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }
}
