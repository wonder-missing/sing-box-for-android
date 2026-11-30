package io.nekohasekai.sfa.vfs.relay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RelayRuntimePolicyTest {
    @Test
    fun backoffIsBoundedAndMonotonic() {
        val values = (1..8).map(RelayRuntimePolicy::backoffMs)
        assertEquals(listOf(1_000L, 2_000L, 4_000L, 8_000L, 15_000L, 30_000L, 30_000L, 30_000L), values)
        assertTrue(values.zipWithNext().all { (a, b) -> b >= a })
    }

    @Test
    fun stopOrDisconnectDisablesTheReconnectDecision() {
        assertTrue(RelayRuntimePolicy.shouldReconnect(true))
        assertFalse(RelayRuntimePolicy.shouldReconnect(false))
    }

    @Test
    fun relaySessionFollowsActiveShares() {
        assertFalse(RelayRuntimePolicy.shouldServe(0))
        assertTrue(RelayRuntimePolicy.shouldServe(1))
        assertTrue(RelayRuntimePolicy.shouldServe(8))
    }

    @Test
    fun foregroundGuardBlocksMissingOrStoppedService() {
        assertTrue(RelayForegroundGuard.blocked(started = false, serviceActive = true))
        assertTrue(RelayForegroundGuard.blocked(started = true, serviceActive = false))
        assertFalse(RelayForegroundGuard.blocked(started = true, serviceActive = true))
    }

    @Test
    fun revokeSuppressesInFlightResponses() {
        val base =
            VfsShareRecord(
                shareId = "s", linkId = "l", secretCiphertext = "c", scopes = listOf("app.files"),
                serverId = "p", relayId = "h", canonicalBase = "https://x", deviceId = "d", createdAt = 0,
            )
        assertTrue(RelayRuntimePolicy.responseAllowed(base, emptySet()))
        assertTrue(
            RelayRuntimePolicy.responseAllowed(
                base.copy(
                    pairState = VfsShareRecord.PAIR_ACTIVE,
                    pairedAt = 1,
                    pairExpiresAt = 2,
                ),
                emptySet(),
            ),
        )
        assertFalse(RelayRuntimePolicy.responseAllowed(base.copy(revokedAt = 1), emptySet()))
        assertFalse(RelayRuntimePolicy.responseAllowed(base.copy(revokingAt = 1), emptySet()))
        assertFalse(RelayRuntimePolicy.responseAllowed(base.copy(stopped = true), emptySet()))
        assertFalse(RelayRuntimePolicy.responseAllowed(base, setOf("l")))
    }

    @Test
    fun stoppedStatusWinsOverPairAndRegistrationStates() {
        val base =
            VfsShareRecord(
                shareId = "s", linkId = "l", secretCiphertext = "c", scopes = listOf("app.files"),
                serverId = "p", relayId = "h", canonicalBase = "https://x", deviceId = "d", createdAt = 0,
            )
        assertEquals(
            "stopped",
            RelayRuntimePolicy.shareStatus(
                base.copy(stopped = true, registrationState = VfsShareRecord.STATE_PENDING),
                "p",
                "https://x",
            ),
        )
        assertEquals(
            "pending",
            RelayRuntimePolicy.shareStatus(base, "p", "https://x"),
        )
        assertEquals(
            "paired",
            RelayRuntimePolicy.shareStatus(
                base.copy(
                    registrationState = VfsShareRecord.STATE_REGISTERED,
                    pairState = VfsShareRecord.PAIR_CONSUMED,
                ),
                "p",
                "https://x",
            ),
        )
        assertEquals(
            "offline",
            RelayRuntimePolicy.shareStatus(base, "other", "https://other"),
        )
        assertEquals(
            "revoked",
            RelayRuntimePolicy.shareStatus(base.copy(revokedAt = 1, stopped = true), "p", "https://x"),
        )
    }

    @Test
    fun revokeKeepsReconnectAliveWhileOtherSharesRemain() {
        assertTrue(RelayRuntimePolicy.shouldRescheduleAfterRevoke(1, tombstoned = false, desiredConnected = true, clientOpen = false))
        assertTrue(RelayRuntimePolicy.shouldRescheduleAfterRevoke(1, tombstoned = true, desiredConnected = true, clientOpen = false))
        assertFalse(RelayRuntimePolicy.shouldRescheduleAfterRevoke(0, tombstoned = true, desiredConnected = true, clientOpen = false))
        assertFalse(RelayRuntimePolicy.shouldRescheduleAfterRevoke(1, tombstoned = false, desiredConnected = false, clientOpen = false))
        assertFalse(RelayRuntimePolicy.shouldRescheduleAfterRevoke(1, tombstoned = false, desiredConnected = true, clientOpen = true))
    }

    @Test
    fun notificationStopStaysDownUntilALinkIsResumed() {
        assertFalse(RelayRuntimePolicy.shouldReconnectOnAppStart(desiredConnected = false, activeShares = 2))
        assertTrue(RelayRuntimePolicy.shouldReconnectOnAppStart(desiredConnected = true, activeShares = 1))
        assertFalse(RelayRuntimePolicy.shouldReconnectOnAppStart(desiredConnected = true, activeShares = 0))
        assertFalse(RelayRuntimePolicy.shouldStartSession(0))
        assertTrue(RelayRuntimePolicy.shouldStartSession(1))
    }

    @Test
    fun emptySessionCountsOnlyTheCurrentServer() {
        val base =
            VfsShareRecord(
                shareId = "s", linkId = "l", secretCiphertext = "c", scopes = listOf("app.files"),
                serverId = "portal", relayId = "h", canonicalBase = "https://current", deviceId = "d",
                createdAt = 0,
            )
        val revokedCurrent = base.copy(shareId = "revoked", revokedAt = 1)
        val otherPortalActive =
            base.copy(shareId = "other", serverId = "other", canonicalBase = "https://other")
        val current =
            RelayRuntimePolicy.currentServerActiveShares(
                listOf(revokedCurrent, otherPortalActive),
                "portal",
                "https://current",
            )
        assertTrue(current.isEmpty())
        assertTrue(RelayRuntimePolicy.shouldStopEmptySession(current.size))
        assertFalse(RelayRuntimePolicy.shouldStopEmptySession(1))
        // The other Relay Server's Share must not keep the current session alive.
        assertFalse(
            RelayRuntimePolicy.currentServerActiveShares(
                listOf(otherPortalActive),
                "portal",
                "https://current",
            ).isNotEmpty(),
        )
    }

    @Test
    fun pairFramesPreserveStateRulesForReconnectReplay() {
        val now = System.currentTimeMillis()
        val base =
            VfsShareRecord(
                shareId = "s", linkId = "l", secretCiphertext = "c", scopes = listOf("app.files"),
                serverId = "p", relayId = "h", canonicalBase = "https://x", deviceId = "d", createdAt = 0,
            )
        val active = RelayPairFrames.frameFor(base.copy(pairState = "active", pairId = "pid", pairExpiresAt = now + 300_000))
        assertEquals("active", active!!.state)
        assertEquals("pid", active.pairId)
        assertTrue(active.ttlSeconds!! in 1..300)
        val consumed = RelayPairFrames.frameFor(base.copy(pairState = "consumed", pairId = "pid"))
        assertEquals("consumed", consumed!!.state)
        assertEquals("pid", consumed.pairId)
        assertNull(consumed.ttlSeconds)
        val expired = RelayPairFrames.frameFor(base.copy(pairState = "expired", pairId = "pid"))
        assertEquals("expired", expired!!.state)
        assertEquals("pid", expired.pairId)
        val paused = RelayPairFrames.frameFor(base.copy(pairState = "paused", pairId = "pid"))
        assertEquals("paused", paused!!.state)
        assertNull(paused.pairId)
        assertNull(paused.ttlSeconds)
        assertNull(RelayPairFrames.frameFor(base.copy(pairState = "waiting")))
    }
}
