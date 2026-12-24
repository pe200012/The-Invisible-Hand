package theinvisiblehand.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import theinvisiblehand.core.autotrade.Activity
import theinvisiblehand.core.autotrade.AgentContext
import theinvisiblehand.core.autotrade.AgentEvent
import theinvisiblehand.core.autotrade.AgentPhase
import theinvisiblehand.core.autotrade.AutoTradeAgent
import theinvisiblehand.core.autotrade.CommodityTrade
import theinvisiblehand.core.autotrade.CoordinatorView
import theinvisiblehand.core.autotrade.FakeFleet
import theinvisiblehand.core.autotrade.FakeWorld
import theinvisiblehand.core.autotrade.LotLedger
import theinvisiblehand.core.autotrade.NetworkOperatingFee
import theinvisiblehand.core.autotrade.PlannedLeg
import theinvisiblehand.core.autotrade.PlannedLot
import theinvisiblehand.core.autotrade.TradeFleet
import theinvisiblehand.core.autotrade.TradeMarkets
import theinvisiblehand.core.autotrade.TradeSubmitResult
import theinvisiblehand.core.settings.InsuranceSettings
import theinvisiblehand.core.settings.TIHSettings
import theinvisiblehand.core.trade.CommodityQuote
import theinvisiblehand.core.trade.RouteInsurance

class W3CoreTest {

    private val defaultIns = InsuranceSettings(baseRate = 0.005f, riskRate = 0.045f, escortDiscount = 0.65f)

    // --- RouteInsurance formula & escort ratio (M7) --------------------------------------------

    @Test
    fun `effectiveCombatDp filters mothballed, civilian and non-deployable ships and scales by CR and hull`() {
        val ships = listOf(
            // Active combat frigate: 10 * min(1, 0.5 / 0.7) * 0.8
            RouteInsurance.EscortShip(dp = 10f, cr = 0.5f, maxCr = 0.7f, hullFraction = 0.8f),
            // Over-max CR clamps at 1.0: 20 * 1.0 * 1.0 = 20
            RouteInsurance.EscortShip(dp = 20f, cr = 0.9f, maxCr = 0.7f, hullFraction = 1.0f),
            // Zero maxCR floors at 0.01: 5 * min(1, 0.2 / 0.01) * 0.5 = 2.5
            RouteInsurance.EscortShip(dp = 5f, cr = 0.2f, maxCr = 0f, hullFraction = 0.5f),
            // Excluded ships
            RouteInsurance.EscortShip(dp = 40f, cr = 1f, maxCr = 1f, hullFraction = 1f, active = false),
            RouteInsurance.EscortShip(dp = 30f, cr = 1f, maxCr = 1f, hullFraction = 1f, civilian = true),
            RouteInsurance.EscortShip(dp = 25f, cr = 1f, maxCr = 1f, hullFraction = 1f, combatDeployable = false),
        )
        val expected = 10f * (0.5f / 0.7f) * 0.8f + 20f + 2.5f
        assertEquals(expected, RouteInsurance.effectiveCombatDp(ships), 1e-4f)
    }

    @Test
    fun `route insurance matches risk and escort discount formulas and returns zero in Extended Mode`() {
        assertEquals(8f + 300f / 150f, RouteInsurance.requiredEscort(300f), 1e-4f)
        assertEquals(0.5f, RouteInsurance.escortRatio(5f, 300f), 1e-4f)
        assertEquals(1.0f, RouteInsurance.escortRatio(50f, 300f), 1e-4f)

        // Low risk, no escort: r = 0.10, h = 0 -> rate = 0.005 + 0.045 * 0.10 = 0.0095 (0.95%)
        val lowRate = RouteInsurance.rate(defaultIns, effectiveDp = 0f, cargoSpace = 150f, ly = 0f, disrupted = false, knownHostileThreat = false)
        assertEquals(0.0095f, lowRate, 1e-5f)

        // High risk, no escort: r = 1.0, h = 0 -> rate = 0.05 (5%)
        val highUnescorted = RouteInsurance.quote(
            extendedMode = false,
            settings = defaultIns,
            insuredValue = 100_000.0,
            effectiveDp = 0f,
            cargoSpace = 300f,
            ly = 30f,
            disrupted = true,
            knownHostileThreat = true,
        )
        assertEquals(5_000L, highUnescorted)

        // High risk, full escort: r = 1.0, h = 1.0 -> rate = 0.005 + 0.045 * 0.35 = 0.02075 (2.075%)
        val highEscorted = RouteInsurance.quote(
            extendedMode = false,
            settings = defaultIns,
            insuredValue = 100_000.0,
            effectiveDp = 20f,
            cargoSpace = 300f,
            ly = 30f,
            disrupted = true,
            knownHostileThreat = true,
        )
        assertEquals(2_075L, highEscorted)
        assertTrue(highEscorted < highUnescorted)

        // Extended Mode: ALWAYS 0 even under maximum risk and zero escort
        val extendedPremium = RouteInsurance.quote(
            extendedMode = true,
            settings = defaultIns,
            insuredValue = 100_000.0,
            effectiveDp = 0f,
            cargoSpace = 300f,
            ly = 30f,
            disrupted = true,
            knownHostileThreat = true,
        )
        assertEquals(0L, extendedPremium)

        // Unique item valuation cap at 100k
        assertEquals(100_000.0, RouteInsurance.capItemUnitValue(250_000.0))
        assertEquals(12_500.0, RouteInsurance.capItemUnitValue(12_500.0))
        assertEquals(0.0, RouteInsurance.capItemUnitValue(Double.NaN))
    }

