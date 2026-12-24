package theinvisiblehand.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import theinvisiblehand.core.dispatch.DispatchRecord
import theinvisiblehand.core.logistics.CommDelayRules
import theinvisiblehand.core.logistics.FuelRangeBlockReason
import theinvisiblehand.core.logistics.HandoverRules
import theinvisiblehand.core.logistics.PendingIntentKind
import theinvisiblehand.core.logistics.PendingOrderIntent
import theinvisiblehand.core.logistics.RemoteFuelRange
import theinvisiblehand.core.procurement.ProcurementOrder
import theinvisiblehand.core.transfer.TransferOrder

class FixCCoreTest {

    // --- M13: START_ORDER & ORDER_CHANGE_RENDEZVOUS appended cleanly ----------------------------

    @Test
    fun `M13 new PendingIntentKind values are appended at the end to preserve enum compatibility`() {
        val values = PendingIntentKind.values()
        assertEquals(PendingIntentKind.DISPATCH_LAUNCH, values[0])
        assertEquals(PendingIntentKind.DISPATCH_REDIRECT, values[1])
        assertEquals(PendingIntentKind.DISPATCH_CANCEL, values[2])
        assertEquals(PendingIntentKind.ORDER_CANCEL, values[3])
        assertEquals(PendingIntentKind.ORDER_REDIRECT_STORAGE, values[4])
        assertEquals(PendingIntentKind.START_ORDER, values[5])
        assertEquals(PendingIntentKind.ORDER_CHANGE_RENDEZVOUS, values[6])
    }

    // --- M14: Nullable price cap (0f free vs null unlimited) & version superseding --------------

    @Test
    fun `M14 PendingOrderIntent distinguishes free cap 0f from unlimited null`() {
        val freeCapped = PendingOrderIntent.of(
            kind = PendingIntentKind.DISPATCH_REDIRECT,
            version = 2,
            createdAt = 100L,
            deliverAt = 200L,
            priceLimit = 0f,
        )
        assertTrue(freeCapped.hasPriceLimit)
        assertEquals(0f, freeCapped.effectivePriceLimit())
        assertFalse(freeCapped.exceedsPriceLimit(0f, tolerance = 0.5f))
        assertTrue(freeCapped.exceedsPriceLimit(1f, tolerance = 0.5f))
        assertTrue(freeCapped.exceedsPriceLimit(500f, tolerance = 1f))

        val unlimited = PendingOrderIntent.of(
            kind = PendingIntentKind.DISPATCH_REDIRECT,
            version = 3,
            createdAt = 100L,
            deliverAt = 200L,
            priceLimit = null,
        )
        assertFalse(unlimited.hasPriceLimit)
        assertNull(unlimited.effectivePriceLimit())
        assertFalse(unlimited.exceedsPriceLimit(100_000f, tolerance = 1f))

        val explicitCap = PendingOrderIntent.of(
            kind = PendingIntentKind.START_ORDER,
            version = 4,
            createdAt = 100L,
            deliverAt = 200L,
            priceLimit = 12_000f,
        )
        assertEquals(12_000f, explicitCap.effectivePriceLimit())
        assertFalse(explicitCap.exceedsPriceLimit(12_000f, tolerance = 1f))
        assertTrue(explicitCap.exceedsPriceLimit(12_002f, tolerance = 1f))
    }

    @Test
    fun `M14 immediate version bump invalidates stale queued cancel intent`() {
        val (queuedVer, cancelIntent) = CommDelayRules.queueIntent(currentVersion = 1) { v ->
            PendingOrderIntent.of(PendingIntentKind.DISPATCH_CANCEL, v, 0L, 1_000L)
        }
        assertTrue(CommDelayRules.isFresh(cancelIntent, queuedVer))

        val afterImmediateRedirect = CommDelayRules.revokeVersion(queuedVer)
        assertFalse(CommDelayRules.isFresh(cancelIntent, afterImmediateRedirect))
    }

    // --- M15: Handover fee delta, pursuit deadline same-frame priority, rendezvous flag ---------

    @Test
    fun `M15 resolvePursuitStep prioritizes MEET over EXPIRE on the same frame`() {
        val deadline = 1_000_000L
        assertEquals(HandoverRules.PursuitStep.MEET, HandoverRules.resolvePursuitStep(arrived = true, now = deadline, pursuitDeadlineAt = deadline))
        assertEquals(HandoverRules.PursuitStep.MEET, HandoverRules.resolvePursuitStep(arrived = true, now = deadline + 10_000L, pursuitDeadlineAt = deadline))
        assertEquals(HandoverRules.PursuitStep.EXPIRE, HandoverRules.resolvePursuitStep(arrived = false, now = deadline, pursuitDeadlineAt = deadline))
        assertEquals(HandoverRules.PursuitStep.CONTINUE, HandoverRules.resolvePursuitStep(arrived = false, now = deadline - 1L, pursuitDeadlineAt = deadline))
    }

    @Test
    fun `M15 handover fee delta charges positive difference on system change and preserves pursuit deadline`() {
        val localFee = HandoverRules.handoverFee(baseResupplyCost = 150_000f, distanceLy = 0f, isLocal = true, handoverFeeMult = 1f)
        assertEquals(0L, localFee)
        val remoteFee = HandoverRules.handoverFee(baseResupplyCost = 150_000f, distanceLy = 20f, isLocal = false, handoverFeeMult = 1f)
        assertTrue(remoteFee > 0L)
        assertEquals(remoteFee, HandoverRules.handoverFeeDelta(localFee, remoteFee))
        assertEquals(0L, HandoverRules.handoverFeeDelta(remoteFee, remoteFee))

        val locked = HandoverRules.lockPursuitDeadline(existingDeadlineAt = 0L, now = 1000L, estimatedDays = 5f)
        assertEquals(locked, HandoverRules.lockPursuitDeadline(existingDeadlineAt = locked, now = 500_000L, estimatedDays = 40f))
    }

