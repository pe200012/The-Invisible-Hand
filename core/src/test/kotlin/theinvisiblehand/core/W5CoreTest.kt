package theinvisiblehand.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import theinvisiblehand.core.dispatch.DispatchRecord
import theinvisiblehand.core.dispatch.DispatchStage
import theinvisiblehand.core.logistics.CommDelayRules
import theinvisiblehand.core.logistics.HandoverRules
import theinvisiblehand.core.logistics.PendingIntentKind
import theinvisiblehand.core.logistics.PendingOrderIntent
import theinvisiblehand.core.logistics.RemoteFuelRange
import theinvisiblehand.core.settings.SettingDefs
import theinvisiblehand.core.settings.TIHSettings
import theinvisiblehand.core.time.NEVER

class W5CoreTest {

    // --- Block A: Comm relay delay & latest-intent queue ---------------------------------------

    @Test
    fun `CommDelayRules computes normal and extended delays, caps, and local contact rules`() {
        // Normal: min(3.0, 0.5 + 0.05 * d) * mult
        assertEquals(0.5f, CommDelayRules.delayDays(extendedMode = false, distanceLy = 0f, offlineDelayMult = 1f), 1e-4f)
        assertEquals(1.5f, CommDelayRules.delayDays(extendedMode = false, distanceLy = 20f, offlineDelayMult = 1f), 1e-4f)
        assertEquals(3.0f, CommDelayRules.delayDays(extendedMode = false, distanceLy = 100f, offlineDelayMult = 1f), 1e-4f)
        assertEquals(4.5f, CommDelayRules.delayDays(extendedMode = false, distanceLy = 100f, offlineDelayMult = 1.5f), 1e-4f)

        // Extended: min(7.0, 1.0 + 0.10 * d) * mult
        assertEquals(1.0f, CommDelayRules.delayDays(extendedMode = true, distanceLy = 0f, offlineDelayMult = 1f), 1e-4f)
        assertEquals(3.0f, CommDelayRules.delayDays(extendedMode = true, distanceLy = 20f, offlineDelayMult = 1f), 1e-4f)
        assertEquals(7.0f, CommDelayRules.delayDays(extendedMode = true, distanceLy = 100f, offlineDelayMult = 1f), 1e-4f)
        assertEquals(0.0f, CommDelayRules.delayDays(extendedMode = true, distanceLy = 20f, offlineDelayMult = 0f), 1e-4f)

        // Same non-empty star system is local
        assertTrue(CommDelayRules.isLocalSamePlace(false, false, "sys_a", "sys_a", Float.POSITIVE_INFINITY))
        // Different star systems are never local
        assertFalse(CommDelayRules.isLocalSamePlace(false, false, "sys_a", "sys_b", 0f))
        // Empty/null star system ids are never treated as local
        assertFalse(CommDelayRules.isLocalSamePlace(false, false, null, null, 0f))
        assertFalse(CommDelayRules.isLocalSamePlace(false, false, "", "", 0f))
        // Hyperspace far apart MUST NOT be treated as local
        assertFalse(CommDelayRules.isLocalSamePlace(true, true, null, null, 2_000f))
        // Hyperspace physical contact (<= 600f) IS local
        assertTrue(CommDelayRules.isLocalSamePlace(true, true, null, null, 600f))
        // One in hyperspace, one in system is never local
        assertFalse(CommDelayRules.isLocalSamePlace(true, false, null, "sys_a", 0f))
    }

    @Test
    fun `PendingOrderIntent delivers early on relay reconnect, overwrites prior intent, and prevents revoked resurrection`() {
        val t0 = 1_000_000_000L
        val delay = CommDelayRules.delayDays(extendedMode = false, distanceLy = 20f, offlineDelayMult = 1f)
        val deliverAt = CommDelayRules.deliverAt(t0, delay)

        val (v1, first) = CommDelayRules.queueIntent(0) { ver ->
            PendingOrderIntent(PendingIntentKind.DISPATCH_REDIRECT, ver, t0, deliverAt, targetMarketId = "jangala")
        }
        assertEquals(1, v1)
        assertFalse(first.shouldDeliver(inCommRange = false, now = t0))
        // Relay reconnect delivers immediately before deliverAt
        assertTrue(first.shouldDeliver(inCommRange = true, now = t0))
        // Reaching deliverAt delivers while still offline
        assertTrue(first.shouldDeliver(inCommRange = false, now = deliverAt))

        // Newer edit overwrites prior intent and bumps version
        val (v2, second) = CommDelayRules.queueIntent(v1) { ver ->
            PendingOrderIntent(PendingIntentKind.DISPATCH_REDIRECT, ver, t0 + 10_000L, deliverAt + 10_000L, targetMarketId = "culann")
        }
        assertEquals(2, v2)
        assertFalse(CommDelayRules.isFresh(first, v2))
        assertTrue(CommDelayRules.isFresh(second, v2))

        // Local revocation bumps version so even the second queued intent cannot resurrect
        val v3 = CommDelayRules.revokeVersion(v2)
        assertEquals(3, v3)
        assertFalse(CommDelayRules.isFresh(second, v3))
    }

