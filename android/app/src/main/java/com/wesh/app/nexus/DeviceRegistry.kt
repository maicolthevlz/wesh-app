package com.wesh.app.nexus

/**
 * Unified registry of nearby people (Nexus 2.0).
 *
 * One person seen over Bluetooth, LAN and Wi-Fi Direct at the same time is one entry. Sightings
 * merge on, in order: a verified contact resolved from the presence beacon, the same beacon id,
 * or the same transport endpoint. Entries are ephemeral and live only in memory.
 *
 * Seeing a device is not trusting it: an entry only becomes a contact through a verified
 * pairing or a TLS session pinned to an existing contact.
 */
class DeviceRegistry(
    private val clock: () -> Long,
    private val ttlMs: Long = 30_000,
    private val maxPeople: Int = 128
) {
    data class Contact(val fingerprint: String, val alias: String, val blocked: Boolean)

    data class TransportSighting(
        val transport: NexusTransport,
        val endpoint: String,
        val seenAtMs: Long,
        val rssi: Int?,
        val connectable: Boolean
    )

    data class Person(
        val key: String,
        val fingerprint: String?,
        val alias: String?,
        val contact: Boolean,
        val blocked: Boolean,
        val openToIntroductions: Boolean,
        val relayWilling: Boolean,
        val firstSeenMs: Long,
        val lastSeenMs: Long,
        val sightings: Map<NexusTransport, TransportSighting>
    ) {
        val transports get() = sightings.keys
        val bestRssi get() = sightings.values.mapNotNull { it.rssi }.maxOrNull()
        val connectable get() = sightings.values.any { it.connectable }
    }

    private class Entry(val key: String, var fingerprint: String?, val firstSeenMs: Long) {
        var lastSeenMs = firstSeenMs
        var flags = 0
        val sightings = linkedMapOf<NexusTransport, TransportSighting>()
    }

    private val entries = linkedMapOf<String, Entry>()
    private val endpoints = hashMapOf<Pair<NexusTransport, String>, String>()
    private val beaconKeys = hashMapOf<String, String>()
    private var contacts = emptyMap<String, Contact>()
    private var resolver = PresenceBeacon.Resolver(emptyMap())

    @Synchronized
    fun setContacts(list: Collection<Contact>, presenceSecrets: Map<String, ByteArray>) {
        contacts = list.associateBy { it.fingerprint }
        resolver = PresenceBeacon.Resolver(presenceSecrets.filterKeys { it in contacts })
    }

    /** Records a sighting and returns the key of the person it belongs to, or null when dropped. */
    @Synchronized
    fun observe(sighting: NexusSighting): String? {
        val now = clock()
        val endpointKey = sighting.transport to sighting.endpoint
        val fingerprint = sighting.beacon?.let { resolver.resolve(it, now) }
            ?: endpoints[endpointKey]?.let { entries[it]?.fingerprint }
        val key = when {
            fingerprint != null -> contactKey(fingerprint)
            sighting.beacon != null -> beaconKeys[sighting.beacon.id] ?: "p:${sighting.beacon.id}"
            else -> endpoints[endpointKey] ?: "e:${sighting.transport.name.lowercase()}:${sighting.endpoint}"
        }
        // The same endpoint now belongs to another key (beacon rotated or contact resolved): merge.
        endpoints[endpointKey]?.takeIf { it != key }?.let { merge(it, key) }
        sighting.beacon?.let { beaconKeys[it.id] = key }
        val entry = entries[key] ?: run {
            if (entries.size >= maxPeople) return null
            Entry(key, fingerprint, now).also { entries[key] = it }
        }
        if (fingerprint != null) entry.fingerprint = fingerprint
        entry.lastSeenMs = now
        sighting.beacon?.let { entry.flags = it.flags }
        entry.sightings[sighting.transport] =
            TransportSighting(sighting.transport, sighting.endpoint, now, sighting.rssi, sighting.connectable)
        endpoints[endpointKey] = key
        return key
    }

    /** An authenticated session over this endpoint proved the identity: attach it to the contact. */
    @Synchronized
    fun bind(transport: NexusTransport, endpoint: String, fingerprint: String) {
        val key = contactKey(fingerprint)
        val previous = endpoints[transport to endpoint]
        if (previous != null && previous != key) merge(previous, key)
        if (entries[key] == null) entries[key] = Entry(key, fingerprint, clock())
        entries.getValue(key).fingerprint = fingerprint
    }

    private fun merge(from: String, into: String) {
        val source = entries.remove(from) ?: return
        val target = entries.getOrPut(into) { Entry(into, source.fingerprint, source.firstSeenMs) }
        target.lastSeenMs = maxOf(target.lastSeenMs, source.lastSeenMs)
        if (target.flags == 0) target.flags = source.flags
        for ((transport, sighting) in source.sightings) {
            val existing = target.sightings[transport]
            if (existing == null || existing.seenAtMs < sighting.seenAtMs) target.sightings[transport] = sighting
        }
        endpoints.replaceAll { _, value -> if (value == from) into else value }
        beaconKeys.replaceAll { _, value -> if (value == from) into else value }
    }

    /** Drops sightings older than the TTL and people without sightings. Returns removed keys. */
    @Synchronized
    fun prune(): Set<String> {
        val now = clock()
        val removed = mutableSetOf<String>()
        val iterator = entries.values.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            entry.sightings.values.removeAll { now - it.seenAtMs > ttlMs }
            if (entry.sightings.isEmpty()) {
                iterator.remove()
                removed += entry.key
            }
        }
        if (removed.isNotEmpty()) {
            endpoints.values.removeAll { it in removed }
            beaconKeys.values.removeAll { it in removed }
        }
        return removed
    }

    @Synchronized
    fun person(key: String): Person? = entries[key]?.let(::snapshot)

    /** Contacts first, then the strongest signal, then the most recent. */
    @Synchronized
    fun people(): List<Person> = entries.values.map(::snapshot).sortedWith(
        compareByDescending<Person> { it.contact && !it.blocked }
            .thenByDescending { it.bestRssi ?: Int.MIN_VALUE }
            .thenByDescending { it.lastSeenMs }
    )

    @Synchronized
    fun clear() {
        entries.clear()
        endpoints.clear()
        beaconKeys.clear()
    }

    private fun snapshot(entry: Entry): Person {
        val contact = entry.fingerprint?.let(contacts::get)
        return Person(
            key = entry.key,
            fingerprint = entry.fingerprint,
            alias = contact?.alias,
            contact = contact != null,
            blocked = contact?.blocked == true,
            openToIntroductions = entry.flags and PresenceBeacon.FLAG_OPEN_TO_INTRODUCTIONS != 0,
            relayWilling = entry.flags and PresenceBeacon.FLAG_RELAY_WILLING != 0,
            firstSeenMs = entry.firstSeenMs,
            lastSeenMs = entry.lastSeenMs,
            sightings = LinkedHashMap(entry.sightings)
        )
    }

    companion object {
        fun contactKey(fingerprint: String) = "c:$fingerprint"
    }
}
