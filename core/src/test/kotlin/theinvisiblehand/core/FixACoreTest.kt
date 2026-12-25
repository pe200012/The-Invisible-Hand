package theinvisiblehand.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import theinvisiblehand.core.autotrade.AgentContext
import theinvisiblehand.core.autotrade.AgentEvent
import theinvisiblehand.core.autotrade.AgentPhase
import theinvisiblehand.core.autotrade.AutoTradeAgent
import theinvisiblehand.core.autotrade.CommodityTrade
import theinvisiblehand.core.autotrade.CoordinatorView
import theinvisiblehand.core.autotrade.FakeFleet
import theinvisiblehand.core.autotrade.FakeWorld
import theinvisiblehand.core.autotrade.FundingKind
import theinvisiblehand.core.autotrade.Ledger
import theinvisiblehand.core.autotrade.LotBasis
import theinvisiblehand.core.autotrade.LotGroupKey
import theinvisiblehand.core.autotrade.LotLedger
import theinvisiblehand.core.autotrade.NetworkOperatingFee
import theinvisiblehand.core.autotrade.OffloadResult
import theinvisiblehand.core.autotrade.PlannedLeg
import theinvisiblehand.core.autotrade.PlannedLot
import theinvisiblehand.core.autotrade.SaleSettlement
import theinvisiblehand.core.autotrade.TradeFleet
import theinvisiblehand.core.autotrade.TradeMarkets
import theinvisiblehand.core.autotrade.TradeSubmitResult
import theinvisiblehand.core.settings.InsuranceSettings
import theinvisiblehand.core.settings.PlanningSettings
import theinvisiblehand.core.settings.TIHSettings
import theinvisiblehand.core.trade.CommodityInfo
import theinvisiblehand.core.trade.CommodityQuote
import theinvisiblehand.core.trade.FleetLogistics
import theinvisiblehand.core.trade.FlowUsage
import theinvisiblehand.core.trade.MarketView
import theinvisiblehand.core.trade.PriceModel
import theinvisiblehand.core.trade.RouteInsurance
import theinvisiblehand.core.trade.RouteSearch
import theinvisiblehand.core.trade.SearchOrigin
import theinvisiblehand.core.trade.TradePlanner
import theinvisiblehand.core.trade.TravelModel

class FixACoreTest {

    private fun testSettings(): TIHSettings = TIHSettings.DEFAULTS.copy(
        search = TIHSettings.DEFAULTS.search.copy(minProfitPerDay = 0f, minMarginPerDay = 0f, priceTradeMinMargin = 0f),
        insurance = InsuranceSettings(baseRate = 0.005f, riskRate = 0.045f, escortDiscount = 0.65f),
    )

    private class FixedCoordinator(private val budget: Float) : CoordinatorView {
        override fun credits(): Float = budget
        override fun budgetFor(fleetId: String): Float = budget
        override fun unconstrainedBudget(): Float = budget
        override fun flowFor(fleetId: String) = FlowUsage()
        override fun mayPlan(agent: AutoTradeAgent): Boolean = true
        override fun marketsWorkedByOthers(fleetId: String): List<Set<String>> = emptyList()
    }

    private fun setField(agent: AutoTradeAgent, name: String, value: Any?) {
        AutoTradeAgent::class.java.getDeclaredField(name).apply { isAccessible = true }.set(agent, value)
    }

    // --- C01: Atomic local settlement & rollback on buy / sell / offload -----------------------

