package com.wesh.app.nexus

/**
 * Optical invitation (QR) payload: `WESH:1:<fingerprint>`.
 *
 * Scanning a person's code tells the app whom to expect: when the pairing starts, the screen says
 * whether the phone met is the one whose code was scanned. The six-digit comparison is still
 * required, because a code on a screen can be photographed and shown by someone else. The payload
 * holds only the public fingerprint: no alias, no address, no secret.
 */
object WeshInvite {
    private val pattern = Regex("WESH:1:([0-9a-f]{64})")

    fun encode(fingerprint: String): String {
        require(Regex("[0-9a-f]{64}").matches(fingerprint)) { "Invalid fingerprint" }
        return "WESH:1:$fingerprint"
    }

    /** Returns the fingerprint, or null for anything that is not a WESH 1 invitation. */
    fun decode(text: String?): String? = text?.trim()?.let { pattern.matchEntire(it)?.groupValues?.get(1) }
}
