package theinvisiblehand.core.trade

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import theinvisiblehand.core.settings.SearchSettings
import theinvisiblehand.core.settings.TIHSettings

class RouteSearchTest {

    private val defaults = TIHSettings.DEFAULTS.search

    private fun market(id: String, x: Float, size: Int = 6, vararg quotes: Pair<String, CommodityQuote>) =
        MarketView(id, id, size, "sys_$id", x, 0f, disrupted = false, quotes = mapOf(*quotes))

    private val food = CommodityInfo("food", 1f, storedAsFuel = false)
    private val fuel = CommodityInfo("fuel", 0f, storedAsFuel = true) // the game gives fuel no cargo space

    private val linearPrices = object : PriceModel {
        lateinit var markets: Map<String, MarketView>
        override fun buyTotal(marketId: String, commodityId: String, quantity: Int) =
            markets.getValue(marketId).quote(commodityId)!!.unitBuyPrice * quantity
        override fun sellTotal(marketId: String, commodityId: String, quantity: Int) =
            markets.getValue(marketId).quote(commodityId)!!.unitSellPrice * quantity
    }

    /** Fleet sits at x = 0; days = 2 per light-year. */
    private fun travel(markets: Map<String, MarketView>) = object : TravelModel {
        override fun daysFromFleet(marketId: String) = lyFromFleet(marketId) * 2f
        override fun lyFromFleet(marketId: String) = markets.getValue(marketId).hyperX
        override fun days(fromMarketId: String, toMarketId: String) = ly(fromMarketId, toMarketId) * 2f
        override fun ly(fromMarketId: String, toMarketId: String) =
            markets.getValue(fromMarketId).lyTo(markets.getValue(toMarketId))
    }

    private fun search(
        markets: List<MarketView>,
        settings: SearchSettings = defaults,
        logistics: FleetLogistics = FleetLogistics(1_000f, 0f, 2f),
        commodities: List<CommodityInfo> = listOf(food, fuel),
        prices: PriceModel = linearPrices,
    ): RouteSearch {
        val byId = markets.associateBy { it.id }
        linearPrices.markets = byId
        return RouteSearch(markets, commodities, travel(byId), prices, logistics, 25f, settings)
    }

    /** Each unit bought costs more than the last, and each unit sold fetches less: totals are quadratic in the quantity. */
    private fun curvedPrices(buy: Float, buyRise: Float, sell: Float, sellDrop: Float) = object : PriceModel {
        override fun buyTotal(marketId: String, commodityId: String, quantity: Int) = buy * quantity + buyRise * quantity * quantity
        override fun sellTotal(marketId: String, commodityId: String, quantity: Int) = sell * quantity - sellDrop * quantity * quantity
    }

    private val a = market("a", 0f, quotes = arrayOf("food" to CommodityQuote(10f, 8f, excess = 500, deficit = 0)))
    private val b = market("b", 2f, quotes = arrayOf("food" to CommodityQuote(30f, 25f, excess = 0, deficit = 400)))

    @Test
    fun `quantity is capped by market flow and profit is net of the fuel the trip burns`() {
        val leg = search(listOf(a, b)).candidates(SearchOrigin.Fleet, 1e6f, FlowUsage(), 5).single().leg

        // fuel: 2 per light-year over 2 light-years at 25 each
        assertEquals(TradeLeg("a", "b", "food", 400, 4_000f, 10_000f, 5_900f, 4f), leg)
    }

    @Test
    fun `a trade buys the quantity that earns most when a full hold would sell at a loss`() {
        val seller = market("a", 0f, quotes = arrayOf("food" to CommodityQuote(10f, 8f, 0, 0, supplied = true)))
        val buyer = market("b", 2f, quotes = arrayOf("food" to CommodityQuote(30f, 25f, 0, 0, demanded = true)))
        // margin = 15q - 0.02q²: negative for the full 1000 units, largest at 375
        val prices = curvedPrices(buy = 10f, buyRise = 0.01f, sell = 25f, sellDrop = 0.01f)

        val leg = search(listOf(seller, buyer), prices = prices).candidates(SearchOrigin.Fleet, 1e6f, FlowUsage(), 5).single().leg

        assertEquals(375, leg.quantity)
    }