    @Test
    fun `C01 buy rolls back lots, leg and phase when fee recording throws inside onCommitted`() {
        val world = FakeWorld(testSettings())
        world.market("a", x = 0f, y = 0f)
        world.quote("a", "food", buy = 100f, sell = 90f, excess = 100, supplied = true, shelf = 100)
        world.market("b", x = 5f, y = 0f)
        world.quote("b", "food", buy = 600f, sell = 500f, deficit = 100, demanded = true, shelf = 100)
        val lots = LotLedger()
        val events = ArrayList<AgentEvent>()
        val fleet = FakeFleet("f1", world, x = 0f, y = 0f, cargoCapacity = 200f, fuelCapacity = 100f)
        val agent = AutoTradeAgent("f1", AgentPhase.TO_SOURCE, world.now()).apply {
            orderId = "ord1"
            carrierEpoch = "g1|f1|1"
            markLotLedgerMigrated()
        }
        setField(agent, "leg", PlannedLeg("a", "b", listOf(PlannedLot("food", 10, 1_000f)), 5_000f, 4_000f, 2f))
        var callbackEntered = false
        val markets = object : TradeMarkets by world {
            override fun isExtendedMode(): Boolean = false
            override fun tradeResultWithKey(
                fleet: TradeFleet,
                trades: List<CommodityTrade>,
                txId: Long,
                txKey: String,
                prepayAmount: Float,
                onCommitted: () -> Unit,
            ): TradeSubmitResult = try {
                callbackEntered = true
                onCommitted()
                TradeSubmitResult.COMMITTED
            } catch (e: RuntimeException) {
                TradeSubmitResult.REJECTED
            }
        }
        val ledger = object : Ledger by world {
            override fun lotLedger(): LotLedger = lots
            override fun recordFeePaid(fleetId: String, fee: Long) {
                throw RuntimeException("fee book exploded")
            }
        }
        val ctx = AgentContext(world, testSettings(), markets, ledger, FixedCoordinator(50_000f), { _, e -> events += e })

        agent.tick(fleet, ctx)

        assertTrue(callbackEntered)
        assertTrue(lots.allOpen().isEmpty())
        assertEquals(AgentPhase.EVALUATING, agent.phase)
        assertEquals(0f, agent.cargoCost)
        assertTrue(events.none { it is AgentEvent.Bought })
    }

    @Test
    fun `Intel and sale notice use the same rounded revenue and actual lot basis`() {
        val world = FakeWorld(testSettings())
        world.market("b", x = 0f, y = 0f)
        world.quote("b", "food", buy = 160f, sell = 150.08f, deficit = 100, demanded = true, shelf = 100)
        val lots = LotLedger().apply {
            add(listOf(LotBasis("ord1", 1L, "tx1", "food", 10, 999L, fundingKind = FundingKind.PREPAID_MONTHLY, fleetId = "f1")))
        }
        val events = ArrayList<AgentEvent>()
        val fleet = FakeFleet("f1", world, x = 0f, y = 0f, cargoCapacity = 200f, fuelCapacity = 100f)
        fleet.addCargo("food", 10f)
        val leg = PlannedLeg("a", "b", listOf(PlannedLot("food", 10, 1_000f)), 1_500f, 500f, 2f)
        val agent = AutoTradeAgent("f1", AgentPhase.TO_DEST, world.now()).apply {
            orderId = "ord1"
            carrierEpoch = "g1|f1|1"
            markLotLedgerMigrated()
        }
        setField(agent, "leg", leg)
        setField(agent, "cargoCost", 1_000f)
        val ledger = object : Ledger by world {
            override fun lotLedger(): LotLedger = lots
        }
        agent.tick(fleet, AgentContext(world, testSettings(), world, ledger, FixedCoordinator(50_000f), { _, e -> events += e }))

        val sold = events.filterIsInstance<AgentEvent.Sold>().single()
        assertEquals(1_501f, sold.revenue)
        assertEquals(502f, sold.profit)
        assertEquals(sold.revenue, agent.tradeHistory.single().revenue)
        assertEquals(sold.profit, agent.tradeHistory.single().profit)
        assertEquals(502.0, agent.totalProfit)
    }

