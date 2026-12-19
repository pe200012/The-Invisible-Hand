package theinvisiblehand

import com.fs.starfarer.api.campaign.econ.CommodityOnMarketAPI
import com.fs.starfarer.api.impl.campaign.submarkets.BaseSubmarketPlugin
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import theinvisiblehand.game.StarsectorTradeMarkets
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

    private inline fun <reified T> stub(crossinline answer: (String) -> Any?): T =
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(T::class.java)) { _, method, _ -> answer(method.name) } as T
}
