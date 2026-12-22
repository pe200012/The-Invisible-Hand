package theinvisiblehand

import com.fs.starfarer.api.campaign.CargoAPI
import com.fs.starfarer.api.campaign.SubmarketPlugin
import com.fs.starfarer.api.campaign.econ.CommodityOnMarketAPI
import com.fs.starfarer.api.campaign.econ.SubmarketAPI
import com.fs.starfarer.api.impl.campaign.submarkets.BaseSubmarketPlugin
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import theinvisiblehand.game.StarsectorTradeMarkets
import theinvisiblehand.procurement.Stock
import java.lang.reflect.Proxy

class ShelfEstimateTest {
    private val plugin = object : BaseSubmarketPlugin() {
        override fun getStockpileLimit(com: CommodityOnMarketAPI) = 15
        override fun getStockpilingAddRateMult(com: CommodityOnMarketAPI) = 0.5f
        override fun updateCargoPrePlayerInteraction() = error("Opening the shelf resets the restock clock")
    }

    private fun commodity(id: String, nonEcon: Boolean = false): CommodityOnMarketAPI =
        stub { method ->
            when (method) {
                "getId" -> id
                "isNonEcon" -> nonEcon
                "getCommodity" -> null
                else -> error(method)
            }
        }

    private val food = commodity("food")

    @Test
    fun `a slow shelf accumulates its first unit across daily estimates`() {
        for (day in 1..4) {
            plugin.sinceLastCargoUpdate = day.toFloat()
            assertEquals(if (day < 4) 0 else 1, StarsectorTradeMarkets.estimatedShelf(plugin, food, 0f, 1f))
            assertEquals(day.toFloat(), plugin.sinceLastCargoUpdate)
        }
    }

    @Test
    fun `partial stock counts toward the first unit and long absences stop at the limit`() {
        plugin.sinceLastCargoUpdate = 1f
        assertEquals(1, StarsectorTradeMarkets.estimatedShelf(plugin, food, 0.75f, 1f))
        plugin.sinceLastCargoUpdate = 90f
        assertEquals(12, StarsectorTradeMarkets.estimatedShelf(plugin, food, 5f, 0.8f))
    }

    @Test
    fun `over-limit stock decays linearly instead of snapping to the limit`() {
        val stocked = object : BaseSubmarketPlugin() {
            override fun getStockpileLimit(com: CommodityOnMarketAPI) = 100
            override fun shouldHaveCommodity(com: CommodityOnMarketAPI) = true
        }
        val unstocked = object : BaseSubmarketPlugin() {
            override fun getStockpileLimit(com: CommodityOnMarketAPI) = 100
            override fun shouldHaveCommodity(com: CommodityOnMarketAPI) = false
        }
        // Day 0 keeps full stock for both stocked and unstocked commodities.
        stocked.sinceLastCargoUpdate = 0f
        unstocked.sinceLastCargoUpdate = 0f
        assertEquals(250, StarsectorTradeMarkets.estimatedShelf(stocked, food, 250f, 1f))
        assertEquals(250, StarsectorTradeMarkets.estimatedShelf(unstocked, food, 250f, 1f))
        // After 1 day, excess 150 decays by 150 * (2 / 30) * 1 = 10 units -> 240.
        stocked.sinceLastCargoUpdate = 1f
        unstocked.sinceLastCargoUpdate = 1f
        assertEquals(240, StarsectorTradeMarkets.estimatedShelf(stocked, food, 250f, 1f))
        assertEquals(240, StarsectorTradeMarkets.estimatedShelf(unstocked, food, 250f, 1f))
        // Availability scales both limit (50) and decay rate: (250 - 50) * (2 / 30) * 1 * 0.5 = 6.67 -> 243.
        assertEquals(243, StarsectorTradeMarkets.estimatedShelf(stocked, food, 250f, 0.5f))
    }

