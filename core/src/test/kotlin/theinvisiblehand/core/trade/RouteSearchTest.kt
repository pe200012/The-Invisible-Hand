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
    private val metals = CommodityInfo("metals", 1f, storedAsFuel = false)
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
        allowBlackMarkets: Boolean = false,
        budgetShadowPricePerDay: Float = 0f,
    ): RouteSearch {
        val byId = markets.associateBy { it.id }
        linearPrices.markets = byId
        return RouteSearch(markets, commodities, travel(byId), prices, logistics, 25f, settings, allowBlackMarkets, budgetShadowPricePerDay)
    }

    /** Each unit bought costs more than the last, and each unit sold fetches less: totals are quadratic in the quantity. */
    private fun curvedPrices(buy: Float, buyRise: Float, sell: Float, sellDrop: Float) = object : PriceModel {
        override fun buyTotal(marketId: String, commodityId: String, quantity: Int) = buy * quantity + buyRise * quantity * quantity
        override fun sellTotal(marketId: String, commodityId: String, quantity: Int) = sell * quantity - sellDrop * quantity * quantity
    }

    private val a = market("a", 0f, quotes = arrayOf("food" to CommodityQuote(10f, 8f, excess = 500, deficit = 0, shelf = 500)))
    private val b = market("b", 2f, quotes = arrayOf("food" to CommodityQuote(30f, 25f, excess = 0, deficit = 400)))

    @Test
    fun `both imbalance and price routes fit the unreserved shelf even on later legs`() {
        for (strict in listOf(false, true)) {
            val food = a.quote("food")!!.copy(shelf = 170, supplied = true, excess = if (strict) 500 else 0)
            val seller = market("a", 0f, quotes = arrayOf("food" to food))
            val search = search(listOf(seller, b), defaults.copy(imbalancesOnly = strict))
            for (origin in listOf(SearchOrigin.Fleet, SearchOrigin.AtMarket("a"))) {
                val flow = FlowUsage().apply { reserve("a", "food", 50) }
                val leg = search.candidates(origin, 1e6f, flow.copy(), 5).single().leg
                assertEquals(120, leg.lots.single().quantity)
                flow.reserve("a", "food", 120)
                assertTrue(search.candidates(origin, 1e6f, flow, 5).isEmpty())
            }
        }
    }

    @Test
    fun `permission applies at both ends of a trade and when rerouting cargo`() {
        for (blackBuy in listOf(false, true)) {
            val source = market("a", 0f, quotes = arrayOf("food" to a.quote("food")!!.copy(blackMarket = blackBuy)))
            val dest = market("b", 2f, quotes = arrayOf("food" to b.quote("food")!!.copy(blackMarket = !blackBuy)))
            val markets = listOf(source, dest)
            val closed = search(markets)
            val open = search(markets, allowBlackMarkets = true)
            for (origin in listOf(SearchOrigin.Fleet, SearchOrigin.AtMarket("a"))) {
                assertTrue(closed.candidates(origin, 1e6f, FlowUsage(), 5).isEmpty())
                val lot = open.candidates(origin, 1e6f, FlowUsage(), 5).single().leg.lots.single()
                assertEquals(blackBuy, lot.blackMarketBuy)
                assertEquals(!blackBuy, lot.blackMarketSale)
            }
            val cargo = mapOf("food" to 500)
            assertNull(closed.saleAt(if (blackBuy) "a" else "b", cargo, 5000f))
            assertEquals("b", open.bestSaleFor(cargo, 5000f)!!.marketId)
        }
    }

    @Test
    fun `legal goods keep both open market quotes when black markets are enabled`() {
        val leg = search(listOf(a, b), allowBlackMarkets = true).candidates(SearchOrigin.Fleet, 1e6f, FlowUsage(), 5).single().leg
        assertEquals(Lot("food", 400, 4_000f, 10_000f), leg.lots.single())
    }

    @Test
    fun `quantity is capped by market flow and profit is net of the fuel the trip burns`() {
        val leg = search(listOf(a, b)).candidates(SearchOrigin.Fleet, 1e6f, FlowUsage(), 5).single().leg

        // fuel: 2 per light-year over 2 light-years at 25 each
        assertEquals(TradeLeg("a", "b", listOf(Lot("food", 400, 4_000f, 10_000f)), 5_900f, 4f), leg)
    }

    @Test
    fun `a trade buys the quantity that earns most when a full hold would sell at a loss`() {
        val seller = market("a", 0f, quotes = arrayOf("food" to CommodityQuote(10f, 8f, 0, 0, supplied = true, shelf = 1_000)))
        val buyer = market("b", 2f, quotes = arrayOf("food" to CommodityQuote(30f, 25f, 0, 0, demanded = true)))
        // margin = 15q - 0.02q²: negative for the full 1000 units, largest at 375
        val prices = curvedPrices(buy = 10f, buyRise = 0.01f, sell = 25f, sellDrop = 0.01f)

        val leg = search(listOf(seller, buyer), prices = prices).candidates(SearchOrigin.Fleet, 1e6f, FlowUsage(), 5).single().leg

        assertEquals(375, leg.lots.single().quantity)
    }

    @Test
    fun `a price trade shrinks until its margin clears the safety margin`() {
        val seller = market("a", 0f, quotes = arrayOf("food" to CommodityQuote(100f, 90f, 0, 0, supplied = true, shelf = 1_000)))
        val buyer = market("b", 0.1f, quotes = arrayOf("food" to CommodityQuote(130f, 120f, 0, 0, demanded = true)))
        // margin = 20q - 0.11q² peaks at 91 units, where it is under 10 percent of the cost; 83 units clear it
        val prices = curvedPrices(buy = 100f, buyRise = 0.1f, sell = 120f, sellDrop = 0.01f)

        val leg = search(listOf(seller, buyer), prices = prices).candidates(SearchOrigin.Fleet, 1e6f, FlowUsage(), 5).single().leg

        assertEquals(83, leg.lots.single().quantity)
    }

    @Test
    fun `price differences count when there is no excess or shortage`() {
        val seller = market("a", 0f, quotes = arrayOf("food" to CommodityQuote(10f, 8f, 0, 0, supplied = true, shelf = 1_000)))
        val buyer = market("b", 2f, quotes = arrayOf("food" to CommodityQuote(30f, 25f, 0, 0, demanded = true)))

        assertEquals(1_000, search(listOf(seller, buyer)).candidates(SearchOrigin.Fleet, 1e6f, FlowUsage(), 5).single().leg.lots.single().quantity)
        assertTrue(search(listOf(seller, buyer), defaults.copy(imbalancesOnly = true))
            .candidates(SearchOrigin.Fleet, 1e6f, FlowUsage(), 5).isEmpty())
    }

    @Test
    fun `a small shortage no longer caps the sale unless only imbalances are traded`() {
        val buyer = market("b", 2f, quotes = arrayOf("food" to CommodityQuote(30f, 25f, 0, 100, demanded = true)))

        assertEquals(500, search(listOf(a, buyer)).candidates(SearchOrigin.Fleet, 1e6f, FlowUsage(), 5).single().leg.lots.single().quantity)
        assertEquals(100, search(listOf(a, buyer), defaults.copy(imbalancesOnly = true))
            .candidates(SearchOrigin.Fleet, 1e6f, FlowUsage(), 5).single().leg.lots.single().quantity)
    }

    @Test
    fun `prior claims shift marginal prices instead of locking out price trades`() {
        val seller = market("a", 0f, quotes = arrayOf("food" to CommodityQuote(10f, 8f, 0, 0, supplied = true, shelf = 1_000)))
        val buyer = market("b", 2f, quotes = arrayOf("food" to CommodityQuote(30f, 25f, 0, 0, demanded = true)))
        // Total margin over (prior + q) is 15(prior+q) - 0.02(prior+q)^2, peaking at 375 total units.
        val prices = curvedPrices(buy = 10f, buyRise = 0.01f, sell = 25f, sellDrop = 0.01f)

        val partial = FlowUsage().apply {
            claimExcess("a", "food", 200)
            claimDeficit("b", "food", 200)
        }
        val second = search(listOf(seller, buyer), prices = prices).candidates(SearchOrigin.Fleet, 1e6f, partial, 5).single().leg
        val lot = second.lots.single()
        assertEquals(175, lot.quantity)
        assertEquals(prices.buyTotal("a", "food", 375) - prices.buyTotal("a", "food", 200), lot.buyCost, 0.01f)
        assertEquals(prices.sellTotal("b", "food", 375) - prices.sellTotal("b", "food", 200), lot.sellRevenue, 0.01f)

        val exhausted = FlowUsage().apply {
            claimExcess("a", "food", 375)
            claimDeficit("b", "food", 375)
        }
        assertTrue(search(listOf(seller, buyer), prices = prices).candidates(SearchOrigin.Fleet, 1e6f, exhausted, 5).isEmpty())
    }

    @Test
    fun `claims subtract from the market cap on price trades`() {
        val seller = market("a", 0f, size = 3, quotes = arrayOf("food" to CommodityQuote(10f, 8f, 0, 0, supplied = true, shelf = 1_000)))
        val buyer = market("b", 2f, size = 3, quotes = arrayOf("food" to CommodityQuote(30f, 25f, 0, 0, demanded = true)))
        val cap = 3 * 3 * defaults.quantityQuadratic + 3 * defaults.quantityLinear

        val partial = FlowUsage().apply { claimDeficit("b", "food", cap - 40) }
        val leg = search(listOf(seller, buyer)).candidates(SearchOrigin.Fleet, 1e6f, partial, 5).single().leg
        assertEquals(40, leg.lots.single().quantity)

        val full = FlowUsage().apply { claimDeficit("b", "food", cap) }
        assertTrue(search(listOf(seller, buyer)).candidates(SearchOrigin.Fleet, 1e6f, full, 5).isEmpty())
    }

    @Test
    fun `price trades need the minimum margin, trades within the imbalance do not`() {
        val seller = market("a", 0f, quotes = arrayOf("food" to CommodityQuote(10f, 8f, 0, 0, supplied = true, shelf = 1_000)))
        val buyer = market("b", 2f, quotes = arrayOf("food" to CommodityQuote(12f, 10.5f, 0, 0, demanded = true)))
        val diagnostics = SearchDiagnostics()

        // at any quantity the margin is 5 percent of the cost
        assertTrue(search(listOf(seller, buyer)).candidates(SearchOrigin.Fleet, 1e6f, FlowUsage(), 5, diagnostics).isEmpty())
        assertEquals(1, diagnostics.rejections["thin_price_margin"])

        val flowSeller = market("a", 0f, quotes = arrayOf("food" to CommodityQuote(10f, 8f, 1_000, 0, shelf = 1_000)))
        val flowBuyer = market("b", 2f, quotes = arrayOf("food" to CommodityQuote(12f, 10.5f, 0, 1_000)))
        // margin 500 less 100 for fuel
        assertEquals(400f, search(listOf(flowSeller, flowBuyer)).candidates(SearchOrigin.Fleet, 1e6f, FlowUsage(), 5).single().leg.netProfit)
    }

    /** A sells food at 10 and metals at 20, B pays 25 and 45; [units] of each is in excess at A and short at B. */
    private fun foodAndMetals(units: Int): List<MarketView> = listOf(
        market("a", 0f, quotes = arrayOf(
            "food" to CommodityQuote(10f, 8f, excess = units, deficit = 0, shelf = units),
            "metals" to CommodityQuote(20f, 18f, excess = units, deficit = 0, shelf = units),
        )),
        market("b", 2f, quotes = arrayOf(
            "food" to CommodityQuote(30f, 25f, excess = 0, deficit = units),
            "metals" to CommodityQuote(50f, 45f, excess = 0, deficit = units),
        )),
    )

    private fun LegCandidate.goods() = leg.lots.associate { it.commodityId to it.quantity }

    @Test
    fun `a leg fills the room its best commodity leaves with other commodities for the same market`() {
        val found = search(foodAndMetals(300), commodities = listOf(food, metals)).candidates(SearchOrigin.Fleet, 1e6f, FlowUsage(), 5)

        assertEquals(mapOf("food" to 300, "metals" to 300), found.single().goods())
    }

    @Test
    fun `when the holds run out, the commodity earning most per unit of room goes first`() {
        val logistics = FleetLogistics(cargoSpaceLeft = 500f, fuelSpaceLeft = 0f, fuelPerLy = 2f)

        val found = search(foodAndMetals(300), logistics = logistics, commodities = listOf(food, metals))
            .candidates(SearchOrigin.Fleet, 1e6f, FlowUsage(), 5)

        // metals earn 25 per unit, food 15
        assertEquals(mapOf("metals" to 300, "food" to 200), found.single().goods())
    }

    @Test
    fun `a commodity adding under 5 percent of the trip's margin is left out`() {
        val markets = listOf(
            market("a", 0f, quotes = arrayOf("food" to CommodityQuote(10f, 8f, 20, 0, shelf = 20), "metals" to CommodityQuote(20f, 18f, 300, 0, shelf = 300))),
            market("b", 2f, quotes = arrayOf("food" to CommodityQuote(30f, 25f, 0, 20), "metals" to CommodityQuote(50f, 45f, 0, 300))),
        )

        val found = search(markets, commodities = listOf(food, metals)).candidates(SearchOrigin.Fleet, 1e6f, FlowUsage(), 5)

        // food would add 300 to the 7,500 metals earn
        assertEquals(mapOf("metals" to 300), found.single().goods())
    }

    @Test
    fun `fuel travels in the tanks alongside the cargo`() {
        val markets = listOf(
            market("a", 0f, quotes = arrayOf("food" to CommodityQuote(10f, 8f, 400, 0, shelf = 400), "fuel" to CommodityQuote(10f, 8f, 500, 0, shelf = 500))),
            market("b", 2f, quotes = arrayOf("food" to CommodityQuote(30f, 25f, 0, 400), "fuel" to CommodityQuote(30f, 25f, 0, 500))),
        )
        val logistics = FleetLogistics(cargoSpaceLeft = 1_000f, fuelSpaceLeft = 150f, fuelPerLy = 2f)

        val found = search(markets, logistics = logistics).candidates(SearchOrigin.Fleet, 1e6f, FlowUsage(), 5)

        assertEquals(mapOf("food" to 400, "fuel" to 150), found.single().goods())
    }

    @Test
    fun `commodities that each earn too little alone can make a leg together`() {
        // per day after 100 for fuel, with the economy bonus: food alone 56, metals alone 113, both 197
        val strict = defaults.copy(minProfitPerDay = 150f)

        val found = search(foodAndMetals(20), strict, commodities = listOf(food, metals)).candidates(SearchOrigin.Fleet, 1e6f, FlowUsage(), 5)

        assertEquals(mapOf("food" to 20, "metals" to 20), found.single().goods())
    }

    @Test
    fun `other fleets' claims reduce available flow`() {
        val flow = FlowUsage().apply { claimDeficit("b", "food", 300) }

        val leg = search(listOf(a, b)).candidates(SearchOrigin.Fleet, 1e6f, flow, 5).single().leg

        assertEquals(100, leg.lots.single().quantity)
    }

    @Test
    fun `budget caps quantity`() {
        val leg = search(listOf(a, b)).candidates(SearchOrigin.Fleet, 1_005f, FlowUsage(), 5).single().leg

        assertEquals(100, leg.lots.single().quantity)
    }

    @Test
    fun `a trip must earn the minimum margin for every day it takes`() {
        val source = market("a", 0f, quotes = arrayOf("food" to CommodityQuote(100f, 90f, excess = 500, deficit = 0, shelf = 500)))
        val far = market("far", 10f, quotes = arrayOf("food" to CommodityQuote(120f, 115f, excess = 0, deficit = 400)))

        // 20 days: 6,000 of margin less 500 of fuel is 13.75 percent of the 40,000 cargo; 1 percent a day asks 20.
        assertTrue(search(listOf(source, far)).candidates(SearchOrigin.Fleet, 1e6f, FlowUsage(), 5).isEmpty())
        val lenient = defaults.copy(minMarginPerDay = 0f)
        assertEquals("far", search(listOf(source, far), lenient).candidates(SearchOrigin.Fleet, 1e6f, FlowUsage(), 5).single().leg.destId)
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
        val fa = market("a", 0f, quotes = arrayOf("fuel" to CommodityQuote(10f, 8f, 500, 0, shelf = 500)))
        val fb = market("b", 2f, quotes = arrayOf("fuel" to CommodityQuote(30f, 25f, 0, 500)))
        val logistics = FleetLogistics(cargoSpaceLeft = 1_000f, fuelSpaceLeft = 150f, fuelPerLy = 2f)

        assertEquals(150, search(listOf(fa, fb), logistics = logistics)
            .candidates(SearchOrigin.Fleet, 1e6f, FlowUsage(), 5).single().leg.lots.single().quantity)
        assertTrue(search(listOf(fa, fb), defaults.copy(tradeFuel = false), logistics)
            .candidates(SearchOrigin.Fleet, 1e6f, FlowUsage(), 5).isEmpty())
    }

    @Test
    fun `search from a market only buys there`() {
        val c = market("c", 1f, quotes = arrayOf("food" to CommodityQuote(5f, 4f, excess = 500, deficit = 0, shelf = 500)))

        val legs = search(listOf(a, b, c)).candidates(SearchOrigin.AtMarket("a"), 1e6f, FlowUsage(), 5)

        assertEquals(listOf("a"), legs.map { it.leg.sourceId }.distinct())
        assertEquals(0f, legs.single().leg.days - 4f) // no travel to the source
    }

    @Test
    fun `best sale ignores excluded markets and prefers profit per day`() {
        val near = market("near", 1f, quotes = arrayOf("food" to CommodityQuote(0f, 20f, 0, 0)))
        val far = market("far", 20f, quotes = arrayOf("food" to CommodityQuote(0f, 22f, 0, 0)))

        val sale = search(listOf(near, far)).bestSaleFor(mapOf("food" to 100), cargoCost = 1_000f)!!

        assertEquals("near", sale.marketId)
        assertNull(search(listOf(near)).bestSaleFor(mapOf("food" to 100), 1_000f, exclude = setOf("near")))
    }

    @Test
    fun `budget shadow price prefers higher return on capital over capital-heavy routes`() {
        // Both trips take 4 days (2 ly).
        // Heavy route (a -> heavy): costs 100_000, earns 12_000 gross (3% per day).
        // Light route (a -> light): costs 20_000, earns 10_000 gross (12.5% per day).
        val src = market("a", 0f, quotes = arrayOf(
            "food" to CommodityQuote(20f, 18f, excess = 1_000, deficit = 0, shelf = 1_000),
            "metals" to CommodityQuote(100f, 90f, excess = 1_000, deficit = 0, shelf = 1_000),
        ))
        val heavy = market("heavy", 2f, quotes = arrayOf("metals" to CommodityQuote(120f, 112f, excess = 0, deficit = 1_000)))
        val light = market("light", 2f, quotes = arrayOf("food" to CommodityQuote(35f, 30f, excess = 0, deficit = 1_000)))
        val markets = listOf(src, heavy, light)

        val unconstrained = search(markets, commodities = listOf(food, metals))
            .candidates(SearchOrigin.Fleet, 1e6f, FlowUsage(), 5).first().leg
        assertEquals("heavy", unconstrained.destId)

        val tightCapital = search(markets, commodities = listOf(food, metals), budgetShadowPricePerDay = 0.02f)
            .candidates(SearchOrigin.Fleet, 1e6f, FlowUsage(), 5).first().leg
        assertEquals("light", tightCapital.destId)
    }

    @Test
    fun `budget shadow price trims low-margin tail units on curved prices`() {
        val seller = market("a", 0f, quotes = arrayOf("food" to CommodityQuote(10f, 8f, 0, 0, supplied = true, shelf = 1_000)))
        val buyer = market("b", 2f, quotes = arrayOf("food" to CommodityQuote(30f, 25f, 0, 0, demanded = true)))
        val prices = curvedPrices(buy = 10f, buyRise = 0.01f, sell = 25f, sellDrop = 0.01f)

        val normal = search(listOf(seller, buyer), prices = prices)
            .candidates(SearchOrigin.Fleet, 1e6f, FlowUsage(), 5).single().leg.lots.single()
        val trimmed = search(listOf(seller, buyer), prices = prices, budgetShadowPricePerDay = 0.03f)
            .candidates(SearchOrigin.Fleet, 1e6f, FlowUsage(), 5).single().leg.lots.single()

        assertEquals(375, normal.quantity)
        assertTrue(trimmed.quantity in 300 until normal.quantity)
        assertTrue(trimmed.buyCost < normal.buyCost)
    }

    @Test
    fun `recent completed trades cap flow without shifting live prices twice`() {
        val seller = market("a", 0f, quotes = arrayOf("food" to CommodityQuote(10f, 8f, 0, 0, supplied = true, shelf = 1_000)))
        val buyer = market("b", 2f, quotes = arrayOf("food" to CommodityQuote(30f, 25f, 0, 0, demanded = true)))
        // Live prices already include 200 previously traded units; peak margin over the remaining curve is 175 units.
        val base = curvedPrices(buy = 10f, buyRise = 0.01f, sell = 25f, sellDrop = 0.01f)
        val liveAfter200 = object : PriceModel {
            override fun buyTotal(marketId: String, commodityId: String, quantity: Int) =
                base.buyTotal(marketId, commodityId, 200 + quantity) - base.buyTotal(marketId, commodityId, 200)
            override fun sellTotal(marketId: String, commodityId: String, quantity: Int) =
                base.sellTotal(marketId, commodityId, 200 + quantity) - base.sellTotal(marketId, commodityId, 200)
        }
        val recent = FlowUsage().apply {
            claimRecentBuy("a", "food", 200)
            claimRecentSell("b", "food", 200)
        }

        val leg = search(listOf(seller, buyer), prices = liveAfter200).candidates(SearchOrigin.Fleet, 1e6f, recent, 5).single().leg
        assertEquals(175, leg.lots.single().quantity)
    }

    @Test
    fun `floored unit prices tying at one unit do not reject a profitable batch`() {
        val seller = market("a", 0f, quotes = arrayOf("food" to CommodityQuote(9f, 8f, 0, 0, supplied = true, shelf = 1_000)))
        val buyer = market("b", 2f, quotes = arrayOf("food" to CommodityQuote(11f, 9f, 0, 0, demanded = true)))
        // Floored totals: after 300 pending buys, 1-unit marginal buy/sell both floor to 9,
        // while 1,000 units cost 8,503 and sell for 9,668 (+1,165, >10% price-trade safety margin).
        val flooredPrices = object : PriceModel {
            override fun buyTotal(marketId: String, commodityId: String, quantity: Int): Float =
                kotlin.math.floor(8.503 * quantity).toFloat()
            override fun sellTotal(marketId: String, commodityId: String, quantity: Int): Float =
                kotlin.math.floor(9.668 * quantity).toFloat()
        }
        val pending = FlowUsage().apply { claimExcess("a", "food", 300) }
        assertEquals(9f, flooredPrices.buyTotal("a", "food", 1, 300))
        assertEquals(9f, flooredPrices.sellTotal("b", "food", 1, 0))

        val leg = search(listOf(seller, buyer), prices = flooredPrices)
            .candidates(SearchOrigin.Fleet, 1e6f, pending, 5).single().leg
        assertEquals(1_000, leg.lots.single().quantity)
        assertTrue(leg.netProfit > 1_000f)
    }

    @Test
    fun `claimed high-price markets do not crowd out a ninth profitable destination`() {
        val seller = market("a", 0f, quotes = arrayOf("food" to CommodityQuote(10f, 8f, 1_000, 0, supplied = true, shelf = 1_000)))
        // Eight destinations advertise 25/unit but already have 800 units claimed, pushing their marginal sell price to ~9.
        val saturated = (1..8).map { i ->
            market("sat_$i", 2f, quotes = arrayOf("food" to CommodityQuote(30f, 25f, 0, 0, demanded = true)))
        }
        val open = market("open", 2f, quotes = arrayOf("food" to CommodityQuote(25f, 20f, 0, 1_000, demanded = true)))
        val markets = listOf(seller) + saturated + open
        val prices = object : PriceModel {
            override fun buyTotal(marketId: String, commodityId: String, quantity: Int) = 10f * quantity
            override fun sellTotal(marketId: String, commodityId: String, quantity: Int) =
                if (marketId == "open") 20f * quantity
                else 25f * quantity - 0.01f * quantity * quantity
        }
        val flow = FlowUsage().apply {
            for (i in 1..8) claimDeficit("sat_$i", "food", 800)
        }

        val leg = search(markets, prices = prices).candidates(SearchOrigin.Fleet, 1e6f, flow, 5).single().leg
        assertEquals("open", leg.destId)
        assertEquals(9_900f, leg.netProfit, 0.01f)
    }

    @Test
    fun `tight budget with plenty of hold space chooses high ROI commodity over high margin per unit`() {
        // Commodity A: costs 1000, earns 200 (20% ROI, 200/space).
        // Commodity B: costs 100, earns 100 (100% ROI, 100/space).
        // Budget 10_000, cargo hold 1_000: greedy profit/space buys 10 A (profit 2_000); Lagrangian buys 100 B (profit 10_000).
        val src = market("a", 0f, quotes = arrayOf(
            "metals" to CommodityQuote(1_000f, 900f, excess = 500, deficit = 0, shelf = 500),
            "food" to CommodityQuote(100f, 90f, excess = 500, deficit = 0, shelf = 500),
        ))
        val dst = market("b", 2f, quotes = arrayOf(
            "metals" to CommodityQuote(1_300f, 1_200f, excess = 0, deficit = 500),
            "food" to CommodityQuote(220f, 200f, excess = 0, deficit = 500),
        ))
        val logistics = FleetLogistics(cargoSpaceLeft = 1_000f, fuelSpaceLeft = 0f, fuelPerLy = 2f)

        val leg = search(listOf(src, dst), logistics = logistics, commodities = listOf(food, metals))
            .candidates(SearchOrigin.Fleet, 10_000f, FlowUsage(), 5).single().leg

        assertEquals(mapOf("food" to 100), leg.lots.associate { it.commodityId to it.quantity })
        assertTrue(leg.buyCost <= 10_000f)
        assertEquals(9_900f, leg.netProfit, 0.01f)
    }

    @Test
    fun `tight budget coupled across cargo and fuel tanks beats greedy profit per room`() {
        // Metals: cost 1000, earn 250 (25% ROI, 250/room).
        // Food:   cost 100,  earn 90  (90% ROI,  90/room), 60 units max.
        // Fuel:   cost 50,   earn 40  (80% ROI,  40/tank), 80 units max.
        // Budget 10_000, cargo 500, fuel 80 -> all 60 food (6_000) + 80 fuel (4_000) = 10_000 cost, 8_600 gross margin.
        val src = market("a", 0f, quotes = arrayOf(
            "metals" to CommodityQuote(1_000f, 900f, excess = 100, deficit = 0, shelf = 100),
            "food" to CommodityQuote(100f, 90f, excess = 60, deficit = 0, shelf = 60),
            "fuel" to CommodityQuote(50f, 45f, excess = 80, deficit = 0, shelf = 80),
        ))
        val dst = market("b", 2f, quotes = arrayOf(
            "metals" to CommodityQuote(1_300f, 1_250f, excess = 0, deficit = 100),
            "food" to CommodityQuote(200f, 190f, excess = 0, deficit = 60),
            "fuel" to CommodityQuote(100f, 90f, excess = 0, deficit = 80),
        ))
        val logistics = FleetLogistics(cargoSpaceLeft = 500f, fuelSpaceLeft = 80f, fuelPerLy = 2f)

        val leg = search(listOf(src, dst), logistics = logistics, commodities = listOf(food, metals, fuel))
            .candidates(SearchOrigin.Fleet, 10_000f, FlowUsage(), 5).single().leg

        val qty = leg.lots.associate { it.commodityId to it.quantity }
        assertEquals(mapOf("food" to 60, "fuel" to 80), qty)
        assertTrue(leg.buyCost <= 10_000f)
        assertEquals(8_500f, leg.netProfit, 0.01f)
    }

    @Test
    fun `concave commodities share limited cargo hold at an interior mix`() {
        // Food margin:   30q - 0.05q^2  (marginal: 30 - 0.1q)
        // Metals margin: 28q - 0.05q^2  (marginal: 28 - 0.1q)
        // Hold = 300: optimal interior split is 160 food + 140 metals (margin = 6_460 vs single-good peak 4_500).
        val src = market("a", 0f, quotes = arrayOf(
            "food" to CommodityQuote(10f, 8f, excess = 500, deficit = 0, shelf = 500),
            "metals" to CommodityQuote(10f, 8f, excess = 500, deficit = 0, shelf = 500),
        ))
        val dst = market("b", 2f, quotes = arrayOf(
            "food" to CommodityQuote(45f, 40f, excess = 0, deficit = 500),
            "metals" to CommodityQuote(43f, 38f, excess = 0, deficit = 500),
        ))
        val prices = object : PriceModel {
            override fun buyTotal(marketId: String, commodityId: String, quantity: Int) = 10f * quantity
            override fun sellTotal(marketId: String, commodityId: String, quantity: Int): Float {
                val linear = if (commodityId == "food") 40f else 38f
                return linear * quantity - 0.05f * quantity * quantity
            }
        }
        val logistics = FleetLogistics(cargoSpaceLeft = 300f, fuelSpaceLeft = 0f, fuelPerLy = 2f)

        val leg = search(listOf(src, dst), logistics = logistics, commodities = listOf(food, metals), prices = prices)
            .candidates(SearchOrigin.Fleet, 1e6f, FlowUsage(), 5).single().leg

        val qty = leg.lots.associate { it.commodityId to it.quantity }
        assertTrue((qty["food"] ?: 0) in 155..165, "expected food near 160, got $qty")
        assertTrue((qty["metals"] ?: 0) in 135..145, "expected metals near 140, got $qty")
        assertTrue(leg.margin > 6_400f, "expected interior margin > 6400, got ${leg.margin}")
    }

    @Test
    fun `bonuses cannot lift a leg whose raw profit per day falls below the execution floor`() {
        val src = market("a", 0f, quotes = arrayOf("food" to CommodityQuote(10f, 8f, excess = 100, deficit = 0, shelf = 100)))
        val dst = market("b", 5f, quotes = arrayOf("food" to CommodityQuote(20f, 14f, excess = 0, deficit = 100)))
        val byId = mapOf("a" to src, "b" to dst)
        val zeroFuelTravel = object : TravelModel {
            override fun daysFromFleet(marketId: String) = lyFromFleet(marketId) * 2f
            override fun lyFromFleet(marketId: String) = byId.getValue(marketId).hyperX
            override fun days(fromMarketId: String, toMarketId: String) = ly(fromMarketId, toMarketId) * 2f
            override fun ly(fromMarketId: String, toMarketId: String) = byId.getValue(fromMarketId).lyTo(byId.getValue(toMarketId))
        }
        val diagnostics = SearchDiagnostics()
        val s = RouteSearch(
            markets = listOf(src, dst),
            commodities = listOf(food),
            travel = zeroFuelTravel,
            prices = linearPrices.also { it.markets = byId },
            logistics = FleetLogistics(cargoSpaceLeft = 1_000f, fuelSpaceLeft = 0f, fuelPerLy = 0f),
            fuelUnitCost = 0f,
            settings = defaults.copy(
                excessBonusMax = 1f,
                deficitBonusMax = 1f,
                minProfitPerDay = 100f,
                minMarginPerDay = 0.01f,
            ),
        )

        assertTrue(s.candidates(SearchOrigin.Fleet, 1_000f, FlowUsage(), 5, diagnostics).isEmpty())
        assertEquals(1, diagnostics.rejections["below_min_profit"])
    }

    @Test
    fun `greedy packing mix survives when higher-margin dual mix fails the whole-trip margin guard`() {
        val src = market("a", 0f, quotes = arrayOf(
            "food" to CommodityQuote(100f, 90f, excess = 2, deficit = 0, shelf = 2),
            "metals" to CommodityQuote(1_000f, 900f, excess = 2, deficit = 0, shelf = 2),
        ))
        val dst = market("b", 2.5f, quotes = arrayOf( // 5 days
            "food" to CommodityQuote(130f, 120f, excess = 0, deficit = 2),
            "metals" to CommodityQuote(1_100f, 1_014f, excess = 0, deficit = 2),
        ))
        val byId = mapOf("a" to src, "b" to dst)
        val prices = object : PriceModel {
            override fun buyTotal(marketId: String, commodityId: String, quantity: Int): Float =
                if (commodityId == "food") 100f * quantity else 1_000f * quantity
            override fun sellTotal(marketId: String, commodityId: String, quantity: Int): Float = when (commodityId) {
                "food" -> when (quantity) {
                    1 -> 120f
                    2 -> 230f
                    else -> 0f
                }
                else -> when (quantity) {
                    1 -> 1_014f
                    2 -> 2_024f
                    else -> 0f
                }
            }
        }
        val zeroFuelTravel = object : TravelModel {
            override fun daysFromFleet(marketId: String) = lyFromFleet(marketId) * 2f
            override fun lyFromFleet(marketId: String) = byId.getValue(marketId).hyperX
            override fun days(fromMarketId: String, toMarketId: String) = ly(fromMarketId, toMarketId) * 2f
            override fun ly(fromMarketId: String, toMarketId: String) = byId.getValue(fromMarketId).lyTo(byId.getValue(toMarketId))
        }
        val s = RouteSearch(
            markets = listOf(src, dst),
            commodities = listOf(food, metals),
            travel = zeroFuelTravel,
            prices = prices,
            logistics = FleetLogistics(cargoSpaceLeft = 2f, fuelSpaceLeft = 0f, fuelPerLy = 0f),
            fuelUnitCost = 0f,
            settings = defaults.copy(minProfitPerDay = 0f, minMarginPerDay = 0.01f),
        )

        val leg = s.evaluateLeg("a", "b", 5_000f, FlowUsage())!!.leg
        assertEquals(mapOf("food" to 2), leg.lots.associate { it.commodityId to it.quantity })
        assertEquals(30f, leg.netProfit, 0.01f)
    }

    @Test
    fun `budget remainder fill picks up a profitable batch whose first unit has zero floored margin`() {
        val goodA = CommodityInfo("a_good", 2f, storedAsFuel = false)
        val goodB = CommodityInfo("b_good", 1f, storedAsFuel = false)
        val src = market("a", 0f, quotes = arrayOf(
            "a_good" to CommodityQuote(2f, 1f, excess = 10, deficit = 0, shelf = 10),
            "b_good" to CommodityQuote(10f, 9f, excess = 5, deficit = 0, shelf = 5),
        ))
        val dst = market("b", 1f, quotes = arrayOf(
            "a_good" to CommodityQuote(4f, 3f, excess = 0, deficit = 10),
            "b_good" to CommodityQuote(12f, 10f, excess = 0, deficit = 5),
        ))
        val byId = mapOf("a" to src, "b" to dst)
        val prices = object : PriceModel {
            override fun buyTotal(marketId: String, commodityId: String, quantity: Int): Float =
                if (commodityId == "a_good") 2f * quantity else kotlin.math.floor(10.1 * quantity).toFloat()
            override fun sellTotal(marketId: String, commodityId: String, quantity: Int): Float =
                if (commodityId == "a_good") 3f * quantity else kotlin.math.floor(10.9 * quantity).toFloat()
        }
        val zeroFuelTravel = object : TravelModel {
            override fun daysFromFleet(marketId: String) = lyFromFleet(marketId) * 2f
            override fun lyFromFleet(marketId: String) = byId.getValue(marketId).hyperX
            override fun days(fromMarketId: String, toMarketId: String) = ly(fromMarketId, toMarketId) * 2f
            override fun ly(fromMarketId: String, toMarketId: String) = byId.getValue(fromMarketId).lyTo(byId.getValue(toMarketId))
        }
        val s = RouteSearch(
            markets = listOf(src, dst),
            commodities = listOf(goodA, goodB),
            travel = zeroFuelTravel,
            prices = prices,
            logistics = FleetLogistics(cargoSpaceLeft = 30f, fuelSpaceLeft = 0f, fuelPerLy = 0f),
            fuelUnitCost = 0f,
            settings = defaults.copy(minProfitPerDay = 0f, minMarginPerDay = 0f),
        )

        val leg = s.evaluateLeg("a", "b", 50f, FlowUsage())!!.leg
        assertEquals(mapOf("a_good" to 10, "b_good" to 3), leg.lots.associate { it.commodityId to it.quantity })
        assertEquals(50f, leg.buyCost, 0.01f)
        assertEquals(12f, leg.netProfit, 0.01f)
    }

    @Test
    fun `lagrangian budget multiplier expands past 6_4 to pick high ROI commodity`() {
        val src = market("a", 0f, quotes = arrayOf(
            "fuel" to CommodityQuote(10f, 9f, excess = 100, deficit = 0, shelf = 100),
            "food" to CommodityQuote(1f, 0.9f, excess = 200, deficit = 0, shelf = 200),
        ))
        val dst = market("b", 1f, quotes = arrayOf(
            "fuel" to CommodityQuote(100f, 90f, excess = 0, deficit = 100),
            "food" to CommodityQuote(12f, 10f, excess = 0, deficit = 200),
        ))
        val byId = mapOf("a" to src, "b" to dst)
        val zeroFuelTravel = object : TravelModel {
            override fun daysFromFleet(marketId: String) = lyFromFleet(marketId) * 2f
            override fun lyFromFleet(marketId: String) = byId.getValue(marketId).hyperX
            override fun days(fromMarketId: String, toMarketId: String) = ly(fromMarketId, toMarketId) * 2f
            override fun ly(fromMarketId: String, toMarketId: String) = byId.getValue(fromMarketId).lyTo(byId.getValue(toMarketId))
        }
        val s = RouteSearch(
            markets = listOf(src, dst),
            commodities = listOf(food, fuel),
            travel = zeroFuelTravel,
            prices = linearPrices.also { it.markets = byId },
            logistics = FleetLogistics(cargoSpaceLeft = 100f, fuelSpaceLeft = 10f, fuelPerLy = 0f),
            fuelUnitCost = 0f,
            settings = defaults.copy(minProfitPerDay = 0f, minMarginPerDay = 0f),
        )

        val leg = s.evaluateLeg("a", "b", 100f, FlowUsage())!!.leg
        assertEquals(mapOf("food" to 100), leg.lots.associate { it.commodityId to it.quantity })
        assertEquals(900f, leg.netProfit, 0.01f)
    }

    @Test
    fun `caching price model deduplicates probes across rehashes and limits calls during tight multi-commodity packing`() {
        var delegateCalls = 0
        val raw = object : PriceModel {
            override fun buyTotal(marketId: String, commodityId: String, quantity: Int): Float {
                delegateCalls++
                val base = when (commodityId) {
                    "c0" -> 20f
                    "c1" -> 35f
                    "c2" -> 50f
                    "c3" -> 80f
                    "c4" -> 120f
                    else -> 25f
                }
                return quantity * (base + 0.01f * quantity)
            }

            override fun sellTotal(marketId: String, commodityId: String, quantity: Int): Float {
                delegateCalls++
                val base = when (commodityId) {
                    "c0" -> 34f
                    "c1" -> 60f
                    "c2" -> 80f
                    "c3" -> 115f
                    "c4" -> 165f
                    else -> 44f
                }
                return quantity * (base - 0.015f * quantity).coerceAtLeast(1f)
            }
        }
        val cached = CachingPriceModel(raw)
        for (q in 1..150) {
            assertEquals(cached.buyTotal("a", "c0", q), cached.buyTotal("a", "c0", q))
            assertEquals(cached.sellTotal("b", "c0", q), cached.sellTotal("b", "c0", q))
        }
        assertEquals(300, delegateCalls)

        delegateCalls = 0
        val comms = (0..4).map { CommodityInfo("c$it", 1f, storedAsFuel = false) } + fuel
        val srcQuotes = comms.map { c -> c.id to CommodityQuote(20f, 15f, excess = 600, deficit = 0, shelf = 600) }.toTypedArray()
        val dstQuotes = comms.map { c -> c.id to CommodityQuote(80f, 40f, excess = 0, deficit = 600) }.toTypedArray()
        val src = market("a", 0f, quotes = srcQuotes)
        val dst = market("b", 2f, quotes = dstQuotes)
        val byId = mapOf("a" to src, "b" to dst)
        val travel = object : TravelModel {
            override fun daysFromFleet(marketId: String) = lyFromFleet(marketId) * 2f
            override fun lyFromFleet(marketId: String) = byId.getValue(marketId).hyperX
            override fun days(fromMarketId: String, toMarketId: String) = ly(fromMarketId, toMarketId) * 2f
            override fun ly(fromMarketId: String, toMarketId: String) = byId.getValue(fromMarketId).lyTo(byId.getValue(toMarketId))
        }
        val s = RouteSearch(
            markets = listOf(src, dst),
            commodities = comms,
            travel = travel,
            prices = raw,
            logistics = FleetLogistics(cargoSpaceLeft = 800f, fuelSpaceLeft = 300f, fuelPerLy = 2f),
            fuelUnitCost = 25f,
            settings = defaults.copy(minProfitPerDay = 0f, minMarginPerDay = 0f),
        )
        val leg = s.evaluateLeg("a", "b", 25_000f, FlowUsage())!!.leg
        assertTrue(leg.netProfit > 10_000f)
        assertTrue(leg.buyCost <= 25_000f + 0.01f)
        assertTrue(delegateCalls < 1_200) { "expected memoized Lagrangian packing under 1200 price queries, got $delegateCalls" }
    }
}
