package com.wesh.app

import java.security.MessageDigest

internal object WeshRendezvous {
    const val EPOCH_MS = 60L * 60 * 1000
    const val TYPE = "_wesh._tcp."

    fun host(self: String, peer: String) = self < peer

    fun token(self: String, peer: String, epoch: Long): String {
        val (first, second) = listOf(self, peer).sorted()
        val input = "wesh/lan/1/$epoch/$first/$second"
        return MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
            .take(16).joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    fun matches(candidate: String?, self: String, peer: String, epoch: Long): Boolean =
        candidate != null && (-1L..1L).any { token(self, peer, epoch + it) == candidate }
}
