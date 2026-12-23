package com.wesh.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WeshAdsPolicyTest {
    // Deliberately fictitious numeric value used only in pure policy tests; never passed to SDK.
    private val appId = "000000000"
    private val granted = WeshAdsPolicy.Consent(true, true, "outside_eea_uk", 1L)

    private fun reason(
        consent: WeshAdsPolicy.Consent = granted,
        id: String = appId,
        testMode: Boolean = true,
        online: Boolean = true,
        foreground: Boolean = true,
        screen: String = "settings",
        busy: Boolean = false,
        placement: String = "settings_banner",
        explicit: Boolean = false,
        locationSafe: Boolean = true,
        environment: WeshAdsPolicy.Environment = WeshAdsPolicy.Environment.DEVELOPMENT
    ) = WeshAdsPolicy.reason(consent, id, testMode, online, foreground, screen, busy,
        placement, explicit, locationSafe, environment)

    @Test fun blankIdAndMissingConsentBlockInitialization() {
        assertEquals("CONSENT_REQUIRED", reason(consent = granted.copy(granted = false)))
        assertEquals("CONSENT_REQUIRED", reason(consent = granted.copy(adult = false)))
        assertEquals("APP_ID_REQUIRED", reason(id = ""))
    }

    @Test fun missingCmpAndProductionAreFailClosed() {
        assertEquals("CMP_REQUIRED", reason(consent = granted.copy(region = "")))
        assertEquals("CMP_REQUIRED", reason(consent = granted.copy(region = "eea_uk")))
        assertEquals("PRODUCTION_DISABLED", reason(testMode = false))
        assertEquals("PRODUCTION_DISABLED", reason(environment = WeshAdsPolicy.Environment.PRODUCTION))
    }

    @Test fun onlySecondarySettingsAllowsAnOptInTestBanner() {
        assertNull(reason())
        for (screen in listOf("privacy", "auth", "legal", "radar", "chat_active", "zones", "profile", "support")) {
            assertEquals("PLACEMENT_DISABLED", reason(screen = screen))
        }
        for (placement in listOf("support_mrec", "support_native", "support_rewarded", "settings_interstitial", "unknown")) {
            assertEquals("PLACEMENT_DISABLED", reason(placement = placement, explicit = true))
        }
        for ((id, placement) in WeshAdsPolicy.placements.filterKeys { it != "settings_banner" }) {
            assertEquals("PLACEMENT_DISABLED", reason(screen = placement.screen, placement = id, explicit = true))
        }
    }

    @Test fun noAdsWithBusyForegroundOfflineOrLocationRisk() {
        assertEquals("UNSAFE_CONTEXT", reason(busy = true))
        assertEquals("UNSAFE_CONTEXT", reason(foreground = false))
        assertEquals("OFFLINE", reason(online = false))
        assertEquals("LOCATION_PERMISSION_RISK", reason(locationSafe = false))
    }

    @Test fun cooldownPersistsStrictMinimum() {
        val placement = WeshAdsPolicy.placements.getValue("settings_banner")
        assertTrue(WeshAdsPolicy.cooldownPassed(1000, 0, placement))
        assertFalse(WeshAdsPolicy.cooldownPassed(120_999, 1000, placement))
        assertTrue(WeshAdsPolicy.cooldownPassed(121_000, 1000, placement))
        assertFalse(WeshAdsPolicy.cooldownPassed(999, 1000, placement))
    }

    @Test fun fullscreenRequestsAreBoundedAcrossFormatsAndDays() {
        val now = 86_400_000L + 600_000L
        val day = WeshAdsPolicy.day(now)
        assertTrue(WeshAdsPolicy.fullscreenBudget(now, now - 300_000L, 2, day, 7))
        assertFalse(WeshAdsPolicy.fullscreenBudget(now, now - 299_999L, 2, day, 7))
        assertFalse(WeshAdsPolicy.fullscreenBudget(now, 0, 3, day, 0))
        assertFalse(WeshAdsPolicy.fullscreenBudget(now, 0, 0, day, 8))
        assertFalse(WeshAdsPolicy.fullscreenBudget(now, 0, 0, day + 1, 8))
        assertTrue(WeshAdsPolicy.fullscreenBudget(now, 0, 0, day - 1, 8))
    }
}
