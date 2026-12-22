package theinvisiblehand.core.transfer

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import theinvisiblehand.core.dispatch.CargoKey
import theinvisiblehand.core.dispatch.CargoKind
import theinvisiblehand.core.dispatch.CargoRoom

class TransferOrderTest {
    private val metals = CargoKey(CargoKind.COMMODITY, "metals")
    private val fuel = CargoKey(CargoKind.COMMODITY, "fuel")
    private val crew = CargoKey(CargoKind.COMMODITY, "crew")

    private val unitRoom = mapOf(
        metals to CargoRoom(1f, 0f, 0f),
        fuel to CargoRoom(0f, 1f, 0f),
        crew to CargoRoom(0f, 0f, 1f),
    )

    private fun line(key: CargoKey, wanted: Float) = TransferLine(key.kind, key.id, key.data, key.id, wanted)

    private fun order(vararg lines: TransferLine, ships: List<TransferShip> = emptyList(), to: TransferDestination = TransferDestination.STORAGE) =
        TransferOrder("t", "fleet", 0L, "culann", lines.toList(), ships).apply { destination = to }

    private fun TransferOrder.load(stock: Map<CargoKey, Float>, room: CargoRoom) =
        loadTrip({ stock[it] ?: 0f }, room) { unitRoom.getValue(it) }

    @Test
    fun `goods that do not fit are left for the next trip to a storage`() {
        val metalsLine = line(metals, 3000f)
        val o = order(metalsLine)

        assertEquals(mapOf(metals to 1000f), o.load(mapOf(metals to 3000f), CargoRoom(1000f, 0f, 0f)))
        assertEquals(2000f, metalsLine.remaining)
        assertTrue(o.hasMoreToMove())

        o.manifest.clear()
        o.load(mapOf(metals to 2000f), CargoRoom(1000f, 0f, 0f))
        o.manifest.clear()
        o.load(mapOf(metals to 1000f), CargoRoom(1000f, 0f, 0f))
        assertEquals(3000f, metalsLine.taken)
        assertFalse(o.hasMoreToMove())
    }

    @Test
    fun `goods taken out of the source since the order was placed are given up as gone`() {
        val metalsLine = line(metals, 500f)
        val o = order(metalsLine)

        assertEquals(mapOf(metals to 200f), o.load(mapOf(metals to 200f), CargoRoom(1000f, 0f, 0f)))
        assertEquals(300f, metalsLine.dropped)
        assertEquals(TransferShortfall.GONE, metalsLine.shortfall)
        assertFalse(o.hasMoreToMove())
    }

    @Test
    fun `a trip to the player is the only one, so what does not fit is given up for want of room`() {
        val metalsLine = line(metals, 300f)
        val o = order(metalsLine, to = TransferDestination.PLAYER)

        o.load(mapOf(metals to 300f), CargoRoom(100f, 0f, 0f))

        assertEquals(100f, metalsLine.taken)
        assertEquals(200f, metalsLine.dropped)
        assertEquals(TransferShortfall.NO_ROOM, metalsLine.shortfall)
        assertFalse(o.hasMoreToMove())
    }

    @Test
    fun `fuel fills the tanks and crew the berths, leaving the hold to the goods after them`() {
        val o = order(line(fuel, 500f), line(crew, 80f), line(metals, 50f))

        val loaded = o.load(mapOf(fuel to 500f, crew to 80f, metals to 50f), CargoRoom(50f, 400f, 100f))

        assertEquals(mapOf(fuel to 400f, crew to 80f, metals to 50f), loaded)
        assertEquals(530, o.manifestUnits())
    }

    @Test
    fun `goods a market did not buy are not counted as moved and are not fetched again`() {
        val metalsLine = line(metals, 1000f)
        val o = order(metalsLine, to = TransferDestination.SELL)
        o.load(mapOf(metals to 1000f), CargoRoom(600f, 0f, 0f))
        o.manifest.single().quantity = 150f // 450 sold

        o.markUnsold()

        assertEquals(450f, metalsLine.taken)
        assertEquals(150f, metalsLine.dropped)
        assertEquals(TransferShortfall.UNSOLD, metalsLine.shortfall)
        assertEquals(400f, metalsLine.remaining)
        assertEquals(150, o.manifestUnits()) // still aboard until it is back in the source
    }