    @Test
    fun `M15 hasRendezvous supports hyperspace origin (0,0)`() {
        val proc = ProcurementOrder("p1", "f1", 0L, emptyList())
        proc.rendezvousSystemId = null
        proc.rendezvousHyperX = 0f
        proc.rendezvousHyperY = 0f
        proc.hasRendezvous = true
        assertTrue(proc.hasRendezvous)

        val xfer = TransferOrder("t1", "f1", 0L, "src", emptyList(), emptyList())
        xfer.hasRendezvous = true
        assertTrue(xfer.hasRendezvous)
    }

    // --- M16: Segment-by-segment fuel range & missing reliable supply port ----------------------

    @Test
    fun `M16 20ly loaded leg caps 1000 tank at 760 and rejects 950 customer fuel`() {
        val res = RemoteFuelRange.evaluateRoute(
            effectiveMaxFuel = 1_000f,
            fuelPerLy = 10f,
            reservePercent = 20f,
            loadedLegDistancesLy = listOf(20f),
            returnToSupplyLy = 0f,
            requestedFuel = 950f,
            existingFuelLoad = 0f,
        )
        assertEquals(760f, res.maxDeliverableFuel, 0.01f)
        assertFalse(res.safe)
        assertEquals(FuelRangeBlockReason.EXCEEDS_RANGE, res.reason)

        val okRes = RemoteFuelRange.evaluateRoute(
            effectiveMaxFuel = 1_000f,
            fuelPerLy = 10f,
            reservePercent = 20f,
            loadedLegDistancesLy = listOf(20f),
            returnToSupplyLy = 0f,
            requestedFuel = 760f,
            existingFuelLoad = 0f,
        )
        assertTrue(okRes.safe)
        assertNull(okRes.reason)
    }

    @Test
    fun `M16 multi-stop loaded legs accumulate and existingFuelLoad is deducted`() {
        // Loaded legs: 12 ly + 8 ly = 20 ly, return = 5 ly -> trip = 250, reserve(20%) = 300.
        // Tank 1000 - existing 100 - reserve 300 = 600 deliverable.
        val res = RemoteFuelRange.evaluateRoute(
            effectiveMaxFuel = 1_000f,
            fuelPerLy = 10f,
            reservePercent = 20f,
            loadedLegDistancesLy = listOf(12f, 8f),
            returnToSupplyLy = 5f,
            requestedFuel = 601f,
            existingFuelLoad = 100f,
        )
        assertEquals(250f, res.tripFuel, 0.01f)
        assertEquals(300f, res.requiredReserveFuel, 0.01f)
        assertEquals(600f, res.maxDeliverableFuel, 0.01f)
        assertFalse(res.safe)
        assertEquals(FuelRangeBlockReason.EXCEEDS_RANGE, res.reason)
    }

    @Test
    fun `M16 missing reliable supply port blocks handover instead of assuming 0 ly`() {
        val res = RemoteFuelRange.evaluateRoute(
            effectiveMaxFuel = 1_000f,
            fuelPerLy = 10f,
            reservePercent = 20f,
            loadedLegDistancesLy = listOf(5f),
            returnToSupplyLy = null,
            requestedFuel = 50f,
        )
        assertFalse(res.safe)
        assertFalse(res.hasSupplyPort)
        assertEquals(0f, res.maxDeliverableFuel, 0.01f)
        assertEquals(FuelRangeBlockReason.NO_RELIABLE_SUPPLY, res.reason)
    }

    // --- m04: One-time migration freeze for legacy dispatch sites -------------------------------

    @Test
    fun `m04 legacy unfrozen site freezes once and ignores later config changes while keeping elapsed days`() {
        val record = DispatchRecord("d_legacy", requestedAt = 0L)
        record.siteId = "site_1"
        record.groundSince = 100L
        record.groundDaysUsed = 25f
        record.cacheLifetimeFrozen = false
        record.cacheLifetimeLimit = -1f

        record.migrateLegacyLifetime(legacyLimitDays = 120f)
        assertTrue(record.cacheLifetimeFrozen)
        assertEquals(120f, record.cacheLifetimeLimit, 0.001f)
        assertEquals(25f, record.groundDaysUsed, 0.001f)
        assertEquals(100L, record.groundSince)

        // Changing settings later (or re-freezing under Extended 60d) must keep frozen 120d cap.
        record.migrateLegacyLifetime(legacyLimitDays = 30f)
        record.freezeLifetimeLimit(extendedMode = true, normalLimitDays = 30f, extendedLimitDays = 60f)
        assertEquals(120f, record.effectiveLifetimeLimit(fallbackLimitDays = 30f), 0.001f)
        assertEquals(85f, record.remainingGroundDays(elapsedDaysSinceGround = 10f, fallbackLimitDays = 30f)!!, 0.001f)
    }

    @Test
    fun `m04 explicitly frozen infinite site stays infinite forever`() {
        val record = DispatchRecord("d_inf", requestedAt = 0L)
        record.cacheLifetimeFrozen = true
        record.cacheLifetimeLimit = 0f

        record.migrateLegacyLifetime(legacyLimitDays = 60f)
        assertTrue(record.cacheLifetimeFrozen)
        assertEquals(0f, record.cacheLifetimeLimit, 0.001f)
        assertNull(record.remainingGroundDays(elapsedDaysSinceGround = 500f, fallbackLimitDays = 60f))
    }
}