    @Test
    fun `C01 sell rolls back LotLedger and phase when settlement throws inside onCommitted`() {
        val world = FakeWorld(testSettings())
        world.market("b", x = 0f, y = 0f)
        world.quote("b", "food", buy = 160f, sell = 150f, deficit = 100, demanded = true, shelf = 100)
        val lots = LotLedger().apply {
            add(listOf(LotBasis("ord1", 1L, "tx1", "food", 10, 1_000L, fundingKind = FundingKind.PREPAID_MONTHLY, fleetId = "f1")))
        }
        val events = ArrayList<AgentEvent>()
        val fleet = FakeFleet("f1", world, x = 0f, y = 0f, cargoCapacity = 200f, fuelCapacity = 100f)
        fleet.addCargo("food", 10f)
        val leg = PlannedLeg("a", "b", listOf(PlannedLot("food", 10, 1_000f)), 1_500f, 500f, 2f)
        val agent = AutoTradeAgent("f1", AgentPhase.TO_DEST, world.now()).apply {
            orderId = "ord1"
            carrierEpoch = "g1|f1|1"
            markLotLedgerMigrated()
        }
        setField(agent, "leg", leg)
        setField(agent, "cargoCost", 1_000f)
        val markets = object : TradeMarkets by world {
            override fun tradeResultWithKey(
                fleet: TradeFleet,
                trades: List<CommodityTrade>,
                txId: Long,
                txKey: String,
                prepayAmount: Float,
                onCommitted: () -> Unit,
            ): TradeSubmitResult = try {
                onCommitted()
                TradeSubmitResult.COMMITTED
            } catch (e: RuntimeException) {
                TradeSubmitResult.REJECTED
            }
        }
        val ledger = object : Ledger by world {
            override fun lotLedger(): LotLedger = lots
            override fun settleSaleGroup(fleetId: String, groupKey: LotGroupKey, soldCost: Long, revenue: Long, blackMarketSales: Long): SaleSettlement {
                throw RuntimeException("report write failed")
            }
        }
        val ctx = AgentContext(world, testSettings(), markets, ledger, FixedCoordinator(50_000f), { _, e -> events += e })

        agent.tick(fleet, ctx)

        assertEquals(10, lots.openFor("f1").sumOf { it.qtyOpen })
        assertEquals(1_000L, lots.openPrepaidCostFor("f1"))
        assertEquals(AgentPhase.TO_DEST, agent.phase)
        assertEquals(0, agent.tradesCompleted)
        assertTrue(events.none { it is AgentEvent.Sold })
    }

    @Test
    fun `C01 and M02 offload settles inside onCommitted before external report and exits stored and tracked fuel lots`() {
        val world = FakeWorld(testSettings())
        world.market("a", x = 0f, y = 0f)
        world.quote("a", "food", buy = 100f, sell = 120f, deficit = 100, demanded = true, shelf = 100)
        val lots = LotLedger().apply {
            add(
                listOf(
                    LotBasis("o1", 1L, "tx1", "food", 10, 1_000L, fundingKind = FundingKind.PREPAID_MONTHLY, fleetId = "f1"),
                    LotBasis("o1", 2L, "tx2", "fuel", 20, 500L, fundingKind = FundingKind.LEGACY_ACCOUNT, fleetId = "f1"),
                ),
            )
        }
        val orderLog = ArrayList<String>()
        var seenFuelArg: Map<String, Int> = emptyMap()
        val fleet = FakeFleet("f1", world, x = 0f, y = 0f, cargoCapacity = 200f, fuelCapacity = 100f)
        fleet.addCargo("food", 10f)
        fleet.addCargo("fuel", 20f)
        val agent = AutoTradeAgent("f1", AgentPhase.OFFLOADING, world.now(), stagingMarketId = "a").apply {
            orderId = "o2"
            carrierEpoch = "g1|f1|2"
            markLotLedgerMigrated()
        }
        val markets = object : TradeMarkets by world {
            override fun commodities(): Collection<CommodityInfo> = listOf(
                CommodityInfo("food", 1f, storedAsFuel = false),
                CommodityInfo("fuel", 1f, storedAsFuel = true),
            )
            override fun offloadResultWithKey(
                fleet: TradeFleet,
                marketId: String,
                allowBlackMarkets: Boolean,
                txId: Long,
                txKey: String,
                trackedFuelLots: Map<String, Int>,
                onCommitted: (OffloadResult) -> Unit,
            ): OffloadResult {
                seenFuelArg = trackedFuelLots
                val res = OffloadResult(
                    sales = listOf(CommodityTrade(marketId, "food", 10f, 1_200f, sale = true, blackMarket = false)),
                    submitResult = TradeSubmitResult.COMMITTED,
                    stored = listOf("fuel" to 20f),
                )
                onCommitted(res)
                orderLog += "external_plugin_report"
                return res
            }
        }
        var legacyLossBooked = 0L
        val ledger = object : Ledger by world {
            override fun lotLedger(): LotLedger = lots
            override fun settleSaleGroup(fleetId: String, groupKey: LotGroupKey, soldCost: Long, revenue: Long, blackMarketSales: Long): SaleSettlement {
                orderLog += "local_settle_sale"
                return SaleSettlement.compute(groupKey.fundingKind, soldCost, revenue)
            }
            override fun transferCargoOut(fleetId: String, commodityId: String, quantity: Int) {
                val slices = lots.transferToPlayer(fleetId, commodityId, quantity)
                val owed = slices.filter { it.basis.fundingKind == FundingKind.LEGACY_ACCOUNT }.sumOf { it.cost }
                if (owed > 0L) recordLegacyAccountLoss(fleetId, owed)
            }
            override fun recordLegacyAccountLoss(fleetId: String, cost: Long) {
                orderLog += "local_fuel_transfer_out"
                legacyLossBooked += cost
            }
        }
        val ctx = AgentContext(world, testSettings(), markets, ledger, FixedCoordinator(50_000f), { _, _ -> orderLog += "ui_event" })

        agent.tick(fleet, ctx)

        assertEquals(mapOf("fuel" to 20), seenFuelArg)
        assertEquals(listOf("local_settle_sale", "local_fuel_transfer_out", "external_plugin_report", "ui_event"), orderLog)
        assertEquals(500L, legacyLossBooked)
        assertTrue(lots.allOpen().isEmpty())
        assertEquals(AgentPhase.EVALUATING, agent.phase)
    }