    @Test
    fun `non-economic and meta commodities preserve current stock without capping or restocking`() {
        val zeroLimit = object : BaseSubmarketPlugin() {
            override fun getStockpileLimit(com: CommodityOnMarketAPI) = 0
            override fun shouldHaveCommodity(com: CommodityOnMarketAPI) = true
            override fun getStockpilingAddRateMult(com: CommodityOnMarketAPI) = 1f
        }
        zeroLimit.sinceLastCargoUpdate = 10f
        val nonEcon = commodity("custom_item", nonEcon = true)
        val meta = commodity("meta_item")
        // 0.98.5a marks parts as nonecon: existing stock stays visible, zero stock stays zero.
        val parts = commodity("parts", nonEcon = true)
        assertEquals(1, StarsectorTradeMarkets.estimatedShelf(zeroLimit, nonEcon, 1f, 1f))
        assertEquals(1, StarsectorTradeMarkets.estimatedShelf(zeroLimit, meta, 1f, 1f, meta = true))
        assertEquals(3, StarsectorTradeMarkets.estimatedShelf(zeroLimit, parts, 3f, 1f))
        assertEquals(0, StarsectorTradeMarkets.estimatedShelf(zeroLimit, parts, 0f, 1f))
    }

    @Test
    fun `non-empty submarkets not yet due are not refreshed when scanning`() {
        val notDue = object : BaseSubmarketPlugin() {
            override fun okToUpdateShipsAndWeapons() = false
            override fun updateCargoPrePlayerInteraction() = error("Should not refresh before restock is due")
        }
        val cargo = stub<CargoAPI> { method ->
            when (method) {
                "isEmpty" -> false
                "getMothballedShips" -> null
                else -> error(method)
            }
        }
        val sub = stub<SubmarketAPI> { method ->
            when (method) {
                "getPlugin" -> notDue
                "getCargo" -> cargo
                else -> error(method)
            }
        }
        var refreshed = false
        assertFalse(Stock.refreshIfDue(sub) { refreshed = true })
        assertFalse(refreshed)
    }

    @Test
    fun `empty submarkets not yet due do not reset their restock clock across repeated scans`() {
        val notDue = object : BaseSubmarketPlugin() {
            override fun getStockpileLimit(com: CommodityOnMarketAPI) = 15
            override fun getStockpilingAddRateMult(com: CommodityOnMarketAPI) = 0.5f
            override fun okToUpdateShipsAndWeapons() = false
            override fun updateCargoPrePlayerInteraction() = error("Should not refresh before restock is due")
        }
        val emptyCargo = stub<CargoAPI> { method ->
            when (method) {
                "isEmpty" -> true
                "getMothballedShips" -> null
                else -> error(method)
            }
        }
        val sub = stub<SubmarketAPI> { method ->
            when (method) {
                "getPlugin" -> notDue
                "getCargo" -> emptyCargo
                else -> error(method)
            }
        }
        var calls = 0
        for (day in 1..4) {
            notDue.sinceLastCargoUpdate = day.toFloat()
            assertFalse(Stock.refreshIfDue(sub) {
                calls++
                notDue.sinceLastCargoUpdate = 0f
            })
            assertEquals(if (day < 4) 0 else 1, StarsectorTradeMarkets.estimatedShelf(notDue, food, 0f, 1f))
        }
        assertEquals(0, calls)
    }

    @Test
    fun `due submarkets and custom plugins refresh when scanning`() {
        val due = object : BaseSubmarketPlugin() {
            override fun okToUpdateShipsAndWeapons() = true
        }
        val fresh = object : BaseSubmarketPlugin() {}
        val custom = stub<SubmarketPlugin> { error(it) }
        val nonEmptyCargo = stub<CargoAPI> { method ->
            when (method) {
                "isEmpty" -> false
                "getMothballedShips" -> null
                else -> error(method)
            }
        }

        val cases = listOf(
            due to nonEmptyCargo,
            fresh to nonEmptyCargo,
            custom to nonEmptyCargo,
        )
        for ((subPlugin, subCargo) in cases) {
            val sub = stub<SubmarketAPI> { method ->
                when (method) {
                    "getPlugin" -> subPlugin
                    "getCargo" -> subCargo
                    else -> error(method)
                }
            }
            var calls = 0
            assertTrue(Stock.refreshIfDue(sub) { calls++ })
            assertEquals(1, calls)
        }
    }

    private inline fun <reified T> stub(crossinline answer: (String) -> Any?): T =
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(T::class.java)) { _, method, _ -> answer(method.name) } as T
}