    @Test
    fun `fuel that full tanks leave behind is given up for want of room, not as gone`() {
        val fuelLine = line(fuel, 2000f)
        val o = order(fuelLine)
        val stock = mapOf(fuel to 2000f)

        assertTrue(o.load(stock, CargoRoom(0.4f, 0f, 100f)).isEmpty())
        o.giveUpRest { stock[it] ?: 0f }

        assertEquals(2000f, fuelLine.dropped)
        assertEquals(TransferShortfall.NO_ROOM, fuelLine.shortfall)
        assertFalse(o.hasMoreToMove())
    }

    @Test
    fun `only ships being towed burn fuel`() {
        val o = order(ships = listOf(TransferShip("a", "Eagle", 4f), TransferShip("b", "Falcon", 3f), TransferShip("c", "Hound", 1f)))

        o.shipTowed("a")
        o.shipTowed("b")
        o.shipGone("c")
        assertEquals(7f, o.towedFuelPerLy())

        o.shipDelivered("a")
        assertEquals(3f, o.towedFuelPerLy())
        assertFalse(o.hasMoreToMove())
    }

    @Test
    fun `towing fuel counts only the distance flown in hyperspace`() {
        val o = order(ships = listOf(TransferShip("a", "Eagle", 2f)))
        o.shipTowed("a")

        o.trackTow(inHyperspace = true, x = 0f, y = 0f)
        o.trackTow(inHyperspace = true, x = 3f, y = 4f)
        assertEquals(10f, o.towFuel, 1e-4f)

        o.trackTow(inHyperspace = false, x = 0f, y = 0f) // a star system: the jump back out starts a new count
        o.trackTow(inHyperspace = true, x = 20f, y = 20f)
        o.trackTow(inHyperspace = true, x = 20f, y = 21f)
        assertEquals(12f, o.towFuel, 1e-4f)
    }

    @Test
    fun `calling the order off on the way gives up everything, while the goods aboard ride back`() {
        val metalsLine = line(metals, 1000f)
        val o = order(metalsLine, ships = listOf(TransferShip("a", "Eagle", 4f)))
        o.load(mapOf(metals to 1000f), CargoRoom(400f, 0f, 0f))

        o.closeAll(TransferShortfall.CANCELLED)
        o.returnAboard(TransferShortfall.CANCELLED)

        assertEquals(0f, metalsLine.taken)
        assertEquals(1000f, metalsLine.dropped)
        assertEquals(TransferShortfall.CANCELLED, metalsLine.shortfall)
        assertEquals(TransferShipState.CANCELLED, o.ships.single().state)
        assertEquals(400, o.manifestUnits())
        assertFalse(o.hasMoreToMove())
    }

    @Test
    fun `milk run picks up from multiple stops in one trip without marking shortages early`() {
        val metalsLine = line(metals, 300f)
        val o = order(metalsLine).apply {
            extraSources = mutableListOf("jangala")
            currentSourceId = "culann"
        }

        // Stop 1 only holds 100; remaining 200 must NOT be dropped as GONE while jangala is still queued.
        assertEquals(mapOf(metals to 100f), o.loadTrip({ if (it == metals) 100f else 0f }, CargoRoom(1000f, 0f, 0f), { unitRoom.getValue(it) }))
        assertEquals(0f, metalsLine.dropped)
        assertEquals(200f, metalsLine.remaining)
        assertEquals(PickupAction.NEXT_SOURCE, o.nextActionAfterPickup(leftAtStop = false, fill = 0.10f))
        assertEquals("jangala", o.activeSourceId())
        assertEquals(0, o.remainingStops())

        // Stop 2 holds the remaining 200; now deliver once.
        assertEquals(mapOf(metals to 200f), o.loadTrip({ if (it == metals) 200f else 0f }, CargoRoom(900f, 0f, 0f), { unitRoom.getValue(it) }))
        assertEquals(300, o.manifestUnits())
        assertEquals(PickupAction.DELIVER, o.nextActionAfterPickup(leftAtStop = false, fill = 0.30f))
    }

