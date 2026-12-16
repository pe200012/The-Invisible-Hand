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
}
