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
import theinvisiblehand.core.autotrade.CoordinatorView
import theinvisiblehand.core.autotrade.Ledger
import theinvisiblehand.core.autotrade.TradeFleet
import theinvisiblehand.core.autotrade.TradeMarkets
import theinvisiblehand.core.autotrade.TradeSubmitResult
import theinvisiblehand.core.dispatch.CargoKey
import theinvisiblehand.core.dispatch.CargoKind
import theinvisiblehand.core.dispatch.CargoRoom
import theinvisiblehand.core.dispatch.DispatchEstimates
import theinvisiblehand.core.dispatch.DispatchMode
import theinvisiblehand.core.logistics.CarrierIdentity
import theinvisiblehand.core.settings.TIHSettings
import theinvisiblehand.core.time.GameClock
import theinvisiblehand.core.trade.CommodityInfo
import theinvisiblehand.core.trade.CommodityQuote
import theinvisiblehand.core.trade.FleetLogistics
import theinvisiblehand.core.trade.FlowUsage
import theinvisiblehand.core.trade.MarketView
import theinvisiblehand.core.trade.PriceModel
import theinvisiblehand.core.trade.TravelModel
import theinvisiblehand.core.trade.UnitCosts
import theinvisiblehand.core.transfer.StandingKind
import theinvisiblehand.core.transfer.StandingLine
import theinvisiblehand.core.transfer.StandingTransfer
import theinvisiblehand.core.transfer.TransferDestination
import theinvisiblehand.core.transfer.TransferLine
import theinvisiblehand.core.transfer.TransferOrder
import theinvisiblehand.core.transfer.TransferStage

class W1CoreTest {

    // --- CarrierIdentity tokens & entity generations -------------------------------------------

    @Test
    fun `CarrierIdentity enforces token and entity generation while staying compatible with legacy saves`() {
        val epoch = CarrierIdentity.format("grp_1", "fleet_a", 7)
        assertTrue(CarrierIdentity.matchesFleet(epoch, "fleet_a"))
        assertFalse(CarrierIdentity.matchesFleet(epoch, "fleet_b")) // rebuilt entity with new fleet id
        assertTrue(CarrierIdentity.matchesFleet(null, "fleet_b")) // legacy save without carrierEpoch

        assertTrue(CarrierIdentity.matchesToken("ord_1", 7, "ord_1", 7))
        assertFalse(CarrierIdentity.matchesToken("ord_2", 7, "ord_1", 7)) // same task type, new order
        assertFalse(CarrierIdentity.matchesToken("ord_1", 8, "ord_1", 7)) // stale epoch
        assertFalse(CarrierIdentity.matchesToken(null, 0, "ord_1", 7)) // Q03: tokenized order rejects untokenized task
        assertTrue(CarrierIdentity.matchesToken("ord_2", 9, null, null)) // untokenized check
        assertTrue(CarrierIdentity.matchesToken(null, 0, null, null)) // untokenized check on untokenized legacy task
    }

    // --- AutoTradeAgent atomic commit order, re-entrancy & EXTERNAL_UNKNOWN pause --------------

