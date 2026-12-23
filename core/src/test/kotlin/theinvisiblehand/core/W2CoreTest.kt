package theinvisiblehand.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import theinvisiblehand.core.autotrade.AgentContext
import theinvisiblehand.core.autotrade.AgentEvent
import theinvisiblehand.core.autotrade.AgentPhase
import theinvisiblehand.core.autotrade.AutoTradeAgent
import theinvisiblehand.core.autotrade.CommodityTrade
import theinvisiblehand.core.autotrade.FakeFleet
import theinvisiblehand.core.autotrade.FakeWorld
import theinvisiblehand.core.autotrade.FundingKind
import theinvisiblehand.core.autotrade.Goods
import theinvisiblehand.core.autotrade.LotBasis
import theinvisiblehand.core.autotrade.LotGroupKey
import theinvisiblehand.core.autotrade.LotLedger
import theinvisiblehand.core.autotrade.OffloadResult
import theinvisiblehand.core.autotrade.PlannedLeg
import theinvisiblehand.core.autotrade.PlannedLot
import theinvisiblehand.core.autotrade.SaleSettlement
import theinvisiblehand.core.autotrade.Simulation
import theinvisiblehand.core.autotrade.TradeCoordinator
import theinvisiblehand.core.autotrade.TradeFleet
import theinvisiblehand.core.autotrade.TradeMarkets
import theinvisiblehand.core.autotrade.TradeSubmitResult
import theinvisiblehand.core.settings.TIHSettings
import theinvisiblehand.core.trade.BudgetSnapshot
import theinvisiblehand.core.trade.CommodityInfo
import theinvisiblehand.core.trade.CommodityQuote
import theinvisiblehand.core.trade.Commitment
import theinvisiblehand.core.trade.Coordination
import theinvisiblehand.core.trade.FleetLogistics
import theinvisiblehand.core.trade.FlowUsage
import theinvisiblehand.core.trade.MarketView
import theinvisiblehand.core.trade.PriceModel
import theinvisiblehand.core.trade.RouteSearch
import theinvisiblehand.core.trade.TradePlanner
import theinvisiblehand.core.trade.TravelModel
import kotlin.math.abs

class W2CoreTest {

    // --- LotBasis allocation & conservation invariants (C6) ------------------------------------

    @Test
    fun `LotBasis allocateCosts preserves exact total with remainder on last entry`() {
        val shares = LotBasis.allocateCosts(listOf(1.0, 1.0, 1.0), 100L)
        assertEquals(listOf(33L, 33L, 34L), shares)
        assertEquals(100L, shares.sum())

        val zeroWeights = LotBasis.allocateCosts(listOf(0.0, 0.0, 0.0), 10L)
        assertEquals(10L, zeroWeights.sum())
    }

    @Test
    fun `LotBasis integer settlement satisfies conservation across full profit, loss, partial loss and partial sale`() {
        val revenues = listOf(0L, 1L, 10L, 50L, 100L, 300L)
        var checked = 0
        for (qtyOrig in 1..6) {
            for (costOrig in listOf(0L, 1L, 17L, 100L, 120L)) {
                for (lostQty in 0..qtyOrig) {
                    val left = qtyOrig - lostQty
                    for (soldQty in 0..left) {
                        val revs = if (soldQty == 0) listOf(0L) else revenues
                        for (rev in revs) {
                            val walletStart = 1_000L - costOrig
                            val basis = LotBasis("o", 1L, "r", "food", qtyOrig, costOrig, fundingKind = FundingKind.PREPAID_MONTHLY, fleetId = "f")
                            val lostCost = basis.consume(lostQty).cost
                            val soldCost = basis.consume(soldQty).cost
                            val invCost = basis.costOpen
                            val s = SaleSettlement.compute(FundingKind.PREPAID_MONTHLY, soldCost, rev)
                            assertEquals(rev, s.immediateWallet + s.monthlyIncome)
                            assertEquals(rev - soldCost, s.monthlyIncome - s.absorbedLoss)
                            assertEquals(0L, s.monthlyExpense)
                            val walletEnd = walletStart + s.immediateWallet
                            assertEquals(1_000L + rev - soldCost - lostCost, walletEnd + invCost + s.monthlyIncome)
                            checked++
                        }
                    }
                }
            }
        }
        assertTrue(checked > 1000)
    }

