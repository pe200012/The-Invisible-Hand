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

    @Test
    fun `later hops use continuationSearch without the first hop's shadow price`() {
        // First hop a->b earns 150% over 4 days (~1,100/day after shadow price).
        // Continuation b->c (1,000 metals at 100 -> 107) earns ~1,725/day (lifts the 2-hop average)
        // at ~1.75%/day ROI: passes minMarginPerDay, but would fail the first hop's 3%/day shadow price.
        val markets = listOf(
            market("a", 0f, "food" to CommodityQuote(10f, 8f, 300, 0, shelf = 300)),
            market("b", 2f, "food" to CommodityQuote(30f, 25f, 0, 300), "metals" to CommodityQuote(100f, 90f, 1_000, 0, shelf = 1_000)),
            market("c", 4f, "metals" to CommodityQuote(120f, 107f, 0, 1_000)),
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
        val commodities = listOf(CommodityInfo("food", 1f, false), CommodityInfo("metals", 1f, false))
        val logistics = FleetLogistics(1_000f, 0f, 2f)
        val firstHop = RouteSearch(markets, commodities, travel, prices, logistics, 25f, settings.search, budgetShadowPricePerDay = 0.03f)
        val continuation = RouteSearch(markets, commodities, travel, prices, logistics, 25f, settings.search, budgetShadowPricePerDay = 0f)

        val shadowedAll = TradePlanner(settings.planning).plan(firstHop, 1e6f, 1f, 1e6f, FlowUsage())!!
        assertEquals(listOf("a" to "b"), shadowedAll.legs.map { it.sourceId to it.destId })

        val unshadowedContinuation = TradePlanner(settings.planning).plan(firstHop, 1e6f, 1f, 1e6f, FlowUsage(), continuationSearch = continuation)!!
        assertEquals(listOf("a" to "b", "b" to "c"), unshadowedContinuation.legs.map { it.sourceId to it.destId })
    }
}