    @Test
    fun `AutoTradeAgent updates internal state before UI events and pauses without retrying on EXTERNAL_UNKNOWN`() {
        val events = ArrayList<AgentEvent>()
        val seenTxIds = ArrayList<Long>()
        var phaseDuringCommit: AgentPhase? = null
        var callsAfterExternalUnknown = 0
        lateinit var agent: AutoTradeAgent
        val world = FakeMarketWorld(
            buyPrice = 10f,
            sellPrice = 25f,
            onTrade = { fleet, trades, txId, onCommitted ->
                seenTxIds += txId
                if (trades.any { !it.sale }) {
                    // Simulate physical buy + external plugin failure
                    for (t in trades) fleet.addCargo(t.commodityId, t.quantity)
                    onCommitted()
                    phaseDuringCommit = agent.phase
                    TradeSubmitResult.EXTERNAL_UNKNOWN
                } else {
                    callsAfterExternalUnknown++
                    TradeSubmitResult.REJECTED
                }
            },
        )
        agent = AutoTradeAgent("f1", AgentPhase.EVALUATING, startedAt = 0L)
        val fleet = FakeFleet("f1", "a")
        val ctx = world.context(events)

        agent.tick(fleet, ctx)
        // Wait for buy at source (already at "a")
        agent.tick(fleet, ctx)
        assertEquals(AgentPhase.TO_DEST, phaseDuringCommit)
        assertEquals(AgentPhase.TO_DEST, agent.phase)
        assertTrue(agent.cargoCost > 0f)
        assertTrue(agent.isPaused)
        assertNotNull(agent.pausedReason)
        assertEquals(1, seenTxIds.size)
        assertEquals(1L, seenTxIds.single())
        assertTrue(events.any { it is AgentEvent.Paused })

        // Subsequent ticks stay paused and never retry buy/sell
        fleet.at = "b"
        agent.tick(fleet, ctx)
        agent.tick(fleet, ctx)
        assertEquals(1, seenTxIds.size)
        assertEquals(0, callsAfterExternalUnknown)
    }

    @Test
    fun `AutoTradeAgent keeps committed buy when UI notification throws`() {
        var buyCount = 0
        val world = FakeMarketWorld(
            buyPrice = 10f,
            sellPrice = 25f,
            onTrade = { fleet, trades, _, onCommitted ->
                buyCount++
                for (t in trades) fleet.addCargo(t.commodityId, t.quantity)
                onCommitted()
                TradeSubmitResult.COMMITTED
            },
        )
        val agent = AutoTradeAgent("f1", AgentPhase.EVALUATING, startedAt = 0L)
        val fleet = FakeFleet("f1", "a")
        val ctx = world.context(
            events = ArrayList(),
            emitHook = { _, e -> if (e is AgentEvent.Bought) throw RuntimeException("UI boom") },
        )

        agent.tick(fleet, ctx)
        assertEquals(1, buyCount)
        assertEquals(AgentPhase.TO_DEST, agent.phase)
        assertTrue(agent.cargoCost > 0f)
        assertFalse(agent.isPaused)
    }

    @Test
    fun `AutoTradeAgent rejects re-entrant tick during sell and preserves sale accounting`() {
        var agentRef: AutoTradeAgent? = null
        var fleetRef: FakeFleet? = null
        var ctxRef: AgentContext? = null
        var tradeCalls = 0
        val ledger = FakeLedger()
        val world = FakeMarketWorld(
            buyPrice = 10f,
            sellPrice = 30f,
            ledger = ledger,
            onTrade = { fleet, trades, _, onCommitted ->
                tradeCalls++
                if (trades.any { !it.sale }) {
                    for (t in trades) fleet.addCargo(t.commodityId, t.quantity)
                    onCommitted()
                    TradeSubmitResult.COMMITTED
                } else {
                    for (t in trades) fleet.removeCargo(t.commodityId, t.quantity)
                    onCommitted()
                    // Re-entrant tick from a simulated sector listener after internal state updated
                    agentRef!!.tick(fleetRef!!, ctxRef!!)
                    TradeSubmitResult.COMMITTED
                }
            },
        )
        val agent = AutoTradeAgent("f1", AgentPhase.EVALUATING, startedAt = 0L)
        val fleet = FakeFleet("f1", "a")
        val events = ArrayList<AgentEvent>()
        val ctx = world.context(events)
        agentRef = agent
        fleetRef = fleet
        ctxRef = ctx

        // Buy at "a"
        agent.tick(fleet, ctx)
        assertEquals(AgentPhase.TO_DEST, agent.phase)
        val buyCost = agent.cargoCost
        assertTrue(buyCost > 0f)

        // Move to "b" and sell (listener triggers re-entrant tick; must not double-book)
        fleet.at = "b"
        agent.tick(fleet, ctx)
        assertEquals(1, ledger.sales)
        assertEquals(1, agent.tradesCompleted)
        assertEquals(2, tradeCalls) // 1 buy + 1 sell (no duplicate sell)
        assertNull(agent.pausedReason)
    }