    @Test
    fun `cross-month partial loss and partial sale match exact C6 example`() {
        // Month 1: wallet 1,000 buys 100 -> wallet 900, inv 100
        val basis = LotBasis("o1", 1L, "tx1", "food", qtyOriginal = 10, costOriginal = 100L, fundingKind = FundingKind.PREPAID_MONTHLY, fleetId = "f1")
        var wallet = 900L

        // Month 2: lose 4 units (cost 40), sell 4 units for 65 -> refund 40, pending 25, remaining inv 20
        val lost = basis.consume(4)
        assertEquals(40L, lost.cost)
        val sold = basis.consume(4)
        assertEquals(40L, sold.cost)
        val s1 = SaleSettlement.compute(FundingKind.PREPAID_MONTHLY, sold.cost, 65L)
        wallet += s1.immediateWallet
        assertEquals(940L, wallet)
        assertEquals(25L, s1.monthlyIncome)
        assertEquals(0L, s1.monthlyExpense)
        assertEquals(20L, basis.costOpen)

        // Compare selling remaining 2 units (cost 20) for 25 -> refund 20, pending 5 (total pending 30 -> final 990)
        val soldRest = basis.consume(2)
        val s2 = SaleSettlement.compute(FundingKind.PREPAID_MONTHLY, soldRest.cost, 25L)
        wallet += s2.immediateWallet
        assertEquals(960L, wallet)
        assertEquals(30L, s1.monthlyIncome + s2.monthlyIncome)
        assertEquals(990L, wallet + s1.monthlyIncome + s2.monthlyIncome)
    }

    @Test
    fun `grouped settlement nets winning and losing commodities within same order and venue`() {
        // Two commodities costing 100 each; sold together for 160 and 40 -> group refund 200, pending 0
        val grouped = SaleSettlement.settleGroup(FundingKind.PREPAID_MONTHLY, listOf(100L, 100L), listOf(160L, 40L))
        assertEquals(200L, grouped.immediateWallet)
        assertEquals(0L, grouped.monthlyIncome)
        assertEquals(0L, grouped.absorbedLoss)

        // Split settlements: refund 100+40=140, pending 60, absorbed 60
        val s1 = SaleSettlement.compute(FundingKind.PREPAID_MONTHLY, 100L, 160L)
        val s2 = SaleSettlement.compute(FundingKind.PREPAID_MONTHLY, 100L, 40L)
        assertEquals(140L, s1.immediateWallet + s2.immediateWallet)
        assertEquals(60L, s1.monthlyIncome + s2.monthlyIncome)
        assertEquals(60L, s1.absorbedLoss + s2.absorbedLoss)
    }

    @Test
    fun `LEGACY_ACCOUNT and LEGACY_CASH follow exact three-state rules`() {
        val accLoss = SaleSettlement.compute(FundingKind.LEGACY_ACCOUNT, 100L, 70L)
        assertEquals(0L, accLoss.immediateWallet)
        assertEquals(0L, accLoss.monthlyIncome)
        assertEquals(30L, accLoss.monthlyExpense)

        val accWin = SaleSettlement.compute(FundingKind.LEGACY_ACCOUNT, 100L, 140L)
        assertEquals(0L, accWin.immediateWallet)
        assertEquals(40L, accWin.monthlyIncome)
        assertEquals(0L, accWin.monthlyExpense)

        val cash = SaleSettlement.compute(FundingKind.LEGACY_CASH, 100L, 70L)
        assertEquals(70L, cash.immediateWallet)
        assertEquals(0L, cash.monthlyIncome)
        assertEquals(0L, cash.monthlyExpense)
    }

    // --- Prepaid stop/restart preserves LotBasis & prevents laundering via bookOffload --------