    @Test
    fun `DispatchStage appends AWAITING_DISPATCH at the end without repurposing PENDING_SPAWN`() {
        assertEquals(DispatchStage.PENDING_SPAWN, DispatchStage.entries.first())
        assertEquals(DispatchStage.AWAITING_DISPATCH, DispatchStage.entries.last())
        assertTrue(DispatchStage.PENDING_SPAWN != DispatchStage.AWAITING_DISPATCH)
    }

    // --- Block B: Handover dispatch fee & dual cutoff windows ----------------------------------

    @Test
    fun `HandoverRules charges exact 21000 normal and 31500 extended fees at 20 ly and blocks hyperspace freebie`() {
        // Normal: B = 150,000, d = 20 ly -> min(52500, 12000 + 600 * 15) = 21,000
        assertEquals(21_000L, HandoverRules.handoverFee(150_000f, 20f, isLocal = false, handoverFeeMult = 1f))
        // Extended: B = 225,000, d = 20 ly -> min(78750, 18000 + 900 * 15) = 31,500
        assertEquals(31_500L, HandoverRules.handoverFee(225_000f, 20f, isLocal = false, handoverFeeMult = 1f))
        // Cap at 35% of B
        assertEquals(52_500L, HandoverRules.handoverFee(150_000f, 200f, isLocal = false, handoverFeeMult = 1f))
        assertEquals(78_750L, HandoverRules.handoverFee(225_000f, 200f, isLocal = false, handoverFeeMult = 1f))
        // Free only when genuinely local
        assertEquals(0L, HandoverRules.handoverFee(150_000f, 20f, isLocal = true, handoverFeeMult = 1f))
        // Hyperspace far apart is NOT local -> must charge fee
        val hyperFarLocal = CommDelayRules.isLocalSamePlace(true, true, null, null, 20_000f)
        assertFalse(hyperFarLocal)
        assertEquals(21_000L, HandoverRules.handoverFee(150_000f, 20f, isLocal = hyperFarLocal, handoverFeeMult = 1f))
        // Multiplier 0 disables fee
        assertEquals(0L, HandoverRules.handoverFee(150_000f, 20f, isLocal = false, handoverFeeMult = 0f))
        // Changing rendezvous only charges positive delta
        assertEquals(0L, HandoverRules.handoverFeeDelta(alreadyPaid = 21_000L, newTotalFee = 21_000L))
        assertEquals(0L, HandoverRules.handoverFeeDelta(alreadyPaid = 21_000L, newTotalFee = 12_000L))
        assertEquals(10_500L, HandoverRules.handoverFeeDelta(alreadyPaid = 21_000L, newTotalFee = 31_500L))
    }

    @Test
    fun `HandoverRules locks pursuit and follow deadlines without resetting on partial handovers or reload`() {
        val t0 = 5_000_000_000L
        assertEquals(14f, HandoverRules.pursuitWindowDays(1f), 1e-4f)
        assertEquals(32f, HandoverRules.pursuitWindowDays(10f), 1e-4f)

        val pursuit = HandoverRules.lockPursuitDeadline(NEVER, t0, estimatedDays = 10f)
        assertEquals(t0 + 32L * CommDelayRules.MS_PER_DAY, pursuit)
        // Re-locking after reload or player moving keeps original deadline
        assertEquals(pursuit, HandoverRules.lockPursuitDeadline(pursuit, t0 + 5L * CommDelayRules.MS_PER_DAY, estimatedDays = 20f))
        assertFalse(HandoverRules.isPursuitExpired(pursuit - 1L, pursuit))
        assertTrue(HandoverRules.isPursuitExpired(pursuit, pursuit))

        // Follow window: 7 days normal, 3 days extended
        assertEquals(7f, HandoverRules.followWindowDays(false, 7f, 3f), 1e-4f)
        assertEquals(3f, HandoverRules.followWindowDays(true, 7f, 3f), 1e-4f)
        val (started, followEnd) = HandoverRules.lockFollowWindow(NEVER, NEVER, t0, followDays = 3f)
        assertEquals(t0, started)
        assertEquals(t0 + 3L * CommDelayRules.MS_PER_DAY, followEnd)
        // Partial handover / reload never resets the window
        val (started2, followEnd2) = HandoverRules.lockFollowWindow(started, followEnd, t0 + 2L * CommDelayRules.MS_PER_DAY, followDays = 7f)
        assertEquals(started, started2)
        assertEquals(followEnd, followEnd2)
        assertFalse(HandoverRules.isFollowExpired(followEnd - 1L, followEnd))
        assertTrue(HandoverRules.isFollowExpired(followEnd, followEnd))
    }

    // --- Block C: Extended remote fuel range ---------------------------------------------------