    @Test
    fun `AutoTradeAgent keeps state unchanged when trade is REJECTED`() {
        val ledger = FakeLedger()
        val world = FakeMarketWorld(
            buyPrice = 10f,
            sellPrice = 25f,
            ledger = ledger,
            onTrade = { _, _, _, _ -> TradeSubmitResult.REJECTED },
        )
        val agent = AutoTradeAgent("f1", AgentPhase.EVALUATING, startedAt = 0L)
        val fleet = FakeFleet("f1", "a")
        val events = ArrayList<AgentEvent>()
        val ctx = world.context(events)

        agent.tick(fleet, ctx)
        assertEquals(0f, agent.cargoCost)
        assertEquals(0, ledger.sales)
        assertEquals(0, agent.tradesCompleted)
        assertFalse(agent.isPaused)
        assertTrue(events.any { it is AgentEvent.Replanned })
    }

    // --- SELL -> STORE courier redirect anti-evasion (M7) --------------------------------------

    @Test
    fun `redirectCost charges full storage freight when switching SELL to STORE near destination`() {
        // 1,000 units, 20 ly initial distance, 0.25 credits/unit/ly -> full freight = 5,000
        // Near port: only 0.2 ly left -> naive remaining freight would be 50 (evasion!)
        val cost = DispatchEstimates.redirectCost(
            currentMode = DispatchMode.SELL,
            newMode = DispatchMode.STORE,
            units = 1_000f,
            currentBurn = 200f,
            newBurn = 200f,
            paidStoreLy = 0f,
            newStoreLy = 20f,
            ratePerUnitLy = 0.25f,
        )
        assertEquals(5_000f, cost, 1e-3f)

        // Subsequent STORE -> STORE for 25 ly charges only the 5 ly difference (1,250) plus extra burn
        val upgrade = DispatchEstimates.redirectCost(
            currentMode = DispatchMode.STORE,
            newMode = DispatchMode.STORE,
            units = 1_000f,
            currentBurn = 200f,
            newBurn = 350f,
            paidStoreLy = 20f,
            newStoreLy = 25f,
            ratePerUnitLy = 0.25f,
        )
        assertEquals(1_400f, upgrade, 1e-3f)

        // Switching STORE -> SELL charges no extra freight
        val toSell = DispatchEstimates.redirectCost(
            currentMode = DispatchMode.STORE,
            newMode = DispatchMode.SELL,
            units = 1_000f,
            currentBurn = 200f,
            newBurn = 200f,
            paidStoreLy = 20f,
            newStoreLy = 20f,
            ratePerUnitLy = 0.25f,
        )
        assertEquals(0f, toSell, 1e-3f)
    }

    // --- TOP_UP in-transit deduction (M9) ------------------------------------------------------