    @Test
    fun `incrementalPremium charges only positive excess above highest already-paid exposure`() {
        assertEquals(950L, RouteInsurance.incrementalPremium(950L, 0L))
        assertEquals(1_050L, RouteInsurance.incrementalPremium(2_000L, 950L))
        assertEquals(0L, RouteInsurance.incrementalPremium(1_200L, 2_000L))
        assertEquals(0L, RouteInsurance.incrementalPremium(2_000L, 2_000L))
    }

    // --- AutoTradeAgent insurance preview, prepay & reroute (M7) -------------------------------

    private fun testSettings(): TIHSettings = TIHSettings.DEFAULTS.copy(
        search = TIHSettings.DEFAULTS.search.copy(minProfitPerDay = 0f, minMarginPerDay = 0f, priceTradeMinMargin = 0f),
        insurance = defaultIns,
    )

    private class NoopCoordinator(private val budget: Float) : CoordinatorView {
        override fun credits(): Float = budget
        override fun budgetFor(fleetId: String): Float = budget
        override fun unconstrainedBudget(): Float = budget
        override fun flowFor(fleetId: String) = theinvisiblehand.core.trade.FlowUsage()
        override fun mayPlan(agent: AutoTradeAgent): Boolean = true
        override fun marketsWorkedByOthers(fleetId: String): List<Set<String>> = emptyList()
    }

    @Test
    fun `AutoTradeAgent rejects thin trade that turns negative after insurance in normal mode, allows in Extended Mode`() {
        fun runOnce(extended: Boolean): Pair<AutoTradeAgent, MutableList<Long>> {
            val world = FakeWorld(testSettings())
            world.market("a", x = 0f, y = 0f)
            world.quote("a", "food", buy = 100f, sell = 95f, excess = 1000, supplied = true, shelf = 1000)
            world.market("b", x = 30f, y = 0f)
            world.quote("b", "food", buy = 110f, sell = 103f, deficit = 1000, demanded = true, shelf = 1000)
            val recordedFees = ArrayList<Long>()
            var prepaySeen = -1f
            val markets = object : TradeMarkets by world {
                override fun isExtendedMode(): Boolean = extended
                override fun marketDisrupted(marketId: String): Boolean = marketId == "b"
                override fun marketHostileThreat(marketId: String): Boolean = marketId == "b"
                override fun tradeResult(fleet: TradeFleet, trades: List<CommodityTrade>, txId: Long, prepayAmount: Float, onCommitted: () -> Unit): TradeSubmitResult {
                    prepaySeen = prepayAmount
                    onCommitted()
                    return TradeSubmitResult.COMMITTED
                }
                override fun tradeResultWithKey(fleet: TradeFleet, trades: List<CommodityTrade>, txId: Long, txKey: String, prepayAmount: Float, onCommitted: () -> Unit): TradeSubmitResult =
                    tradeResult(fleet, trades, txId, prepayAmount, onCommitted)
            }
            val ledger = object : theinvisiblehand.core.autotrade.Ledger by world {
                private val book = LotLedger()
                override fun lotLedger(): LotLedger = book
                override fun recordFeePaid(fleetId: String, fee: Long) { recordedFees += fee }
            }
            val fleet = FakeFleet("f1", world, x = 0f, y = 0f, cargoCapacity = 1000f, fuelCapacity = 100f)
            val leg = PlannedLeg("a", "b", listOf(PlannedLot("food", 1000, 100_000f)), 103_000f, 3_000f, 3f)
            val agent = AutoTradeAgent("f1", AgentPhase.TO_SOURCE, world.now())
            val legField = AutoTradeAgent::class.java.getDeclaredField("leg").apply { isAccessible = true }
            legField.set(agent, leg)
            val ctx = AgentContext(world, testSettings(), markets, ledger, NoopCoordinator(200_000f), { _, _ -> })
            agent.tick(fleet, ctx)
            assertTrue(prepaySeen >= 0f || !extended)
            return agent to recordedFees
        }

        // Normal mode: cost 100k, rev 103k, high-risk unescorted insurance 5k -> net -2k -> rejected
        val (normalAgent, normalFees) = runOnce(extended = false)
        assertEquals(AgentPhase.EVALUATING, normalAgent.phase)
        assertTrue(normalFees.isEmpty())

        // Extended mode: insurance is 0 -> net +3k -> bought with zero fee
        val (extAgent, extFees) = runOnce(extended = true)
        assertEquals(AgentPhase.TO_DEST, extAgent.phase)
        assertEquals(0L, extAgent.leg?.insurancePaid)
        assertTrue(extFees.isEmpty())
    }