    @Test
    fun `stopping and restarting auto-trade preserves PREPAID_MONTHLY LotBasis so offload does not wash cost`() {
        val world = PrepaidWorld().apply {
            market("a", x = 0f)
            market("b", x = 2f)
            quote("a", "food", buy = 10f, sell = 8f, excess = 500)
            quote("b", "food", buy = 30f, sell = 25f, deficit = 500)
            wallet = 10_000f
        }
        val fleet = world.fleet("f1", x = 0f)
        val agent = AutoTradeAgent("f1", AgentPhase.EVALUATING, startedAt = 0L)
        world.tick(fleet, agent)
        // Bought 500 food at 10 = 5,000 prepaid
        assertEquals(5_000f, world.wallet, 1e-3f)
        assertEquals(5_000L, world.lots.openPrepaidCostFor("f1"))

        // Stop auto-trade: prepaid lot MUST remain in LotLedger (never cleared or charged to upkeep)
        agent.stop(world)
        assertEquals(5_000L, world.lots.openPrepaidCostFor("f1"))
        assertEquals(0, world.upkeepCharges.size)

        // Move food into loose cargo and restart in OFFLOADING at "b" (pays 12,500)
        fleet.looseCargo["food"] = 500f
        fleet.cargo.remove("food")
        fleet.x = 2f
        val restarted = AutoTradeAgent("f1", AgentPhase.OFFLOADING, startedAt = 1L)
        world.tick(fleet, restarted)

        // Must settle against retained 5,000 basis: refund 5,000, monthly profit 7,500, zero bookOffload!
        assertEquals(10_000f, world.wallet, 1e-3f)
        assertEquals(7_500L, world.monthlyIncome)
        assertEquals(0L, world.offloadBooked)
        assertEquals(0L, world.lots.openPrepaidCostFor("f1"))
    }

    @Test
    fun `explicit player handover retires LotBasis without creating operating loss`() {
        val ledger = LotLedger()
        ledger.add(listOf(LotBasis("o1", 1L, "tx1", "food", 100, 1_000L, fundingKind = FundingKind.PREPAID_MONTHLY, fleetId = "f1")))
        val handed = ledger.transferToPlayer("f1", "food", 40)
        assertEquals(400L, handed.sumOf { it.cost })
        assertEquals(600L, ledger.openPrepaidCostFor("f1"))
    }

    @Test
    fun `unsold cargo on destination refusal keeps open PREPAID_MONTHLY LotBasis`() {
        val world = PrepaidWorld().apply {
            market("a", x = 0f)
            market("b", x = 2f)
            quote("a", "food", buy = 10f, sell = 8f, excess = 500)
            quote("a", "metals", buy = 20f, sell = 18f, excess = 300)
            quote("b", "food", buy = 30f, sell = 25f, deficit = 500)
            quote("b", "metals", buy = 50f, sell = 45f, deficit = 300)
            wallet = 20_000f
        }
        val fleet = world.fleet("f1", x = 0f)
        val agent = AutoTradeAgent("f1", AgentPhase.EVALUATING, startedAt = 0L)
        world.tick(fleet, agent) // buy 500 food (5,000) + 300 metals (6,000) = 11,000
        assertEquals(9_000f, world.wallet, 1e-3f)
        assertEquals(11_000L, world.lots.openPrepaidCostFor("f1"))

        world.quote("b", "metals", buy = 50f, sell = 0f)
        fleet.x = 2f
        world.tick(fleet, agent) // sells food for 12,500; metals stay unsold

        assertEquals(14_000f, world.wallet, 1e-3f) // 9,000 + 5,000 refund
        assertEquals(7_500L, world.monthlyIncome)
        assertEquals(0L, world.monthlyExpense)
        assertEquals(6_000L, world.lots.openPrepaidCostFor("f1")) // metals basis retained!
        assertEquals(300f, fleet.quantityOf("metals"))
    }

    // --- Unified Budget Pool, Locked Floor & Reservation Pruning (M2) --------------------------

