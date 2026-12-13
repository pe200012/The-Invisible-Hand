package theinvisiblehand.core.dispatch

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DispatchTest {
    private val metals = CargoKey(CargoKind.COMMODITY, "metals")
    private val gun = CargoKey(CargoKind.WEAPON, "heavymauler")

    @Test
    fun `dispatch needs a target and an explicit, non-empty selection`() {
        val state = DispatchMenuState()
        assertEquals(DispatchCheck.MissingTarget, state.dispatchCheck())

        state.selectTarget("jangala", "Jangala")
        assertEquals(DispatchCheck.MissingCargo, state.dispatchCheck())

        state.selectCargo(CargoSelection(mapOf(metals to 0f)))
        assertEquals(DispatchCheck.MissingCargo, state.dispatchCheck())

        val selection = CargoSelection(mapOf(metals to 100f))
        state.selectCargo(selection)
        assertEquals(DispatchCheck.Ready("jangala", selection), state.dispatchCheck())
    }

    @Test
    fun `best route needs a cargo selection`() {
        val state = DispatchMenuState()
        assertEquals(BestRouteCheck.MissingCargo, state.bestRouteCheck())
        val selection = CargoSelection(mapOf(gun to 2f))
        state.selectCargo(selection)

        assertEquals(BestRouteCheck.Ready(selection), state.bestRouteCheck())
        assertFalse(state.canEstimateTarget())
        state.selectTarget("a", "A")
        assertTrue(state.canEstimateTarget())
    }

    @Test
    fun `selection is limited by what is available`() {
        val selection = CargoSelection(mapOf(metals to 100f))
        assertEquals(40f, selection.quantityFor(metals, 40f))
        assertEquals(100f, selection.quantityFor(metals, 400f))
        assertEquals(0f, selection.quantityFor(gun, 5f))
    }

    @Test
    fun `special items and protected commodities never leave the player`() {
        val rules = SellableRules(setOf("alpha_core"))
        assertTrue(rules.canDispatch(metals))
        assertTrue(rules.canDispatch(gun))
        assertFalse(rules.canDispatch(CargoKey(CargoKind.COMMODITY, "alpha_core")))
        assertFalse(rules.canDispatch(CargoKey(CargoKind.SPECIAL, "pristine_nanoforge")))
    }

    @Test
    fun `sold goods label becomes mixed after a second kind`() {
        val record = DispatchRecord("d1", 0L)
        record.recordSale(100f, 10, "Metals")
        record.recordSale(50f, 5, "Metals")
        assertEquals("Metals", record.soldGoodsLabel())
        record.recordSale(10f, 1, "Heavy Mauler")
        assertNull(record.soldGoodsLabel())
        assertEquals(160f, record.revenue)
        assertEquals(16, record.unitsSold)
        assertEquals("Ore", singleGoodsName(listOf(" Ore", "Ore ")))
        assertNull(singleGoodsName(listOf("Ore", "Food")))
    }

    @Test
    fun `markets are ranked by revenue minus travel cost`() {
        val revenue = mapOf("near" to 1_000f, "far" to 1_500f)
        val days = mapOf("near" to 2f, "far" to 20f)

        val ranked = DispatchEstimates.rank(revenue.keys, revenue::getValue, days::getValue, { days.getValue(it) / 2f }, 1f, 1f, 30f, 25f)

        assertEquals(listOf("near", "far"), ranked.map { it.marketId })
        assertEquals(1_000f - 60f - 25f, ranked.first().estimatedProfit)
    }
}