    // --- M02: stop preserves all open lots including LEGACY_ACCOUNT ----------------------------

    @Test
    fun `M02 stop preserves PREPAID_MONTHLY, LEGACY_ACCOUNT and LEGACY_CASH lots instead of closing them early`() {
        val world = FakeWorld(testSettings())
        val lots = LotLedger().apply {
            add(
                listOf(
                    LotBasis("o1", 1L, "r1", "ore", 10, 1_000L, fundingKind = FundingKind.PREPAID_MONTHLY, fleetId = "f1"),
                    LotBasis("o1", 2L, "r2", "food", 10, 2_000L, fundingKind = FundingKind.LEGACY_ACCOUNT, fleetId = "f1"),
                    LotBasis("o1", 3L, "r3", "fuel", 10, 500L, fundingKind = FundingKind.LEGACY_CASH, fleetId = "f1"),
                ),
            )
        }
        var legacyLossBooked = 0L
        val ledger = object : Ledger by world {
            override fun lotLedger(): LotLedger = lots
            override fun recordLegacyAccountLoss(fleetId: String, cost: Long) {
                legacyLossBooked += cost
            }
        }
        val agent = AutoTradeAgent("f1", AgentPhase.TO_DEST, world.now()).apply { markLotLedgerMigrated() }

        agent.stop(ledger)

        assertEquals(0L, legacyLossBooked)
        assertEquals(1_000L, lots.openPrepaidCostFor("f1"))
        assertEquals(2_000L, lots.openLegacyAccountCostFor("f1"))
        assertEquals(3, lots.openFor("f1").size)
    }

    // --- M03: Scoped txKey prevents collision after restart ------------------------------------