    @Test
    fun `reroute charges only positive surcharge and never blocks escape when surcharge cannot be afforded`() {
        val world = FakeWorld(testSettings())
        world.market("a", x = 0f, y = 0f)
        world.quote("a", "food", buy = 100f, sell = 95f, excess = 100, supplied = true, shelf = 100)
        world.market("b", x = 0f, y = 0f)
        world.quote("b", "food", buy = 120f, sell = 50f, deficit = 200, demanded = true, shelf = 200)
        world.market("c", x = 30f, y = 0f)
        world.quote("c", "food", buy = 200f, sell = 150f, deficit = 200, demanded = true, shelf = 200)
        val charges = ArrayList<Long>()
        val fees = ArrayList<Long>()
        var allowCharge = true
        val markets = object : TradeMarkets by world {
            override fun isExtendedMode(): Boolean = false
            override fun marketDisrupted(marketId: String): Boolean = marketId == "c"
            override fun marketHostileThreat(marketId: String): Boolean = marketId == "c"
            override fun chargeInsurance(fleet: TradeFleet, amount: Long): Boolean {
                charges += amount
                return allowCharge
            }
        }
        val ledger = object : theinvisiblehand.core.autotrade.Ledger by world {
            override fun recordFeePaid(fleetId: String, fee: Long) { fees += fee }
        }
        val fleet = FakeFleet("f1", world, x = 0f, y = 0f, cargoCapacity = 300f, fuelCapacity = 100f).apply {
            addCargo("food", 100f)
        }
        val leg = PlannedLeg("a", "b", listOf(PlannedLot("food", 100, 10_000f)), 12_000f, 2_000f, 1f).apply {
            insurancePaid = 100L
            insuranceValueBase = 10_000.0
        }
        val agent = AutoTradeAgent("f1", AgentPhase.TO_DEST, world.now())
        AutoTradeAgent::class.java.getDeclaredField("leg").apply { isAccessible = true }.set(agent, leg)
        AutoTradeAgent::class.java.getDeclaredField("cargoCost").apply { isAccessible = true }.set(agent, 10_000f)
        val events = ArrayList<AgentEvent>()
        val ctx = AgentContext(world, testSettings(), markets, ledger, NoopCoordinator(100_000f), { _, e -> events += e })

        // First reroute b -> c (5% of 10k = 500, already paid 100 -> surcharge = 400)
        agent.tick(fleet, ctx)
        assertEquals("c", agent.leg?.destId)
        assertEquals(listOf(400L), charges)
        assertEquals(listOf(400L), fees)
        assertEquals(500L, agent.leg?.insurancePaid)

        // Second reroute when player cannot afford surcharge: escape must NOT be blocked
        world.quote("c", "food", buy = 120f, sell = 40f, deficit = 200, demanded = true, shelf = 200)
        world.market("d", x = 30f, y = 0f)
        world.quote("d", "food", buy = 220f, sell = 160f, deficit = 200, demanded = true, shelf = 200)
        val oldLeg = agent.leg!!
        oldLeg.insurancePaid = 100L
        allowCharge = false
        AutoTradeAgent::class.java.getDeclaredField("lastReroute").apply { isAccessible = true }.set(agent, theinvisiblehand.core.time.NEVER)
        agent.tick(fleet, ctx)
        assertEquals("d", agent.leg?.destId)
        assertEquals(100L, agent.leg?.insurancePaid)
        assertTrue(events.any { it is AgentEvent.Rerouted && it.toMarketId == "d" })
    }

    // --- NetworkOperatingFee curve & carry-forward rules (C6 / M3) -----------------------------