    @Test
    fun `inTransitQuantities prevents double TOP_UP across two concurrent orders`() {
        val food = CargoKey(CargoKind.COMMODITY, "food")
        val orderA = TransferOrder(
            "t1", "f1", 0L, "src1",
            lines = listOf(TransferLine(CargoKind.COMMODITY, "food", null, "Food", wanted = 100f).apply { taken = 40f }),
            ships = emptyList(),
        ).apply {
            destination = TransferDestination.STORAGE
            destinationMarketId = "dest"
            stage = TransferStage.DELIVERING
            loadGoods(food, 40f)
        }
        // Returning or stockpile-mismatched orders must NOT count toward STORAGE dest
        val returningOrder = TransferOrder(
            "t2", "f2", 0L, "src2",
            lines = listOf(TransferLine(CargoKind.COMMODITY, "food", null, "Food", wanted = 50f)),
            ships = emptyList(),
        ).apply {
            destination = TransferDestination.STORAGE
            destinationMarketId = "dest"
            stage = TransferStage.RETURNING
            loadGoods(food, 50f)
        }
        val stockpileOrder = TransferOrder(
            "t3", "f3", 0L, "src3",
            lines = listOf(TransferLine(CargoKind.COMMODITY, "food", null, "Food", wanted = 70f)),
            ships = emptyList(),
        ).apply {
            destination = TransferDestination.STOCKPILE
            destinationMarketId = "dest"
            stage = TransferStage.PICKING_UP
        }

        val inbound = TransferOrder.inTransitQuantities(
            orders = listOf(orderA, returningOrder, stockpileOrder),
            destinationMarketId = "dest",
            intoStockpile = false,
        )
        // orderA promises 40 aboard + 60 remaining = 100 total
        assertEquals(100f, inbound[food] ?: 0f, 1e-4f)

        val standing = StandingTransfer(
            "s1", "f4", StandingKind.TOP_UP, 0L, listOf("src4"), "dest",
            listOf(StandingLine(CargoKind.COMMODITY, "food", null, "Food", 100f)),
        )
        val effectiveHeld = TransferOrder.withInTransit(emptyMap(), inbound)
        assertTrue(standing.topUpNeed(effectiveHeld).isEmpty())

        // Excluding orderA lets orderA see only real destination stock (not its own remaining)
        val excludingSelf = TransferOrder.inTransitQuantities(
            orders = listOf(orderA),
            destinationMarketId = "dest",
            intoStockpile = false,
            excludeOrderId = "t1",
        )
        assertTrue(excludingSelf.isEmpty())

        // Stockpile query counts only stockpileOrder
        val stockpileInbound = TransferOrder.inTransitQuantities(
            orders = listOf(orderA, returningOrder, stockpileOrder),
            destinationMarketId = "dest",
            intoStockpile = true,
        )
        assertEquals(70f, stockpileInbound[food] ?: 0f, 1e-4f)
    }

    // --- helpers -------------------------------------------------------------------------------

    private class FakeLedger : Ledger {
        var sales = 0
        var cash = 100_000f
        override fun credits(): Float = cash
        override fun bookSale(fleetId: String, revenue: Float, cost: Float, blackMarketSales: Float) {
            sales++
            cash += revenue - cost
        }
        override fun bookOffload(fleetId: String, revenue: Float, blackMarketSales: Float) {
            cash += revenue
        }
        override fun bookUnsold(fleetId: String, cost: Float) {
            cash -= cost
        }
        override fun deposit(amount: Float) {
            cash += amount
        }
    }

    private class FakeFleet(override val id: String, var at: String) : TradeFleet {
        override val name = "Fleet $id"
        private val cargo = HashMap<String, Float>()
        override fun logistics() = FleetLogistics(cargoSpaceLeft = 1000f, fuelSpaceLeft = 500f, fuelPerLy = 1f)
        override fun quantityOf(commodityId: String): Float = cargo[commodityId] ?: 0f
        override fun addCargo(commodityId: String, quantity: Float) {
            cargo.merge(commodityId, quantity) { a, b -> a + b }
        }
        override fun removeCargo(commodityId: String, quantity: Float) {
            val left = (cargo[commodityId] ?: 0f) - quantity
            if (left <= 0f) cargo.remove(commodityId) else cargo[commodityId] = left
        }
        override fun hasCargoToOffload() = false
        override fun cargoFull() = false
        override fun isAt(marketId: String) = at == marketId
        override fun systemId() = at
        override fun hyperspacePositionLy() = 0f to 0f
        override fun travelTo(marketId: String, activity: theinvisiblehand.core.autotrade.Activity) {}
        override fun hold(marketId: String?, activity: theinvisiblehand.core.autotrade.Activity) {}
        override fun idleMarketId(): String? = null
    }

