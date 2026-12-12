package com.shilapi.xcertplay.network

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class P2pOwnershipTest {
    @Test fun systemAssignedNameCanBeDiscoveredWhenCleaningUpSuccessfulCreation() {
        val ssid = "DIRECT-xx"
        assertTrue(P2pOwnership.canRemoveCreatedGroup(true, ssid, null, allowUnobserved = true))
        assertFalse(P2pOwnership.canRemoveCreatedGroup(false, ssid, null, allowUnobserved = true))
        assertFalse(P2pOwnership.canRemoveCreatedGroup(true, null, null, allowUnobserved = true))
        assertFalse(P2pOwnership.canRemoveCreatedGroup(true, ssid, null, allowUnobserved = false))
    }

    @Test fun knownGroupNameMustMatchEvenWhenCleaningUpSuccessfulCreation() {
        assertTrue(P2pOwnership.canRemoveCreatedGroup(true, "DIRECT-xx", "DIRECT-xx", allowUnobserved = true))
        assertFalse(P2pOwnership.canRemoveCreatedGroup(true, "DIRECT-yy", "DIRECT-xx", allowUnobserved = true))
    }
}