    @Test
    fun `NetworkOperatingFee matches 200k e=2 examples, reversals, empty months and caps`() {
        val t = 200_000.0
        val e = 2.0

        // 800k profit, no prior loss -> 800k * (1 - sqrt(200k / 800k)) = 800k * 0.5 = 400k
        val case1 = NetworkOperatingFee.compute(0L, NetworkOperatingFee.PeriodSummary(800_000L, 0L, 0L), t, e)
        assertEquals(800_000L, case1.profitBase)
        assertEquals(400_000L, case1.fee)
        assertEquals(0L, case1.closingLoss)

        // Earn 800k then suffer 700k confirmed loss -> P = 100k <= 200k -> fee resets to 0
        val case2 = NetworkOperatingFee.compute(0L, NetworkOperatingFee.PeriodSummary(800_000L, 700_000L, 0L), t, e)
        assertEquals(100_000L, case2.profitBase)
        assertEquals(0L, case2.fee)
        assertEquals(0L, case2.closingLoss)

        // Prior-month loss 50k, earn 500k -> X = 450k -> 450k * (1 - sqrt(200k/450k)) = 450k * 1/3 = 150k
        val case3 = NetworkOperatingFee.compute(50_000L, NetworkOperatingFee.PeriodSummary(500_000L, 0L, 0L), t, e)
        assertEquals(450_000L, case3.taxableProfit)
        assertEquals(150_000L, case3.fee)
        assertEquals(0L, case3.closingLoss)

        // Prior-month loss 50k, earn 500k then lose 300k -> P = 200k, X = 150k <= 200k -> fee = 0
        val case4 = NetworkOperatingFee.compute(50_000L, NetworkOperatingFee.PeriodSummary(500_000L, 300_000L, 0L), t, e)
        assertEquals(150_000L, case4.taxableProfit)
        assertEquals(0L, case4.fee)

        // Empty month discards carry-forward (openingLoss = 0)
        val case5 = NetworkOperatingFee.compute(0L, NetworkOperatingFee.PeriodSummary(500_000L, 0L, 0L), t, e)
        assertEquals(500_000L, case5.taxableProfit)
        assertTrue(case5.fee > case3.fee)

        // Net loss month carries closingLoss = -P to next month only
        val lossMonth = NetworkOperatingFee.compute(20_000L, NetworkOperatingFee.PeriodSummary(10_000L, 60_000L, 5_000L), t, e)
        assertEquals(-55_000L, lossMonth.profitBase)
        assertEquals(0L, lossMonth.fee)
        assertEquals(55_000L, lossMonth.closingLoss)

        // Shadow mode computes profitBase & closingLoss but charges 0
        val shadow = NetworkOperatingFee.compute(0L, NetworkOperatingFee.PeriodSummary(800_000L, 0L, 0L), t, e, shadowOnly = true)
        assertEquals(0L, shadow.fee)
        assertTrue(shadow.shadowOnly)
        assertEquals(800_000L, shadow.profitBase)

        // Invalid parameters disable fee safely
        assertEquals(0L, NetworkOperatingFee.compute(0L, NetworkOperatingFee.PeriodSummary(800_000L, 0L, 0L), 0.0, e).fee)
        assertEquals(0L, NetworkOperatingFee.compute(0L, NetworkOperatingFee.PeriodSummary(800_000L, 0L, 0L), t, -1.0).fee)
        assertEquals(0L, NetworkOperatingFee.compute(0L, NetworkOperatingFee.PeriodSummary(800_000L, 0L, 0L), Double.NaN, e).fee)

        // Period progression across year boundary
        assertEquals("207-1", NetworkOperatingFee.nextFullPeriod("206-12"))
        assertEquals("206-5", NetworkOperatingFee.nextFullPeriod("206-4"))
        assertFalse(NetworkOperatingFee.isActiveForPeriod("206-4", "206-5"))
        assertTrue(NetworkOperatingFee.isActiveForPeriod("206-5", "206-5"))
        assertTrue(NetworkOperatingFee.isActiveForPeriod("207-1", "206-5"))
        assertFalse(NetworkOperatingFee.isActiveForPeriod("206-4", null))
    }

    @Test
    fun `NetworkOperatingFee caps fee at unpaid grossProfit even with extreme exponent`() {
        val calc = NetworkOperatingFee.compute(0L, NetworkOperatingFee.PeriodSummary(grossProfit = 100_000L, confirmedLoss = 0L, directFees = 0L), threshold = 1.0, exponent = 100.0)
        assertTrue(calc.fee in 0L..100_000L)
    }
}
