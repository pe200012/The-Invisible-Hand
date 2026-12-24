package theinvisiblehand.game

import com.fs.starfarer.api.campaign.FleetAssignment
import com.thoughtworks.xstream.XStream
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import theinvisiblehand.core.dispatch.DispatchRecord
import theinvisiblehand.core.logistics.PendingIntentKind
import theinvisiblehand.core.logistics.PendingOrderIntent
import theinvisiblehand.core.procurement.ProcurementOrder
import theinvisiblehand.core.transfer.TransferOrder

class FixCFixesTest {

    @Test
    fun `M14 legacy PendingOrderIntent xml missing hasPriceLimit preserves positive cap while new 0f cap survives round-trip`() {
        val xs = XStream()
        xs.allowTypesByWildcard(arrayOf("theinvisiblehand.**"))

        val legacyXml = """
            <theinvisiblehand.core.logistics.PendingOrderIntent>
              <kind>DISPATCH_REDIRECT</kind>
              <version>1</version>
              <createdAt>100</createdAt>
              <deliverAt>200</deliverAt>
              <priceLimit>500.0</priceLimit>
              <escortFP>0</escortFP>
              <escortFee>0.0</escortFee>
              <expectedTripCost>500.0</expectedTripCost>
            </theinvisiblehand.core.logistics.PendingOrderIntent>
        """.trimIndent()
        val legacy = xs.fromXML(legacyXml) as PendingOrderIntent
        assertTrue(legacy.hasPriceLimit)
        assertEquals(500f, legacy.effectivePriceLimit())
        assertTrue(legacy.exceedsPriceLimit(505f, tolerance = 1f))

        val freeCap = PendingOrderIntent.of(PendingIntentKind.DISPATCH_REDIRECT, 2, 100L, 200L, priceLimit = 0f)
        val roundTripped = xs.fromXML(xs.toXML(freeCap)) as PendingOrderIntent
        assertTrue(roundTripped.hasPriceLimit)
        assertEquals(0f, roundTripped.effectivePriceLimit())
        assertTrue(roundTripped.exceedsPriceLimit(5f, tolerance = 1f))

        val unlimited = PendingOrderIntent.of(PendingIntentKind.ORDER_REDIRECT_STORAGE, 3, 100L, 200L, priceLimit = null)
        val unlimitedBack = xs.fromXML(xs.toXML(unlimited)) as PendingOrderIntent
        assertFalse(unlimitedBack.hasPriceLimit)
        assertNull(unlimitedBack.effectivePriceLimit())
        assertFalse(unlimitedBack.exceedsPriceLimit(99_999f, tolerance = 1f))
    }

    @Test
    fun `M15 Fleets isSameGoToTarget compares location coordinates to avoid hyperspace token thrashing`() {
        assertTrue(Fleets.isSameGoToTarget(sameReference = true, sameLocation = false, distance = Float.POSITIVE_INFINITY))
        assertTrue(Fleets.isSameGoToTarget(sameReference = false, sameLocation = true, distance = 0f))
        assertTrue(Fleets.isSameGoToTarget(sameReference = false, sameLocation = true, distance = Fleets.SAME_TARGET_EPSILON))
        assertFalse(Fleets.isSameGoToTarget(sameReference = false, sameLocation = true, distance = Fleets.SAME_TARGET_EPSILON + 1f))
        assertFalse(Fleets.isSameGoToTarget(sameReference = false, sameLocation = false, distance = 0f))
    }

    @Test
    fun `M15 legacy ProcurementOrder and TransferOrder readResolve sets hasRendezvous when anchor existed`() {
        val xs = XStream()
        xs.allowTypesByWildcard(arrayOf("theinvisiblehand.**"))

        val proc = ProcurementOrder("p_old", "f1", 0L, emptyList()).apply {
            rendezvousSystemId = "corvus"
            hasRendezvous = false
        }
        val procLoaded = xs.fromXML(xs.toXML(proc)) as ProcurementOrder
        assertTrue(procLoaded.hasRendezvous)

        val xfer = TransferOrder("t_old", "f1", 0L, "src", emptyList(), emptyList()).apply {
            rendezvousHyperX = 1234f
            hasRendezvous = false
        }
        val xferLoaded = xs.fromXML(xs.toXML(xfer)) as TransferOrder
        assertTrue(xferLoaded.hasRendezvous)
    }

