package theinvisiblehand.core.trade

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import theinvisiblehand.core.settings.TIHSettings

class TradePlannerTest {

    private fun market(id: String, x: Float, vararg quotes: Pair<String, CommodityQuote>) =
        MarketView(id, id, 6, "sys_$id", x, 0f, false, mapOf(*quotes))

    @Test
    fun `chains legs that start where the previous one ended`() {
        val markets = listOf(
            market("a", 0f, "food" to CommodityQuote(10f, 8f, 300, 0, shelf = 300)),
            market("b", 2f, "food" to CommodityQuote(30f, 25f, 0, 300), "metals" to CommodityQuote(20f, 15f, 300, 0, shelf = 300)),
            market("c", 4f, "metals" to CommodityQuote(60f, 50f, 0, 300)),
        )
        val byId = markets.associateBy { it.id }
        val prices = object : PriceModel {
            override fun buyTotal(marketId: String, commodityId: String, quantity: Int) =
                byId.getValue(marketId).quote(commodityId)!!.unitBuyPrice * quantity
            override fun sellTotal(marketId: String, commodityId: String, quantity: Int) =
                byId.getValue(marketId).quote(commodityId)!!.unitSellPrice * quantity
        }
        val travel = object : TravelModel {
            override fun daysFromFleet(marketId: String) = byId.getValue(marketId).hyperX * 2f
            override fun lyFromFleet(marketId: String) = byId.getValue(marketId).hyperX
            override fun days(fromMarketId: String, toMarketId: String) = ly(fromMarketId, toMarketId) * 2f
            override fun ly(fromMarketId: String, toMarketId: String) = byId.getValue(fromMarketId).lyTo(byId.getValue(toMarketId))
        }
        val settings = TIHSettings.DEFAULTS
        val search = RouteSearch(
            markets,
            listOf(CommodityInfo("food", 1f, false), CommodityInfo("metals", 1f, false)),
            travel, prices, FleetLogistics(1_000f, 0f, 2f), 25f, settings.search,
        )

        val plan = TradePlanner(settings.planning).plan(search, 1e6f, 1f, 1e6f, FlowUsage())!!

        assertEquals(listOf("a" to "b", "b" to "c"), plan.legs.map { it.sourceId to it.destId })
    }
}
