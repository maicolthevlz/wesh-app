package com.wesh.app.nexus

import org.junit.Assert.assertEquals
import org.junit.Test

class AlwaysOnConsentTest {
    private val a = "a".repeat(64)
    private val b = "b".repeat(64)

    @Test fun nothingRunsBeforeTheInitialConsent() {
        assertEquals(emptySet<String>(), AlwaysOnConsent.reachable(false, listOf(a, b), emptySet()))
    }

    @Test fun oneConsentCoversEveryTrustedContactIncludingNewOnes() {
        assertEquals(setOf(a), AlwaysOnConsent.reachable(true, listOf(a), emptySet()))
        assertEquals(setOf(a, b), AlwaysOnConsent.reachable(true, listOf(a, b), emptySet()))
    }

    @Test fun singleContactsCanBeLeftOut() {
        assertEquals(setOf(b), AlwaysOnConsent.reachable(true, listOf(a, b), setOf(a)))
    }

    @Test fun pausingTurnsEveryoneOffButKeepsTheExclusions() {
        assertEquals(emptySet<String>(), AlwaysOnConsent.reachable(false, listOf(a, b), setOf(a)))
    }
}
