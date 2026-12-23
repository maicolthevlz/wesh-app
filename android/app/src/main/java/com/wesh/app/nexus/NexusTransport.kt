package com.wesh.app.nexus

/**
 * Nexus 2.0 transport catalogue. Pure Kotlin so the selection rules can be tested on any JVM.
 *
 * Figures are planning priors, not measurements. The planner replaces them with observed
 * throughput, latency and loss as soon as a link reports real numbers.
 */
enum class NexusRadio { BLUETOOTH, WIFI, NFC, CAMERA, USB, ETHERNET, LORA, CELLULAR }

enum class NexusTransport(
    val radio: NexusRadio,
    /** Prior throughput in kbit/s for a single peer link. */
    val priorKbps: Int,
    /** Prior round trip in milliseconds. */
    val priorLatencyMs: Int,
    /** Relative energy cost per minute of active link, 1 (cheap) to 5 (expensive). */
    val energy: Int,
    /** Whether the transport can carry WESH frames once connected (some only bootstrap pairing). */
    val carriesData: Boolean,
    /** Whether the transport works without any infrastructure (no access point, no Internet). */
    val infrastructureFree: Boolean
) {
    BLE_GATT(NexusRadio.BLUETOOTH, 80, 120, 1, true, true),
    BLE_L2CAP(NexusRadio.BLUETOOTH, 600, 60, 1, true, true),
    BT_CLASSIC(NexusRadio.BLUETOOTH, 1200, 50, 2, true, true),
    WIFI_DIRECT(NexusRadio.WIFI, 40_000, 15, 4, true, true),
    WIFI_AWARE(NexusRadio.WIFI, 30_000, 20, 3, true, true),
    // LAN reuses an association that already exists, so its marginal energy is low.
    LAN(NexusRadio.WIFI, 50_000, 8, 1, true, false),
    LOCAL_HOTSPOT(NexusRadio.WIFI, 30_000, 15, 5, true, true),
    NEARBY(NexusRadio.BLUETOOTH, 20_000, 30, 3, true, true),
    NFC(NexusRadio.NFC, 100, 200, 1, false, true),
    QR(NexusRadio.CAMERA, 1, 2000, 1, false, true),
    USB(NexusRadio.USB, 100_000, 3, 1, true, true),
    ETHERNET(NexusRadio.ETHERNET, 100_000, 2, 1, true, false),
    LORA(NexusRadio.LORA, 1, 4000, 1, true, true),
    INTERNET(NexusRadio.CELLULAR, 5_000, 120, 3, true, false);

    companion object {
        /** Radios that share one Wi-Fi chip and usually cannot be active together on Android phones. */
        val WIFI_EXCLUSIVE = setOf(WIFI_DIRECT, WIFI_AWARE, LOCAL_HOTSPOT)
    }
}

/** Why an adapter can or cannot be used right now. Only AVAILABLE adapters are planned. */
enum class NexusAvailability { AVAILABLE, RADIO_OFF, NO_PERMISSION, UNSUPPORTED, NOT_IMPLEMENTED, PAUSED }

/** What the link will mostly carry. Bulk prefers throughput, text prefers energy and reach. */
enum class NexusPurpose { PRESENCE, TEXT, BULK, VOICE }