    @Test
    fun `a price trade shrinks until its margin clears the safety margin`() {
        val seller = market("a", 0f, quotes = arrayOf("food" to CommodityQuote(100f, 90f, 0, 0, supplied = true)))
        val buyer = market("b", 0.1f, quotes = arrayOf("food" to CommodityQuote(130f, 120f, 0, 0, demanded = true)))
        // margin = 20q - 0.11q² peaks at 91 units, where it is under 10 percent of the cost; 83 units clear it
        val prices = curvedPrices(buy = 100f, buyRise = 0.1f, sell = 120f, sellDrop = 0.01f)

        val leg = search(listOf(seller, buyer), prices = prices).candidates(SearchOrigin.Fleet, 1e6f, FlowUsage(), 5).single().leg

        assertEquals(83, leg.quantity)
    }

    @Test
    fun `price differences count when there is no excess or shortage`() {
        val seller = market("a", 0f, quotes = arrayOf("food" to CommodityQuote(10f, 8f, 0, 0, supplied = true)))
        val buyer = market("b", 2f, quotes = arrayOf("food" to CommodityQuote(30f, 25f, 0, 0, demanded = true)))

        assertEquals(1_000, search(listOf(seller, buyer)).candidates(SearchOrigin.Fleet, 1e6f, FlowUsage(), 5).single().leg.quantity)
        assertTrue(search(listOf(seller, buyer), defaults.copy(imbalancesOnly = true))
            .candidates(SearchOrigin.Fleet, 1e6f, FlowUsage(), 5).isEmpty())
    }

    @Test
    fun `a small shortage no longer caps the sale unless only imbalances are traded`() {
        val buyer = market("b", 2f, quotes = arrayOf("food" to CommodityQuote(30f, 25f, 0, 100, demanded = true)))

        assertEquals(500, search(listOf(a, buyer)).candidates(SearchOrigin.Fleet, 1e6f, FlowUsage(), 5).single().leg.quantity)
        assertEquals(100, search(listOf(a, buyer), defaults.copy(imbalancesOnly = true))
            .candidates(SearchOrigin.Fleet, 1e6f, FlowUsage(), 5).single().leg.quantity)
    }

    @Test
    fun `a claimed market side is closed to price trades`() {
        val seller = market("a", 0f, quotes = arrayOf("food" to CommodityQuote(10f, 8f, 0, 0, supplied = true)))
        val buyer = market("b", 2f, quotes = arrayOf("food" to CommodityQuote(30f, 25f, 0, 0, demanded = true)))
        val claimed = FlowUsage().apply { claimDeficit("b", "food", 1) }

        assertTrue(search(listOf(seller, buyer)).candidates(SearchOrigin.Fleet, 1e6f, claimed, 5).isEmpty())
    }

    @Test
    fun `price trades need the minimum margin, trades within the imbalance do not`() {
        val seller = market("a", 0f, quotes = arrayOf("food" to CommodityQuote(10f, 8f, 0, 0, supplied = true)))
        val buyer = market("b", 2f, quotes = arrayOf("food" to CommodityQuote(12f, 10.5f, 0, 0, demanded = true)))
        val diagnostics = SearchDiagnostics()

        // at any quantity the margin is 5 percent of the cost
        assertTrue(search(listOf(seller, buyer)).candidates(SearchOrigin.Fleet, 1e6f, FlowUsage(), 5, diagnostics).isEmpty())
        assertEquals(1, diagnostics.rejections["thin_price_margin"])

        val flowSeller = market("a", 0f, quotes = arrayOf("food" to CommodityQuote(10f, 8f, 1_000, 0)))
        val flowBuyer = market("b", 2f, quotes = arrayOf("food" to CommodityQuote(12f, 10.5f, 0, 1_000)))
        // margin 500 less 100 for fuel
        assertEquals(400f, search(listOf(flowSeller, flowBuyer)).candidates(SearchOrigin.Fleet, 1e6f, FlowUsage(), 5).single().leg.netProfit)
    }