    @Test
    fun `m04 legacy DispatchRecord missing cacheLifetimeFrozen with limit 0 freezes once after XStream load`() {
        val xs = XStream()
        xs.allowTypesByWildcard(arrayOf("theinvisiblehand.**"))

        val legacyXml = """
            <theinvisiblehand.core.dispatch.DispatchRecord>
              <id>d_old</id>
              <requestedAt>100</requestedAt>
              <stage>ORPHANED</stage>
              <mode>SELL</mode>
              <siteId>site_old</siteId>
              <siteSince>1000</siteSince>
              <groundDaysUsed>40.0</groundDaysUsed>
              <cacheLifetimeLimit>0.0</cacheLifetimeLimit>
              <cacheLifetimeFrozen>false</cacheLifetimeFrozen>
            </theinvisiblehand.core.dispatch.DispatchRecord>
        """.trimIndent()
        val loaded = xs.fromXML(legacyXml) as DispatchRecord
        assertFalse(loaded.cacheLifetimeFrozen)
        assertEquals(-1f, loaded.cacheLifetimeLimit)

        loaded.migrateLegacyLifetime(120f)
        assertTrue(loaded.cacheLifetimeFrozen)
        assertEquals(120f, loaded.cacheLifetimeLimit)
        // Reload after migration: frozen value must stick even when runtime config changes to 30f.
        val reloaded = xs.fromXML(xs.toXML(loaded)) as DispatchRecord
        assertTrue(reloaded.cacheLifetimeFrozen)
        assertEquals(120f, reloaded.effectiveLifetimeLimit(30f))
        assertEquals(70f, reloaded.remainingGroundDays(elapsedDaysSinceGround = 10f, fallbackLimitDays = 30f, onGround = true)!!, 0.001f)
    }

    @Test
    fun `Fleets decideGoToAction appends trailing orbit hold, preserves arrived hold, and strips Nex completion scripts`() {
        assertEquals(
            Fleets.GoToAction.KEEP_GO_TO,
            Fleets.decideGoToAction(
                currentType = FleetAssignment.GO_TO_LOCATION,
                sameTarget = true,
                hasCompletionScript = false,
                hasTrailingOrbitHold = true,
                hasUnexpectedQueued = false,
                withinHoldDistance = false,
            ),
        )
        // Legacy in-flight assignment without trailing ORBIT_PASSIVE appends a hold without interrupting flight.
        assertEquals(
            Fleets.GoToAction.APPEND_HOLD,
            Fleets.decideGoToAction(
                currentType = FleetAssignment.GO_TO_LOCATION,
                sameTarget = true,
                hasCompletionScript = false,
                hasTrailingOrbitHold = false,
                hasUnexpectedQueued = false,
                withinHoldDistance = false,
            ),
        )
        // Unexpected queued assignment behind GO_TO_LOCATION (e.g. Nex script) resets cleanly.
        assertEquals(
            Fleets.GoToAction.RESET,
            Fleets.decideGoToAction(
                currentType = FleetAssignment.GO_TO_LOCATION,
                sameTarget = true,
                hasCompletionScript = false,
                hasTrailingOrbitHold = false,
                hasUnexpectedQueued = true,
                withinHoldDistance = false,
            ),
        )
        // Nex WAIT_ORBIT GO_TO_LOCATION carries an ARRIVED_UPDATE completion script: always strip and reset.
        assertEquals(
            Fleets.GoToAction.RESET,
            Fleets.decideGoToAction(
                currentType = FleetAssignment.GO_TO_LOCATION,
                sameTarget = true,
                hasCompletionScript = true,
                hasTrailingOrbitHold = true,
                hasUnexpectedQueued = false,
                withinHoldDistance = true,
            ),
        )
        // Once GO_TO_LOCATION finished into ORBIT_PASSIVE near target (e.g. a star with corona), stay orbiting.
        assertEquals(
            Fleets.GoToAction.KEEP_HOLD,
            Fleets.decideGoToAction(
                currentType = FleetAssignment.ORBIT_PASSIVE,
                sameTarget = true,
                hasCompletionScript = false,
                hasTrailingOrbitHold = false,
                hasUnexpectedQueued = false,
                withinHoldDistance = true,
            ),
        )
        // If a mobile target moved outside hold distance, resume GO_TO_LOCATION pursuit.
        assertEquals(
            Fleets.GoToAction.RESET,
            Fleets.decideGoToAction(
                currentType = FleetAssignment.ORBIT_PASSIVE,
                sameTarget = true,
                hasCompletionScript = false,
                hasTrailingOrbitHold = false,
                hasUnexpectedQueued = false,
                withinHoldDistance = false,
            ),
        )
    }