    @Test
    fun `BudgetSnapshot computes exact F, K, available formula and matches review example`() {
        // W=700, B=100, I*=300, p=60%, Ro=80 -> F=600, K=540, available=160
        val snap = BudgetSnapshot(wallet = 700f, debt = 0f, reserveFloor = 100f, legacyAccountOwed = 0f, hardCommitments = 0f, investedCapital = 300f)
        assertEquals(600f, snap.freeCash, 1e-4f)
        assertEquals(540f, snap.cap(0.6f), 1e-4f)
        val cOther = Commitment("f2", "a", "b", mapOf("food" to 10), plannedCost = 80f, paidCost = 0f)
        assertEquals(160f, Coordination.availableBudget(snap, 0.6f, true, listOf(cOther), "f1"), 1e-4f)
    }

    @Test
    fun `deterministic reservation pruning prevents mutual deadlock when cash drops`() {
        val snap = BudgetSnapshot(wallet = 80f, debt = 0f, reserveFloor = 0f, legacyAccountOwed = 0f, hardCommitments = 0f, investedCapital = 0f)
        val rA = Commitment("f1", "a", "b", mapOf("food" to 6), plannedCost = 60f, paidCost = 0f)
        val rB = Commitment("f2", "a", "b", mapOf("food" to 6), plannedCost = 60f, paidCost = 0f)

        // Deterministic order: f1 wins, f2 is pruned instead of leaving both at 20.
        val availA = Coordination.availableBudget(snap, 1f, true, listOf(rA, rB), "f1")
        val availB = Coordination.availableBudget(snap, 1f, true, listOf(rA, rB), "f2")
        assertEquals(80f, availA, 1e-4f)
        assertEquals(20f, availB, 1e-4f)
    }

    @Test
    fun `locked reserve floor prevents subsequent purchases from eroding the floor`() {
        val lockedFloor = 250f
        // Round 1: W=1000, B=250 -> can spend 750
        val round1 = BudgetSnapshot(1_000f, 0f, lockedFloor, 0f, 0f, 0f)
        assertEquals(750f, round1.hardPool(1f), 1e-4f)
        // Round 2: after spending 750 (W=250, I*=750), B MUST stay 250 -> 0 left!
        val round2 = BudgetSnapshot(250f, 0f, lockedFloor, 0f, 0f, 750f)
        assertEquals(0f, round2.hardPool(1f), 1e-4f)
    }

    // --- TradePlanner continuation cash never spends unpaid monthly profit (M2) ----------------