    private inner class FakeMarketWorld(
        private val buyPrice: Float,
        private val sellPrice: Float,
        private val ledger: FakeLedger = FakeLedger(),
        private val onTrade: (TradeFleet, List<CommodityTrade>, Long, () -> Unit) -> TradeSubmitResult,
    ) : TradeMarkets {
        private val qBuy = CommodityQuote(buyPrice, buyPrice * 0.8f, excess = 200, deficit = 0, supplied = true, demanded = false, blackMarket = false, shelf = 200)
        private val qSell = CommodityQuote(sellPrice * 1.2f, sellPrice, excess = 0, deficit = 200, supplied = false, demanded = true, blackMarket = false, shelf = 0)
        private val markets = listOf(
            MarketView("a", "Market A", 5, "a", 0f, 0f, false, mapOf("food" to qBuy)),
            MarketView("b", "Market B", 5, "b", 2f, 0f, false, mapOf("food" to qSell)),
        )
        override fun snapshot() = markets
        override fun invalidateSnapshot() {}
        override fun commodities() = listOf(CommodityInfo("food", 1f, storedAsFuel = false))
        override fun unitCosts() = UnitCosts(supplies = 30f, fuel = 25f)
        override fun prices() = object : PriceModel {
            override fun buyTotal(marketId: String, commodityId: String, quantity: Int) = buyPrice * quantity
            override fun sellTotal(marketId: String, commodityId: String, quantity: Int) = sellPrice * quantity
        }
        override fun travelFor(fleet: TradeFleet) = object : TravelModel {
            override fun daysFromFleet(marketId: String) = if (fleet.isAt(marketId)) 0f else 1f
            override fun lyFromFleet(marketId: String) = if (fleet.isAt(marketId)) 0f else 2f
            override fun days(fromMarketId: String, toMarketId: String) = if (fromMarketId == toMarketId) 0f else 1f
            override fun ly(fromMarketId: String, toMarketId: String) = if (fromMarketId == toMarketId) 0f else 2f
        }
        override fun isAccessible(marketId: String) = marketId == "a" || marketId == "b"
        override fun refresh(marketId: String, commodities: List<String>, allowBlackMarkets: Boolean) {}
        override fun liveQuote(marketId: String, commodityId: String, allowBlackMarkets: Boolean) =
            if (marketId == "a") qBuy else if (marketId == "b") qSell else null
        override fun nearestAccessible(fleet: TradeFleet) = "a"
        override fun marketName(marketId: String) = marketId
        override fun trade(fleet: TradeFleet, trades: List<CommodityTrade>) =
            tradeResult(fleet, trades, 0L) {} == TradeSubmitResult.COMMITTED
        override fun tradeResult(
            fleet: TradeFleet,
            trades: List<CommodityTrade>,
            txId: Long,
            prepayAmount: Float,
            onCommitted: () -> Unit,
        ): TradeSubmitResult = onTrade(fleet, trades, txId, onCommitted)
        override fun offload(fleet: TradeFleet, marketId: String, allowBlackMarkets: Boolean) = emptyList<CommodityTrade>()

        fun context(
            events: MutableList<AgentEvent>,
            emitHook: (TradeFleet, AgentEvent) -> Unit = { _, _ -> },
        ): AgentContext = AgentContext(
            clock = object : GameClock {
                override fun now() = 100L
                override fun daysSince(timestamp: Long) = 1f
            },
            settings = TIHSettings.DEFAULTS,
            markets = this,
            ledger = ledger,
            coordinator = object : CoordinatorView {
                override fun credits() = ledger.cash
                override fun budgetFor(fleetId: String) = ledger.cash
                override fun unconstrainedBudget() = ledger.cash
                override fun flowFor(fleetId: String) = FlowUsage()
                override fun mayPlan(agent: AutoTradeAgent) = true
                override fun marketsWorkedByOthers(fleetId: String) = emptyList<Set<String>>()
            },
            events = { f, e ->
                events += e
                emitHook(f, e)
            },
        )
    }
}