    @Test
    fun `RemoteFuelRange gives explicit deliverable cap for full-tank fuel requests without 0 ly deadlock`() {
        // Effective tank 1000, burn 10/ly, outbound 15 ly + return 15 ly = 300 trip fuel, reserve 20% -> 360 reserved -> 640 max deliverable
        val fullTankOrder = RemoteFuelRange.evaluate(
            effectiveMaxFuel = 1_000f,
            fuelPerLy = 10f,
            reservePercent = 20f,
            outboundLy = 15f,
            returnToSupplyLy = 15f,
            requestedFuel = 1_000f,
        )
        assertFalse(fullTankOrder.safe)
        assertEquals(300f, fullTankOrder.tripFuel, 1e-3f)
        assertEquals(360f, fullTankOrder.requiredReserveFuel, 1e-3f)
        assertEquals(640f, fullTankOrder.maxDeliverableFuel, 1e-3f)

        // Ordering within maxDeliverableFuel passes safely
        val safeOrder = RemoteFuelRange.evaluate(
            effectiveMaxFuel = 1_000f,
            fuelPerLy = 10f,
            reservePercent = 20f,
            outboundLy = 15f,
            returnToSupplyLy = 15f,
            requestedFuel = 640f,
        )
        assertTrue(safeOrder.safe)
        assertEquals(640f, safeOrder.maxDeliverableFuel, 1e-3f)
    }

    // --- Block D: Cumulative ground lifetime on DispatchRecord ---------------------------------

    @Test
    fun `DispatchRecord freezes lifetime once, pauses in transit, and resumes remaining balance on re-drop`() {
        val record = DispatchRecord("d1", 100L)
        record.freezeLifetimeLimit(extendedMode = true, normalLimitDays = 120f, extendedLimitDays = 60f)
        assertTrue(record.cacheLifetimeFrozen)
        assertEquals(60f, record.cacheLifetimeLimit, 1e-4f)
        // Attempting to overwrite after freeze is ignored
        record.freezeLifetimeLimit(extendedMode = false, normalLimitDays = 120f, extendedLimitDays = 90f)
        assertEquals(60f, record.cacheLifetimeLimit, 1e-4f)

        // On ground for 25 days
        record.startGroundClock(100L)
        assertEquals(35f, record.remainingGroundDays(25f, fallbackLimitDays = 120f)!!, 1e-4f)

        // Picked up onto carrier -> ground clock stops at 25 days used
        record.pauseGroundClock(25f)
        assertEquals(25f, record.groundDaysUsed, 1e-4f)
        assertEquals(NEVER, record.groundSince)
        // Spending time aboard carrier does not consume ground lifetime
        assertEquals(35f, record.remainingGroundDays(10f, fallbackLimitDays = 120f)!!, 1e-4f)

        // Cancelled & re-dropped -> resumes from remaining 35 days, NEVER resets to 60
        record.startGroundClock(500L)
        assertEquals(15f, record.remainingGroundDays(20f, fallbackLimitDays = 120f)!!, 1e-4f)
        assertEquals(0f, record.remainingGroundDays(35f, fallbackLimitDays = 120f)!!, 1e-4f)

        // Explicit infinite lifetime (0f) when frozen returns null
        val infinite = DispatchRecord("d_inf", 100L)
        infinite.freezeLifetimeLimit(extendedMode = true, normalLimitDays = 120f, extendedLimitDays = 0f)
        infinite.startGroundClock(100L)
        assertNull(infinite.remainingGroundDays(999f, fallbackLimitDays = 120f))

        // Unfrozen legacy record uses fallback limit instead of treating default 0f as infinite
        val legacy = DispatchRecord("d_old", 100L)
        assertFalse(legacy.cacheLifetimeFrozen)
        legacy.startGroundClock(100L)
        val rem = legacy.remainingGroundDays(10f, fallbackLimitDays = 120f)
        assertNotNull(rem)
        assertEquals(110f, rem!!, 1e-4f)
    }

    @Test
    fun `W5 settings expose expected defaults and ranges`() {
        val defaults = TIHSettings.DEFAULTS.dispatch
        assertEquals(60f, defaults.extendedCacheLifetimeDays, 1e-4f)
        assertEquals(7f, defaults.handoverFollowDays, 1e-4f)
        assertEquals(3f, defaults.extendedHandoverFollowDays, 1e-4f)
        assertEquals(1f, defaults.handoverFeeMult, 1e-4f)
        assertEquals(1f, defaults.offlineDelayMult, 1e-4f)
        assertEquals(20f, defaults.fuelReservePercent, 1e-4f)

        assertTrue(SettingDefs.DISPATCH_EXTENDED_CACHE_LIFETIME_DAYS in SettingDefs.ALL)
        assertTrue(SettingDefs.DISPATCH_HANDOVER_FOLLOW_DAYS in SettingDefs.ALL)
        assertTrue(SettingDefs.DISPATCH_EXTENDED_HANDOVER_FOLLOW_DAYS in SettingDefs.ALL)
        assertTrue(SettingDefs.DISPATCH_HANDOVER_FEE_MULT in SettingDefs.ALL)
        assertTrue(SettingDefs.DISPATCH_OFFLINE_DELAY_MULT in SettingDefs.ALL)
        assertTrue(SettingDefs.DISPATCH_FUEL_RESERVE_PERCENT in SettingDefs.ALL)
    }
}