    @Test
    fun `M03 restarted agent on same fleet allocates distinct txKey on its first trade`() {
        val keys = ArrayList<String>()
        fun runFirstBuy(orderId: String, epoch: String) {
            val world = FakeWorld(testSettings())
            world.market("a", x = 0f, y = 0f)
            world.quote("a", "food", buy = 100f, sell = 90f, excess = 100, supplied = true, shelf = 100)
            world.market("b", x = 1f, y = 0f)
            world.quote("b", "food", buy = 600f, sell = 500f, deficit = 100, demanded = true, shelf = 100)
            val markets = object : TradeMarkets by world {
                override fun isExtendedMode(): Boolean = true
                override fun tradeResultWithKey(
                    fleet: TradeFleet,
                    trades: List<CommodityTrade>,
                    txId: Long,
                    txKey: String,
                    prepayAmount: Float,
                    onCommitted: () -> Unit,
                ): TradeSubmitResult {
                    keys += txKey
                    onCommitted()
                    return TradeSubmitResult.COMMITTED
                }
            }
            val ledger = object : Ledger by world {
                private val book = LotLedger()
                override fun lotLedger(): LotLedger = book
            }
            val fleet = FakeFleet("same_fleet", world, x = 0f, y = 0f, cargoCapacity = 200f, fuelCapacity = 100f)
            val agent = AutoTradeAgent("same_fleet", AgentPhase.TO_SOURCE, world.now()).apply {
                this.orderId = orderId
                this.carrierEpoch = epoch
                markLotLedgerMigrated()
            }
            setField(agent, "leg", PlannedLeg("a", "b", listOf(PlannedLot("food", 5, 500f)), 2_500f, 2_000f, 1f))
            val ctx = AgentContext(world, testSettings(), markets, ledger, FixedCoordinator(10_000f), { _, _ -> })
            agent.tick(fleet, ctx)
        }

        runFirstBuy("ord_A", "g1|same_fleet|1")
        runFirstBuy("ord_B", "g1|same_fleet|2")

        assertEquals(2, keys.size)
        assertNotEquals(keys[0], keys[1])
        assertTrue(keys[0].startsWith("ord_A|g1|same_fleet|1|1"))
        assertTrue(keys[1].startsWith("ord_B|g1|same_fleet|2|1"))
    }

    // --- M05: RouteSearch, commitment & TradePlanner include normal-mode insurance -------------

    @Test
    fun `M05 RouteSearch rejects unprofitable-after-insurance routes and scales near-budget legs`() {
        val settings = testSettings()
        val markets = listOf(
            MarketView("a", "A", 4, "s1", 0f, 0f, false, mapOf("food" to CommodityQuote(100f, 90f, 1000, 0, true, false, false, 1000))),
            MarketView("b", "B", 4, "s2", 30f, 0f, true, mapOf("food" to CommodityQuote(110f, 103f, 0, 1000, false, true, false, 1000))),
        )
        val commodities = listOf(CommodityInfo("food", 1f, storedAsFuel = false))
        val travel = object : TravelModel {
            override fun daysFromFleet(marketId: String) = if (marketId == "a") 0f else 5f
            override fun lyFromFleet(marketId: String) = if (marketId == "a") 0f else 30f
            override fun days(fromMarketId: String, toMarketId: String) = 5f
            override fun ly(fromMarketId: String, toMarketId: String) = 30f
        }
        val prices = object : PriceModel {
            override fun buyTotal(marketId: String, commodityId: String, quantity: Int) = quantity * 100f
            override fun sellTotal(marketId: String, commodityId: String, quantity: Int) = quantity * 103f
        }
        val logistics = FleetLogistics(cargoSpaceLeft = 1000f, fuelSpaceLeft = 100f, fuelPerLy = 0f)
        val insuredSearch = RouteSearch(markets, commodities, travel, prices, logistics, 0f, settings.search) { _, buy, space, ly ->
            RouteInsurance.quote(false, settings.insurance, buy.toDouble(), 0f, space, ly, disrupted = true, knownHostileThreat = true)
        }
        val extSearch = RouteSearch(markets, commodities, travel, prices, logistics, 0f, settings.search, insuranceCost = null)

        // Margin is 3% while unescorted high-risk insurance is 5% -> rejected in normal mode, allowed in Extended.
        assertTrue(insuredSearch.candidates(SearchOrigin.Fleet, 100_000f, FlowUsage(), 5).isEmpty())
        assertTrue(extSearch.candidates(SearchOrigin.Fleet, 100_000f, FlowUsage(), 5).isNotEmpty())

        // High-margin route near budget limit scales purchase so buyCost + insurance <= budget.
        val profitablePrices = object : PriceModel {
            override fun buyTotal(marketId: String, commodityId: String, quantity: Int) = quantity * 100f
            override fun sellTotal(marketId: String, commodityId: String, quantity: Int) = quantity * 140f
        }
        val scaledSearch = RouteSearch(markets, commodities, travel, profitablePrices, logistics, 0f, settings.search) { _, buy, space, ly ->
            RouteInsurance.quote(false, settings.insurance, buy.toDouble(), 0f, space, ly, disrupted = true, knownHostileThreat = true)
        }
        val candidate = scaledSearch.candidates(SearchOrigin.Fleet, 10_000f, FlowUsage(), 5).firstOrNull()
        assertNotNull(candidate)
        assertTrue(candidate!!.leg.estimatedInsurance > 0L)
        assertTrue(candidate.leg.buyCost + candidate.leg.estimatedInsurance <= 10_000.5f)

        // Agent commitment reserves buyCost + estimatedInsurance prior to purchase.
        val world = FakeWorld(settings)
        val agent = AutoTradeAgent("f1", AgentPhase.TO_SOURCE, world.now())
        setField(agent, "leg", PlannedLeg.of(candidate.leg))
        assertEquals(candidate.leg.buyCost + candidate.leg.estimatedInsurance, agent.commitment()!!.plannedCost, 0.5f)

        // TradePlanner cashAfter deducts fuel + insurance once (no double subtraction).
        val planner = TradePlanner(PlanningSettings(lookaheadDepth = 2, beamWidth = 3, candidatesPerHop = 3, futureDiscountPerHop = 0.9f))
        assertNotNull(planner.plan(scaledSearch, 10_000f, 1f, 10_000f, FlowUsage()))
    }