    @Test
    fun `other fleets' claims reduce available flow`() {
        val flow = FlowUsage().apply { claimDeficit("b", "food", 300) }

        val leg = search(listOf(a, b)).candidates(SearchOrigin.Fleet, 1e6f, flow, 5).single().leg

        assertEquals(100, leg.quantity)
    }

    @Test
    fun `budget caps quantity`() {
        val leg = search(listOf(a, b)).candidates(SearchOrigin.Fleet, 1_005f, FlowUsage(), 5).single().leg

        assertEquals(100, leg.quantity)
    }

    @Test
    fun `routes below the minimum profit per day are rejected`() {
        val strict = defaults.copy(minProfitPerDay = 2_000f)
        val diagnostics = SearchDiagnostics()

        val found = search(listOf(a, b), strict).candidates(SearchOrigin.Fleet, 1e6f, FlowUsage(), 5, diagnostics)

        assertTrue(found.isEmpty())
        assertEquals(1, diagnostics.rejections["below_min_profit"])
    }

    @Test
    fun `blacklisted markets and commodities are ignored`() {
        assertTrue(search(listOf(a, b), defaults.copy(marketBlacklist = setOf("b")))
            .candidates(SearchOrigin.Fleet, 1e6f, FlowUsage(), 5).isEmpty())
        assertTrue(search(listOf(a, b), defaults.copy(commodityBlacklist = setOf("food")))
            .candidates(SearchOrigin.Fleet, 1e6f, FlowUsage(), 5).isEmpty())
    }

    @Test
    fun `fuel fills tank space, not cargo space`() {
        val fa = market("a", 0f, quotes = arrayOf("fuel" to CommodityQuote(10f, 8f, 500, 0)))
        val fb = market("b", 2f, quotes = arrayOf("fuel" to CommodityQuote(30f, 25f, 0, 500)))
        val logistics = FleetLogistics(cargoSpaceLeft = 1_000f, fuelSpaceLeft = 150f, fuelPerLy = 2f)

        assertEquals(150, search(listOf(fa, fb), logistics = logistics)
            .candidates(SearchOrigin.Fleet, 1e6f, FlowUsage(), 5).single().leg.quantity)
        assertTrue(search(listOf(fa, fb), defaults.copy(tradeFuel = false), logistics)
            .candidates(SearchOrigin.Fleet, 1e6f, FlowUsage(), 5).isEmpty())
    }

    @Test
    fun `search from a market only buys there`() {
        val c = market("c", 1f, quotes = arrayOf("food" to CommodityQuote(5f, 4f, excess = 500, deficit = 0)))

        val legs = search(listOf(a, b, c)).candidates(SearchOrigin.AtMarket("a"), 1e6f, FlowUsage(), 5)

        assertEquals(listOf("a"), legs.map { it.leg.sourceId }.distinct())
        assertEquals(0f, legs.single().leg.days - 4f) // no travel to the source
    }

    @Test
    fun `best sale ignores excluded markets and prefers profit per day`() {
        val near = market("near", 1f, quotes = arrayOf("food" to CommodityQuote(0f, 20f, 0, 0)))
        val far = market("far", 20f, quotes = arrayOf("food" to CommodityQuote(0f, 22f, 0, 0)))

        val sale = search(listOf(near, far)).bestSaleFor("food", 100, cargoCost = 1_000f)!!

        assertEquals("near", sale.marketId)
        assertNull(search(listOf(near)).bestSaleFor("food", 100, 1_000f, exclude = setOf("near")))
    }
}