    @Test
    fun `milk run keeps current stop when full before finishing it and advances when stop is empty`() {
        val metalsLine = line(metals, 1500f)
        val o = order(metalsLine).apply {
            extraSources = mutableListOf("jangala")
            currentSourceId = "culann"
        }

        // Full hold with cargo left at culann -> deliver and stay on culann.
        o.load(mapOf(metals to 1200f), CargoRoom(1000f, 0f, 0f))
        assertEquals(PickupAction.DELIVER, o.nextActionAfterPickup(leftAtStop = true, fill = 1.0f))
        assertEquals("culann", o.activeSourceId())
        assertEquals(1, o.remainingStops())

        // After unloading, grab the last 200 from culann (fill = 0.95) -> advance to jangala then deliver.
        o.manifest.clear()
        o.loadTrip({ 200f }, CargoRoom(210f, 0f, 0f), dropMissing = false) { unitRoom.getValue(it) }
        assertEquals(PickupAction.DELIVER, o.nextActionAfterPickup(leftAtStop = false, fill = 0.95f))
        assertEquals("jangala", o.activeSourceId())
        assertEquals(0, o.remainingStops())
    }

    @Test
    fun `top-up targets tighten remaining pickup when destination receives stock in transit`() {
        val metalsLine = line(metals, 60f)
        val o = order(metalsLine).apply {
            extraSources = mutableListOf("jangala")
            currentSourceId = "culann"
            topUpTargets = mutableMapOf(metals to 100f)
        }

        // Stop 1 loads 20 while destination holds 40.
        o.loadTrip({ 20f }, CargoRoom(1000f, 0f, 0f), { unitRoom.getValue(it) })
        o.recordLoadedFrom("culann", metals, 20f)
        assertEquals(PickupAction.NEXT_SOURCE, o.nextActionAfterPickup(leftAtStop = false, fill = 0.02f))

        // Destination receives 30 externally -> holds 70, plus 20 aboard -> only 10 still needed.
        assertTrue(o.trimTopUpExcess(mapOf(metals to 70f)))
        assertEquals(10f, metalsLine.remaining, 1e-4f)
        assertEquals(0f, metalsLine.dropped, 1e-4f)

        // Loading at stop 2 caps pickup at 10 instead of 40.
        assertEquals(mapOf(metals to 10f), o.loadTrip({ 40f }, CargoRoom(980f, 0f, 0f), { unitRoom.getValue(it) }))
        assertEquals(30, o.manifestUnits())
        assertEquals(0f, metalsLine.remaining, 1e-4f)

        // If destination already holds 95 while 20 are aboard, trimming leaves 0 remaining and no negative shortfall.
        val o2 = order(line(metals, 60f)).apply {
            extraSources = mutableListOf("jangala")
            topUpTargets = mutableMapOf(metals to 100f)
            loadTrip({ 20f }, CargoRoom(1000f, 0f, 0f), { unitRoom.getValue(it) })
        }
        assertTrue(o2.trimTopUpExcess(mapOf(metals to 95f)))
        assertFalse(o2.hasMoreToMove())
        assertEquals(0f, o2.lines.single().dropped, 1e-4f)
    }

    @Test
    fun `stop after current delivery cancels queued stops and waiting ships but keeps cargo and towed ships`() {
        val metalsLine = line(metals, 500f)
        val shipA = TransferShip("a", "Eagle", 4f)
        val shipB = TransferShip("b", "Falcon", 3f)
        val o = order(metalsLine, ships = listOf(shipA, shipB)).apply {
            extraSources = mutableListOf("jangala")
            currentSourceId = "culann"
        }

        o.loadTrip({ 200f }, CargoRoom(1000f, 0f, 0f), { unitRoom.getValue(it) })
        o.recordLoadedFrom("culann", metals, 200f)
        o.shipTowed("a", "culann")

        o.stopAfterCurrentDelivery()

        assertTrue(o.stopAfterDelivery)
        assertTrue(o.extraSources.isEmpty())
        assertEquals(0f, metalsLine.remaining, 1e-4f)
        assertEquals(300f, metalsLine.dropped, 1e-4f)
        assertEquals(TransferShortfall.CANCELLED, metalsLine.shortfall)
        assertEquals(200f, metalsLine.taken, 1e-4f)
        assertEquals(200, o.manifestUnits())
        assertEquals(TransferShipState.TOWED, shipA.state)
        assertEquals(TransferShipState.CANCELLED, shipB.state)
        assertFalse(o.hasMoreToMove())
    }

