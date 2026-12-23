package com.wesh.app

/** Local allow-list. Server configuration may narrow access, never expand the allowed screens. */
internal object WeshAdsPolicy {
    enum class Format { BANNER, MREC, NATIVE, INTERSTITIAL, REWARDED }
    enum class Environment { DEVELOPMENT, STAGING, PRODUCTION }
    data class Placement(val screen: String, val format: Format, val active: Boolean, val cooldownMs: Long, val explicit: Boolean)
    data class Consent(val granted: Boolean, val adult: Boolean, val region: String, val at: Long)
    val placements = mapOf(
        "settings_banner" to Placement("settings", Format.BANNER, true, 120_000, false),
        "support_mrec" to Placement("support", Format.MREC, false, 120_000, false),
        "support_native" to Placement("support", Format.NATIVE, false, 120_000, false),
        "settings_interstitial" to Placement("settings", Format.INTERSTITIAL, false, 300_000, true),
        "support_rewarded" to Placement("support", Format.REWARDED, false, 120_000, true),
        "chats_list_banner" to Placement("chats_list", Format.BANNER, false, 120_000, false),
        "contacts_native" to Placement("contacts", Format.NATIVE, false, 120_000, false),
        "groups_native" to Placement("groups", Format.NATIVE, false, 120_000, false),
        "channels_native" to Placement("channels", Format.NATIVE, false, 120_000, false),
        "zones_explorer_native" to Placement("zones_explorer", Format.NATIVE, false, 120_000, false),
        "community_banner" to Placement("community", Format.BANNER, false, 120_000, false),
        "pocket_banner" to Placement("pocket", Format.BANNER, false, 120_000, false),
        "pocket_native" to Placement("pocket", Format.NATIVE, false, 120_000, false),
        "transfer_history_banner" to Placement("transfer_history", Format.BANNER, false, 120_000, false),
        "files_native" to Placement("files", Format.NATIVE, false, 120_000, false),
        "market_native" to Placement("market", Format.NATIVE, false, 120_000, false),
        "arcade_native" to Placement("arcade", Format.NATIVE, false, 120_000, false),
        "arcade_interstitial" to Placement("arcade", Format.INTERSTITIAL, false, 300_000, true),
        "arcade_rewarded" to Placement("arcade", Format.REWARDED, false, 120_000, true),
        "classroom_banner" to Placement("classroom", Format.BANNER, false, 120_000, false),
        "collaboration_banner" to Placement("collaboration", Format.BANNER, false, 120_000, false),
        "personalization_rewarded" to Placement("personalization", Format.REWARDED, false, 120_000, true)
    )

    fun isConfigured(appId: String): Boolean = appId.matches(Regex("[0-9]{6,20}"))

    fun reason(consent: Consent, appId: String, testMode: Boolean, online: Boolean,
        foreground: Boolean, screen: String, busy: Boolean, placementId: String,
        explicit: Boolean, locationSafe: Boolean, environment: Environment): String? {
        val placement = placements[placementId]
        return when {
            placement == null || !placement.active || placement.screen != screen -> "PLACEMENT_DISABLED"
            busy || !foreground -> "UNSAFE_CONTEXT"
            !consent.granted || !consent.adult || consent.at <= 0 -> "CONSENT_REQUIRED"
            consent.region != "outside_eea_uk" -> "CMP_REQUIRED"
            !isConfigured(appId) -> "APP_ID_REQUIRED"
            !testMode || environment == Environment.PRODUCTION -> "PRODUCTION_DISABLED"
            !locationSafe -> "LOCATION_PERMISSION_RISK"
            !online -> "OFFLINE"
            placement.explicit && !explicit -> "EXPLICIT_ACTION_REQUIRED"
            else -> null
        }
    }

    fun cooldownPassed(now: Long, last: Long, placement: Placement): Boolean =
        last == 0L || now >= last && now - last >= placement.cooldownMs

    fun isFullscreen(format: Format) = format == Format.INTERSTITIAL || format == Format.REWARDED

    fun day(now: Long) = now / 86_400_000L

    fun fullscreenBudget(now: Long, last: Long, sessionCount: Int, savedDay: Long, dailyCount: Int): Boolean =
        sessionCount < 3 && day(now) >= savedDay &&
            (day(now) != savedDay || dailyCount < 8) &&
            (last == 0L || now >= last && now - last >= 300_000L)
}
