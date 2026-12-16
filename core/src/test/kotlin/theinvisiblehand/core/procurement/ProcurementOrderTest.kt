package theinvisiblehand.core.procurement

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import theinvisiblehand.core.dispatch.CargoKey
import theinvisiblehand.core.dispatch.CargoKind

class ProcurementOrderTest {
    private val gauss = CargoKey(CargoKind.WEAPON, "gauss")

    private fun gunLine(wanted: Int) = OrderLine(OrderLine.goodsLineId(gauss), gauss.kind, gauss.id, null, "Gauss Cannon", wanted, 20_000f, null, 0f)

    private fun shipLine(memberId: String, fuelPerLy: Float) =
        OrderLine(OrderLine.shipLineId(memberId), null, memberId, "eagle", "Eagle", 1, 90_000f, "jangala", fuelPerLy)

    @Test
    fun `purchases fill the manifest and the line until nothing is left to buy`() {
        val line = gunLine(4)
        val order = ProcurementOrder("o", "fleet", 0L, listOf(line))
        order.recordPurchase(line, 1, 20_000f, "Jangala", 1L)
        order.recordPurchase(line, 3, 63_000f, "Sindria", 2L)
        assertEquals(0, line.open)
        assertEquals(83_000f, order.spent)
        assertEquals(4, order.manifestUnits())
        assertEquals(1, order.manifest.size)
        assertEquals(listOf("Jangala", "Sindria"), order.purchases.map { it.marketName })
        assertFalse(order.hasOpenLines())
    }

    @Test
    fun `dropping part of a line keeps the rest open and remembers why`() {
        val line = gunLine(5)
        val order = ProcurementOrder("o", "fleet", 0L, listOf(line))
        order.recordPurchase(line, 1, 20_000f, "Jangala", 1L)
        order.drop(line, 3, Shortfall.NO_ROOM)
        assertEquals(1, line.open)
        assertEquals(Shortfall.NO_ROOM, line.shortfall)
        order.drop(line, 10, Shortfall.SOLD_OUT)
        assertEquals(0, line.open)
        assertEquals(4, line.dropped)
        assertEquals(Shortfall.SOLD_OUT, line.shortfall)
    }

    @Test
    fun `calling the purchases off closes every line and the route but keeps what was bought`() {
        val gun = gunLine(2)
        val ship = shipLine("m1", 3f)
        val order = ProcurementOrder("o", "fleet", 0L, listOf(gun, ship))
        order.recordPurchase(gun, 1, 20_000f, "Jangala", 1L)
        order.stops += Stop("sindria", listOf(PlannedPurchase(ship.id, "military", 1, 90_000f)))
        order.closeAll(Shortfall.CANCELLED)
        assertFalse(order.hasOpenLines())
        assertTrue(order.stops.isEmpty())
        assertTrue(order.hasGoodsAboard())
        assertEquals(Shortfall.CANCELLED, ship.shortfall)
    }

    @Test
    fun `a replacement ship is what gets towed and charged for`() {
        val ship = shipLine("m1", 3f)
        val order = ProcurementOrder("o", "fleet", 0L, listOf(ship))
        ship.replaceShip("m7", "sindria", 5f, "Eagle (D)")
        order.recordPurchase(ship, 1, 80_000f, "Sindria", 1L)
        assertEquals(listOf("m7"), order.towedShipIds)
        assertEquals(5f, order.towedFuelPerLy())
        assertEquals("sindria", ship.marketId)
        assertEquals("Eagle", ship.name)
        assertEquals("Eagle (D)", ship.replacementName)
    }

    @Test
    fun `only ships bought and still towed count toward the towing fuel`() {
        val first = shipLine("m1", 3f)
        val second = shipLine("m2", 5f)
        val order = ProcurementOrder("o", "fleet", 0L, listOf(first, second))
        assertEquals(0f, order.towedFuelPerLy())
        order.recordPurchase(first, 1, 90_000f, "Jangala", 1L)
        assertEquals(listOf("m1"), order.towedShipIds)
        assertEquals(3f, order.towedFuelPerLy())
        assertTrue(order.manifest.isEmpty())
        order.recordPurchase(second, 1, 90_000f, "Jangala", 1L)
        order.towedShipIds.remove("m1")
        assertEquals(5f, order.towedFuelPerLy())
    }
}
