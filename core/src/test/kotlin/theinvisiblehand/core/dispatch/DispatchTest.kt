package theinvisiblehand.core.dispatch

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import theinvisiblehand.core.settings.TIHSettings

class DispatchTest {
    private val metals = CargoKey(CargoKind.COMMODITY, "metals")
    private val gun = CargoKey(CargoKind.WEAPON, "heavymauler")

    @Test
    fun `dispatch needs a target and an explicit, non-empty selection that fits the carrier`() {
        val state = DispatchMenuState()
        val fitsAll = { _: CargoSelection -> true }
        assertEquals(DispatchCheck.MissingTarget, state.dispatchCheck(fitsAll))

        state.selectTarget("jangala", "Jangala", DispatchMode.SELL)
        assertEquals(DispatchCheck.MissingCargo, state.dispatchCheck(fitsAll))

        state.selectCargo(CargoSelection(mapOf(metals to 0f)))
        assertEquals(DispatchCheck.MissingCargo, state.dispatchCheck(fitsAll))

        val selection = CargoSelection(mapOf(metals to 100f))
        state.selectCargo(selection)
        assertEquals(DispatchCheck.Ready("jangala", selection, DispatchMode.SELL), state.dispatchCheck(fitsAll))
        assertEquals(DispatchCheck.DoesNotFit, state.dispatchCheck { false })

        state.selectTarget("chicomoztoc", "Chicomoztoc", DispatchMode.STORE)
        assertEquals(DispatchCheck.Ready("chicomoztoc", selection, DispatchMode.STORE), state.dispatchCheck(fitsAll))
    }

    @Test
    fun `a load fits only when cargo, fuel and personnel each fit`() {
        val room = CargoRoom(cargo = 300f, fuel = 100f, personnel = 50f)
        assertTrue(room.holds(CargoRoom(300f, 100f, 50f)))
        assertFalse(room.holds(CargoRoom(301f, 0f, 0f)))
        assertFalse(room.holds(CargoRoom(0f, 101f, 0f)))
        assertFalse(room.holds(CargoRoom(0f, 0f, 51f)))
    }

    @Test
    fun `best route needs a cargo selection`() {
        val state = DispatchMenuState()
        assertEquals(BestRouteCheck.MissingCargo, state.bestRouteCheck())
        val selection = CargoSelection(mapOf(gun to 2f))
        state.selectCargo(selection)

        assertEquals(BestRouteCheck.Ready(selection), state.bestRouteCheck())
        assertFalse(state.canEstimateTarget())
        state.selectTarget("a", "A", DispatchMode.SELL)
        assertTrue(state.canEstimateTarget())
        state.selectTarget("a", "A", DispatchMode.STORE)
        assertFalse(state.canEstimateTarget()) // nothing is sold, so there is no profit to estimate
    }

    @Test
    fun `selection is limited by what is available`() {
        val selection = CargoSelection(mapOf(metals to 100f))
        assertEquals(40f, selection.quantityFor(metals, 40f))
        assertEquals(100f, selection.quantityFor(metals, 400f))
        assertEquals(0f, selection.quantityFor(gun, 5f))
    }

    @Test
    fun `special items and protected commodities are never sold but can be stored`() {
        val rules = DispatchRules(setOf("alpha_core"))
        val core = CargoKey(CargoKind.COMMODITY, "alpha_core")
        val nanoforge = CargoKey(CargoKind.SPECIAL, "pristine_nanoforge")
        assertTrue(rules.allows(metals, DispatchMode.SELL))
        assertTrue(rules.allows(gun, DispatchMode.SELL))
        assertFalse(rules.allows(core, DispatchMode.SELL))
        assertFalse(rules.allows(nanoforge, DispatchMode.SELL))
        assertTrue(rules.allows(core, DispatchMode.STORE))
        assertTrue(rules.allows(nanoforge, DispatchMode.STORE))
    }

    @Test
    fun `trip cost covers at least one day of supplies plus the fuel`() {
        assertEquals(30f + 2f * 5f * 25f, DispatchEstimates.tripCost(0.2f, 5f, 1f, 2f, 30f, 25f))
        assertEquals(10f * 30f, DispatchEstimates.tripCost(10f, 0f, 1f, 2f, 30f, 25f))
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
    fun `markets are ranked by what the player keeps after the carrier's cut and the trip cost`() {
        val revenue = mapOf("near" to 1_000f, "far" to 1_500f)
        val days = mapOf("near" to 2f, "far" to 20f)
        val cost = mapOf("near" to 100f, "far" to 700f)

        val ranked = DispatchEstimates.rank(revenue.keys, revenue::getValue, days::getValue, cost::getValue, feeRate = 0.5f)

        assertEquals(listOf("near", "far"), ranked.map { it.marketId })
        assertEquals(1_000f - 500f - 100f, ranked.first().estimatedProfit)
        assertEquals(750f, ranked.last().fee)
    }

    @Test
    fun `store fee grows with the cargo and the distance`() {
        assertEquals(500f * 10f * 0.25f, DispatchEstimates.storeFee(500f, 10f, 0.25f))
    }

    @Test
    fun `a failed sale goes to another buyer, then to storage, then into a site`() {
        assertEquals(Reroute.Sell("b"), Reroute.choose(DispatchMode.SELL, "b", "s"))
        assertEquals(Reroute.Store("s"), Reroute.choose(DispatchMode.SELL, null, "s"))
        assertEquals(Reroute.Store("s"), Reroute.choose(DispatchMode.STORE, "b", "s"))
        assertEquals(Reroute.Drop, Reroute.choose(DispatchMode.SELL, null, null))
        assertEquals(Reroute.Drop, Reroute.choose(DispatchMode.STORE, "b", null))
    }

    @Test
    fun `a cache uses fixed machinery plus metals and supplies scaling with the square root of cargo space`() {
        val settings = TIHSettings.DEFAULTS.dispatch

        assertEquals(CacheCost(machinery = 15, metals = 0, supplies = 15), CacheCost.of(0f, settings))
        assertEquals(CacheCost(machinery = 15, metals = 22, supplies = 33), CacheCost.of(500f, settings))
        assertEquals(CacheCost(machinery = 15, metals = 30, supplies = 40), CacheCost.of(1_000f, settings))
        assertEquals(CacheCost(machinery = 15, metals = 60, supplies = 65), CacheCost.of(4_000f, settings))
        assertEquals(CacheCost(machinery = 15, metals = 93, supplies = 92), CacheCost.of(9_472f, settings))
        assertEquals(450f, CargoRoom(300f, 100f, 50f).totalSpace)

        val free = settings.copy(cacheMachinery = 0, cacheSupplies = 0, cacheMetalsPer1000 = 0, cacheSuppliesPer1000 = 0)
        assertTrue(CacheCost.of(5_000f, free).isEmpty)
    }
}