    @Test
    fun `CommLinks shouldHomeInOnPlayer homes inside confirmed rendezvous or same system but holds anchor when player leaves`() {
        // Player still inside confirmed star system: fly directly to player, never get stuck at star center.
        assertTrue(
            CommLinks.shouldHomeInOnPlayer(
                rendezvousSystemId = "hybrasil",
                playerInHyperspace = false,
                playerSystemId = "hybrasil",
                sameStarSystemAsFleet = false,
                bothInHyperspace = false,
                playerDistToHyperAnchor = Float.POSITIVE_INFINITY,
                fleetDistToPlayer = Float.POSITIVE_INFINITY,
            ),
        )
        // Player left confirmed system to another star system (not where the fleet is): hold at confirmed anchor (M15).
        assertFalse(
            CommLinks.shouldHomeInOnPlayer(
                rendezvousSystemId = "hybrasil",
                playerInHyperspace = false,
                playerSystemId = "corvus",
                sameStarSystemAsFleet = false,
                bothInHyperspace = false,
                playerDistToHyperAnchor = Float.POSITIVE_INFINITY,
                fleetDistToPlayer = Float.POSITIVE_INFINITY,
            ),
        )
        // Player flew to meet the fleet in its current star system: home in directly.
        assertTrue(
            CommLinks.shouldHomeInOnPlayer(
                rendezvousSystemId = "hybrasil",
                playerInHyperspace = false,
                playerSystemId = "thule",
                sameStarSystemAsFleet = true,
                bothInHyperspace = false,
                playerDistToHyperAnchor = Float.POSITIVE_INFINITY,
                fleetDistToPlayer = Float.POSITIVE_INFINITY,
            ),
        )
        // Confirmed hyperspace rendezvous: home in while player stays near anchor, hold when player flies far away.
        assertTrue(
            CommLinks.shouldHomeInOnPlayer(
                rendezvousSystemId = null,
                playerInHyperspace = true,
                playerSystemId = null,
                sameStarSystemAsFleet = false,
                bothInHyperspace = true,
                playerDistToHyperAnchor = CommLinks.HYPER_RENDEZVOUS_HOME_RADIUS - 10f,
                fleetDistToPlayer = 9000f,
            ),
        )
        assertFalse(
            CommLinks.shouldHomeInOnPlayer(
                rendezvousSystemId = null,
                playerInHyperspace = true,
                playerSystemId = null,
                sameStarSystemAsFleet = false,
                bothInHyperspace = true,
                playerDistToHyperAnchor = CommLinks.HYPER_RENDEZVOUS_HOME_RADIUS + 500f,
                fleetDistToPlayer = 9000f,
            ),
        )
        // Player intercepts the fleet nearby in hyperspace: home in directly.
        assertTrue(
            CommLinks.shouldHomeInOnPlayer(
                rendezvousSystemId = "hybrasil",
                playerInHyperspace = true,
                playerSystemId = null,
                sameStarSystemAsFleet = false,
                bothInHyperspace = true,
                playerDistToHyperAnchor = Float.POSITIVE_INFINITY,
                fleetDistToPlayer = CommLinks.HYPER_LOCAL_MEET_RADIUS - 100f,
            ),
        )
    }
}