    // --- M06: Destination rejection retries legal subset once, then reroutes/pauses ------------

    @Test
    fun `M06 rejected sale reroutes to safe market instead of looping forever on the same destination`() {
        val world = FakeWorld(testSettings())
        world.market("b", x = 0f, y = 0f)
        world.quote("b", "food", buy = 160f, sell = 150f, deficit = 100, demanded = true, shelf = 100)
        world.market("c", x = 5f, y = 0f)
        world.quote("c", "food", buy = 140f, sell = 130f, deficit = 100, demanded = true, shelf = 100)
        val lots = LotLedger().apply {
            add(listOf(LotBasis("o1", 1L, "r1", "food", 10, 1_000L, fundingKind = FundingKind.PREPAID_MONTHLY, fleetId = "f1")))
        }
        val fleet = FakeFleet("f1", world, x = 0f, y = 0f, cargoCapacity = 200f, fuelCapacity = 100f)
        fleet.addCargo("food", 10f)
        val agent = AutoTradeAgent("f1", AgentPhase.TO_DEST, world.now()).apply {
            orderId = "o1"
            carrierEpoch = "g1|f1|1"
            markLotLedgerMigrated()
        }
        setField(agent, "leg", PlannedLeg("a", "b", listOf(PlannedLot("food", 10, 1_000f)), 1_500f, 500f, 1f))
        setField(agent, "cargoCost", 1_000f)
        var bRejects = 0
        val markets = object : TradeMarkets by world {
            override fun liveQuoteFor(marketId: String, commodityId: String, allowBlackMarkets: Boolean, forSale: Boolean): CommodityQuote? =
                world.liveQuote(marketId, commodityId, allowBlackMarkets)
            override fun tradeResultWithKey(
                fleet: TradeFleet,
                trades: List<CommodityTrade>,
                txId: Long,
                txKey: String,
                prepayAmount: Float,
                onCommitted: () -> Unit,
            ): TradeSubmitResult {
                return if (trades.first().marketId == "b") {
                    bRejects++
                    TradeSubmitResult.REJECTED
                } else {
                    onCommitted()
                    TradeSubmitResult.COMMITTED
                }
            }
        }
        val ledger = object : Ledger by world {
            override fun lotLedger(): LotLedger = lots
        }
        val ctx = AgentContext(world, testSettings(), markets, ledger, FixedCoordinator(10_000f), { _, _ -> })

        agent.tick(fleet, ctx)

        assertEquals(1, bRejects)
        assertEquals("c", agent.leg?.destId)
        assertEquals(10, lots.openFor("f1").sumOf { it.qtyOpen })
        assertNull(agent.pausedReason)
    }

