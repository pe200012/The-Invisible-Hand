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
    private val food = stub<CommodityOnMarketAPI> { if (it == "getId") "food" else error(it) }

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
    fun `empty or due submarkets and custom plugins refresh when scanning`() {
        val notDue = object : BaseSubmarketPlugin() {
            override fun okToUpdateShipsAndWeapons() = false
        }
        val due = object : BaseSubmarketPlugin() {
            override fun okToUpdateShipsAndWeapons() = true
        }
        val custom = stub<SubmarketPlugin> { error(it) }
        val emptyCargo = stub<CargoAPI> { method ->
            when (method) {
                "isEmpty" -> true
                "getMothballedShips" -> null
                else -> error(method)
            }
        }
        val nonEmptyCargo = stub<CargoAPI> { method ->
            when (method) {
                "isEmpty" -> false
                "getMothballedShips" -> null
                else -> error(method)
            }
        }

        val cases = listOf(
            notDue to emptyCargo,
            due to nonEmptyCargo,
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
