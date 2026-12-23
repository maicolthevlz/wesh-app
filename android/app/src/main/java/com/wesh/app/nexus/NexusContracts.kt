package com.wesh.app.nexus

import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream

/**
 * One observation of a nearby WESH device on one transport.
 *
 * [endpoint] is an opaque, adapter-scoped handle (a BLE device key, a DNS-SD service name,
 * a Wi-Fi Direct device address). It is never shown to the user and never leaves the device.
 * [beacon] is the rotating presence beacon the device advertised, when the transport carries one.
 */
data class NexusSighting(
    val transport: NexusTransport,
    val endpoint: String,
    val beacon: PresenceBeacon.Advert?,
    val seenAtMs: Long,
    val rssi: Int? = null,
    val connectable: Boolean = true
) {
    init {
        require(endpoint.isNotBlank() && endpoint.length <= 128) { "Invalid endpoint" }
    }
}

/** A connected byte stream. WESH runs mutual TLS on top, so the link itself is never trusted. */
interface NexusLink : Closeable {
    val transport: NexusTransport
    val input: InputStream
    val output: OutputStream
    /** True when this side opened the link. The opener becomes the TLS client and pairing initiator. */
    val initiator: Boolean
}

/** Receives sightings from adapters. Implementations must be thread safe. */
fun interface NexusSightingSink {
    fun onSighting(sighting: NexusSighting)
}

/** Cancels a pending connection attempt. */
fun interface NexusCancellable {
    fun cancel()
}

/**
 * Common contract for every Nexus transport. Android adapters wrap the existing plugins and
 * services. Each adapter owns its radio state and reports honestly when it is not usable.
 */
interface NexusAdapter {
    val transport: NexusTransport
    fun availability(): NexusAvailability
    fun startDiscovery(sink: NexusSightingSink)
    fun stopDiscovery()
    fun connect(sighting: NexusSighting, callback: (Result<NexusLink>) -> Unit): NexusCancellable
}

/** Measured link quality, reported by the session layer after real traffic. */
data class NexusLinkReport(
    val transport: NexusTransport,
    val throughputKbps: Int? = null,
    val latencyMs: Int? = null,
    val lossPercent: Int? = null
)