    @Test
    fun `TradePlanner second hop cannot spend unpaid monthly profit from first hop`() {
        val markets = listOf(
            MarketView("a", "a", 6, "s1", 0f, 0f, false, mapOf("food" to CommodityQuote(10f, 8f, 100, 0, shelf = 100))),
            MarketView(
                "b", "b", 6, "s2", 2f, 0f, false,
                mapOf(
                    "food" to CommodityQuote(50f, 40f, 0, 100), // earns 3,000 margin, NOT spendable until month-end
                    "metals" to CommodityQuote(30f, 25f, 100, 0, shelf = 100), // needs 3,000 cash -> unaffordable with 1,000 start cash
                ),
            ),
            MarketView("c", "c", 6, "s3", 4f, 0f, false, mapOf("metals" to CommodityQuote(80f, 70f, 0, 100))),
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
        val search = RouteSearch(
            markets,
            listOf(CommodityInfo("food", 1f, false), CommodityInfo("metals", 1f, false)),
            travel, prices, FleetLogistics(1_000f, 0f, 1f), 10f, TIHSettings.DEFAULTS.search,
        )
        // Starting cash = 1,000. Leg 1 buys 100 food (1,000), sells for 4,000 (fuel = 20).
        // Under W2, cashAfter = 1,000 - 1,000 + 1,000 - 20 = 980 (NOT 3,980).
        val plan = TradePlanner(TIHSettings.DEFAULTS.planning).plan(search, credits = 1_000f, creditsFraction = 1f, firstLegBudget = 1_000f, flow = FlowUsage())!!
        assertEquals(listOf("a" to "b"), plan.legs.map { it.sourceId to it.destId })
        assertTrue(plan.legs.all { it.buyCost <= 1_000f })
    }

    // --- Anti-loop pause on full hold with no legal market (m4) --------------------------------

    @Test
    fun `offload with full hold and no accessible market pauses once without looping and resumes when market opens`() {
        val world = FakeWorld().apply {
            market("a", x = 0f)
            markets.getValue("a").accessible = false
        }
        val fleet = FakeFleet("f1", world, x = 0f, cargoCapacity = 100f).apply {
            looseCargo["food"] = 100f
        }
        val sim = Simulation(world)
        val agent = sim.add(fleet, AgentPhase.OFFLOADING)

        sim.run(5)
        assertTrue(agent.isPaused)
        assertEquals(1, sim.eventsOf<AgentEvent.Paused>().size)

        // Open market -> resumes automatically and offloads
        world.quote("a", "food", buy = 10f, sell = 8f)
        world.markets.getValue("a").accessible = true
        sim.run(2)
        assertNull(agent.pausedReason)
        assertTrue(fleet.looseCargo.isEmpty())
    }

    @Test
    fun `offload pauses on EXTERNAL_UNKNOWN plugin failure`() {
        val world = PrepaidWorld().apply {
            market("a", x = 0f)
            quote("a", "food", buy = 10f, sell = 8f)
            offloadSubmitResult = TradeSubmitResult.EXTERNAL_UNKNOWN
        }
        val fleet = world.fleet("f1", x = 0f).apply { looseCargo["food"] = 50f }
        val agent = AutoTradeAgent("f1", AgentPhase.OFFLOADING, startedAt = 0L)
        world.tick(fleet, agent)
        assertTrue(agent.isPaused)
        assertTrue(agent.pausedReason!!.startsWith("external_unknown:offload:"))
    }

    // --- Helper world with real LotLedger ------------------------------------------------------

    private class PrepaidWorld :
        theinvisiblehand.core.time.GameClock,
        TradeMarkets,
        theinvisiblehand.core.autotrade.Ledger {
        private val base = FakeWorld()
        val lots = LotLedger()
        var monthlyIncome = 0L
        var monthlyExpense = 0L
        var absorbedLoss = 0L
        var cargoLoss = 0L
        var offloadBooked = 0L
        val upkeepCharges = ArrayList<Float>()
        var offloadSubmitResult = TradeSubmitResult.COMMITTED
        val events = ArrayList<AgentEvent>()

        var wallet: Float
            get() = base.wallet
            set(value) { base.wallet = value }

        val settings: TIHSettings
            get() = base.settings

        fun market(id: String, system: String = "sys_$id", x: Float, y: Float = 0f, size: Int = 6) =
            base.market(id, system, x, y, size)

        fun fleet(id: String, x: Float, cargoCapacity: Float = 1_000f) =
            FakeFleet(id, base, x, cargoCapacity = cargoCapacity)

        fun quote(
            marketId: String,
            commodity: String,
            buy: Float,
            sell: Float,
            excess: Int = 0,
            deficit: Int = 0,
            supplied: Boolean = false,
            demanded: Boolean = false,
            blackMarket: Boolean = false,
            shelf: Int = 10_000,
        ) = base.quote(marketId, commodity, buy, sell, excess, deficit, supplied, demanded, blackMarket, shelf)

        override fun now(): Long = base.now()
        override fun daysSince(timestamp: Long): Float = base.daysSince(timestamp)
        override fun snapshot(): List<MarketView> = base.snapshot()
        override fun invalidateSnapshot() = base.invalidateSnapshot()
        override fun commodities(): Collection<CommodityInfo> = base.commodities()
        override fun unitCosts() = base.unitCosts()
        override fun prices(): PriceModel = base.prices()
        override fun travelFor(fleet: TradeFleet): TravelModel = base.travelFor(fleet)
        override fun isAccessible(marketId: String): Boolean = base.isAccessible(marketId)
        override fun refresh(marketId: String, commodities: List<String>, allowBlackMarkets: Boolean) = base.refresh(marketId, commodities, allowBlackMarkets)
        override fun liveQuote(marketId: String, commodityId: String, allowBlackMarkets: Boolean): CommodityQuote? = base.liveQuote(marketId, commodityId, allowBlackMarkets)
        override fun nearestAccessible(fleet: TradeFleet): String? = base.nearestAccessible(fleet)
        override fun marketName(marketId: String): String = base.marketName(marketId)
        override fun isExtendedMode(): Boolean = true
        override fun trade(fleet: TradeFleet, trades: List<CommodityTrade>): Boolean = base.trade(fleet, trades)
        override fun offload(fleet: TradeFleet, marketId: String, allowBlackMarkets: Boolean): List<CommodityTrade> = base.offload(fleet, marketId, allowBlackMarkets)
        override fun deposit(amount: Float) = base.deposit(amount)
        override fun bookSale(fleetId: String, revenue: Float, cost: Float, blackMarketSales: Float) = base.bookSale(fleetId, revenue, cost, blackMarketSales)

        override fun lotLedger(): LotLedger = lots

        override fun currentPeriodId(): String = "206-03"

        override fun budgetSnapshot(agents: Collection<AutoTradeAgent>): BudgetSnapshot = BudgetSnapshot(
            wallet = wallet,
            debt = 0f,
            reserveFloor = 0f,
            legacyAccountOwed = lots.openLegacyAccountCost().toFloat(),
            hardCommitments = 0f,
            investedCapital = (lots.openPrepaidCost() + lots.openLegacyAccountCost()).toFloat(),
        )

        override fun credits(): Float = wallet

        override fun settleSaleGroup(
            fleetId: String,
            groupKey: LotGroupKey,
            soldCost: Long,
            revenue: Long,
            blackMarketSales: Long,
        ): SaleSettlement {
            val s = SaleSettlement.compute(groupKey.fundingKind, soldCost, revenue)
            wallet += s.immediateWallet
            monthlyIncome += s.monthlyIncome
            monthlyExpense += s.monthlyExpense
            absorbedLoss += s.absorbedLoss
            return s
        }

        override fun recordPrepaidLoss(fleetId: String, cost: Long) {
            cargoLoss += cost
        }

        override fun recordLegacyAccountLoss(fleetId: String, cost: Long) {
            monthlyExpense += cost
            upkeepCharges += cost.toFloat()
        }

        override fun bookOffload(fleetId: String, revenue: Float, blackMarketSales: Float) {
            offloadBooked += Math.round(revenue)
            monthlyIncome += Math.round(revenue)
        }

        override fun bookUnsold(fleetId: String, cost: Float) {
            upkeepCharges += cost
            monthlyExpense += Math.round(cost)
        }

        override fun tradeResult(
            fleet: TradeFleet,
            trades: List<CommodityTrade>,
            txId: Long,
            prepayAmount: Float,
            onCommitted: () -> Unit,
        ): TradeSubmitResult {
            if (prepayAmount > wallet) return TradeSubmitResult.REJECTED
            wallet -= prepayAmount
            if (!trade(fleet, trades)) {
                wallet += prepayAmount
                return TradeSubmitResult.REJECTED
            }
            onCommitted()
            return TradeSubmitResult.COMMITTED
        }

        override fun offloadResult(
            fleet: TradeFleet,
            marketId: String,
            allowBlackMarkets: Boolean,
            txId: Long,
        ): OffloadResult = OffloadResult(offload(fleet, marketId, allowBlackMarkets), offloadSubmitResult)

        fun tick(fleet: FakeFleet, agent: AutoTradeAgent) {
            val coord = TradeCoordinator({ listOf(agent) }, this, { settings }, this)
            agent.tick(fleet, AgentContext(this, settings, this, this, coord, { _, e -> events += e }))
        }
    }
}