    @Test
    fun `cancelling a milk run returns cargo and towed ships to each original source`() {
        val metalsLine = line(metals, 500f)
        val shipA = TransferShip("a", "Eagle", 4f)
        val shipB = TransferShip("b", "Falcon", 3f)
        val o = order(metalsLine, ships = listOf(shipA, shipB)).apply {
            extraSources = mutableListOf("jangala")
            currentSourceId = "culann"
        }
        o.loadTrip({ 150f }, CargoRoom(1000f, 0f, 0f), { unitRoom.getValue(it) })
        o.recordLoadedFrom("culann", metals, 150f)
        o.shipTowed("a", "culann")
        assertEquals(PickupAction.NEXT_SOURCE, o.nextActionAfterPickup(leftAtStop = false, fill = 0.15f))
        assertEquals("jangala", o.activeSourceId())
        assertEquals("culann", o.returnSourceId())

        o.loadTrip({ 100f }, CargoRoom(850f, 0f, 0f), { unitRoom.getValue(it) })
        o.recordLoadedFrom("jangala", metals, 100f)
        o.shipTowed("b", "jangala")

        o.closeAll(TransferShortfall.CANCELLED)
        o.returnAboard(TransferShortfall.CANCELLED)
        assertEquals(250, o.manifestUnits())
        assertFalse(o.hasMoreToMove())
        assertEquals(listOf("culann", "jangala"), o.pendingReturnSources())

        // Both sources accessible: only each source's own goods and ships are returned there.
        val allOpen: (String) -> Boolean = { true }
        assertEquals(150f, o.cargoToReturnAt("culann", includeOrphaned = false, allOpen).single().quantity, 1e-4f)
        assertEquals(setOf("a"), o.shipsToReturnAt("culann", includeOrphaned = false, allOpen))
        assertEquals(100f, o.cargoToReturnAt("jangala", includeOrphaned = false, allOpen).single().quantity, 1e-4f)
        assertEquals(setOf("b"), o.shipsToReturnAt("jangala", includeOrphaned = false, allOpen))

        // If jangala becomes inaccessible, returning at culann with includeOrphaned absorbs jangala's cargo and ship.
        val onlyCulann: (String) -> Boolean = { it == "culann" }
        assertEquals(250f, o.cargoToReturnAt("culann", includeOrphaned = true, onlyCulann).single().quantity, 1e-4f)
        assertEquals(setOf("a", "b"), o.shipsToReturnAt("culann", includeOrphaned = true, onlyCulann))
    }

    @Test
    fun `allSourceIds covers initial, active, queued, loaded cargo, and towed ship origins`() {
        val ship = TransferShip("s1", "Hound", 1f)
        val o = order(line(metals, 100f), ships = listOf(ship)).apply {
            currentSourceId = "jangala"
            extraSources = mutableListOf("eochu_bres")
            recordLoadedFrom("asharu", metals, 20f)
            shipTowed("s1", "kazeron")
        }

        assertEquals(setOf("culann", "jangala", "eochu_bres", "asharu", "kazeron"), o.allSourceIds())
    }

    @Test
    fun `closeAll distinguishes GONE from CANCELLED for waiting ships`() {
        val shipGone = TransferShip("g1", "Eagle", 4f)
        val oGone = order(line(metals, 100f), ships = listOf(shipGone))
        oGone.closeAll(TransferShortfall.GONE)
        assertEquals(TransferShipState.GONE, shipGone.state)
        assertEquals(TransferShortfall.GONE, oGone.lines.single().shortfall)

        val shipCancelled = TransferShip("c1", "Falcon", 3f)
        val oCancelled = order(line(metals, 100f), ships = listOf(shipCancelled))
        oCancelled.closeAll(TransferShortfall.CANCELLED)
        assertEquals(TransferShipState.CANCELLED, shipCancelled.state)
        assertEquals(TransferShortfall.CANCELLED, oCancelled.lines.single().shortfall)
    }
}