    @Test
    fun `M06 rejected sale pauses with cargo intact when no alternative market exists`() {
        val world = FakeWorld(testSettings())
        world.market("b", x = 0f, y = 0f)
        world.quote("b", "food", buy = 160f, sell = 150f, deficit = 100, demanded = true, shelf = 100)
        val lots = LotLedger().apply {
            add(listOf(LotBasis("o1", 1L, "r1", "food", 10, 1_000L, fundingKind = FundingKind.PREPAID_MONTHLY, fleetId = "f1")))
        }
        val fleet = FakeFleet("f1", world, x = 0f, y = 0f, cargoCapacity = 200f, fuelCapacity = 100f)
        fleet.addCargo("food", 10f)
        val agent = AutoTradeAgent("f1", AgentPhase.TO_DEST, world.now()).apply {
            orderId = "o1"
            carrierEpoch = "g1|f1|1"
            markLotLedgerMigrated()
        }
        setField(agent, "leg", PlannedLeg("a", "b", listOf(PlannedLot("food", 10, 1_000f)), 1_500f, 500f, 1f))
        setField(agent, "cargoCost", 1_000f)
        var rejects = 0
        val markets = object : TradeMarkets by world {
            override fun tradeResultWithKey(
                fleet: TradeFleet,
                trades: List<CommodityTrade>,
                txId: Long,
                txKey: String,
                prepayAmount: Float,
                onCommitted: () -> Unit,
            ): TradeSubmitResult {
                rejects++
                return TradeSubmitResult.REJECTED
            }
        }
        val ledger = object : Ledger by world {
            override fun lotLedger(): LotLedger = lots
        }
        val ctx = AgentContext(world, testSettings(), markets, ledger, FixedCoordinator(10_000f), { _, _ -> })

        agent.tick(fleet, ctx)
        agent.tick(fleet, ctx)

        assertEquals(1, rejects)
        assertTrue(agent.pausedReason?.startsWith("dest_rejected:b") == true)
        assertEquals(10, lots.openFor("f1").sumOf { it.qtyOpen })
    }

    // --- Q02: Separate submarket refunds & shadow month carries zero loss ----------------------

    @Test
    fun `Q02 open and black market receipts at same arrival refund principal separately`() {
        val openKey = LotGroupKey("ord1", FundingKind.PREPAID_MONTHLY, blackMarket = false, periodId = "206-1")
        val blackKey = LotGroupKey("ord1", FundingKind.PREPAID_MONTHLY, blackMarket = true, periodId = "206-1")
        assertNotEquals(openKey, blackKey)

        val open = SaleSettlement.compute(FundingKind.PREPAID_MONTHLY, soldCost = 100L, revenue = 150L)
        val black = SaleSettlement.compute(FundingKind.PREPAID_MONTHLY, soldCost = 100L, revenue = 50L)

        assertEquals(100L, open.immediateWallet)
        assertEquals(50L, open.monthlyIncome)
        assertEquals(0L, open.absorbedLoss)

        assertEquals(50L, black.immediateWallet)
        assertEquals(0L, black.monthlyIncome)
        assertEquals(50L, black.absorbedLoss)

        assertEquals(150L, open.immediateWallet + black.immediateWallet)
        assertEquals(50L, open.monthlyIncome + black.monthlyIncome)
    }

    @Test
    fun `Q02 migration shadow month neither charges operating fee nor generates carry-over loss`() {
        val shadow = NetworkOperatingFee.compute(
            openingLoss = 0L,
            summary = NetworkOperatingFee.PeriodSummary(grossProfit = 0L, confirmedLoss = 50_000L, directFees = 0L),
            threshold = 10_000.0,
            exponent = 2.0,
            shadowOnly = true,
        )
        assertEquals(0L, shadow.fee)
        assertEquals(0L, shadow.closingLoss)
        assertTrue(shadow.shadowOnly)

        val firstPaidMonth = NetworkOperatingFee.compute(
            openingLoss = shadow.closingLoss,
            summary = NetworkOperatingFee.PeriodSummary(grossProfit = 40_000L, confirmedLoss = 0L, directFees = 0L),
            threshold = 10_000.0,
            exponent = 2.0,
            shadowOnly = false,
        )
        assertEquals(0L, firstPaidMonth.openingLoss)
        assertEquals(40_000L, firstPaidMonth.taxableProfit)
        assertEquals(20_000L, firstPaidMonth.fee)
    }
}
