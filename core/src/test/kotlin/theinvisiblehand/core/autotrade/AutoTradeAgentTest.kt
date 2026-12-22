package theinvisiblehand.core.autotrade

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import theinvisiblehand.core.settings.TIHSettings

class AutoTradeAgentTest {

    /** A buys food at 10, B pays 25; 2 ly apart. */
    private fun foodRun(world: FakeWorld = FakeWorld()): FakeWorld = world.apply {
        market("a", x = 0f)
        market("b", x = 2f)
        quote("a", "food", buy = 10f, sell = 8f, excess = 500)
        quote("b", "food", buy = 30f, sell = 25f, deficit = 500)
    }

    @Test
    fun `arrival refresh shrinks a black market lot and books just the units bought`() {
        val world = foodRun().apply {
            quote("a", "food", 10f, 8f, excess = 500, blackMarket = true, shelf = 260)
            onRefresh = { id ->
                if (id == "a") quote("a", "food", 11f, 8f, excess = 500, blackMarket = true, shelf = 120)
            }
        }
        val sim = Simulation(world)
        sim.blackMarkets += "f1"
        val fleet = FakeFleet("f1", world, x = 4f)
        val agent = sim.add(fleet)
        sim.step()
        assertEquals(260, agent.leg!!.lots.single().quantity)
        sim.step()
        assertEquals(120f, fleet.quantityOf("food"))
        assertEquals(0, world.markets.getValue("a").quotes.getValue("food").shelf)
        assertEquals(CommodityTrade("a", "food", 120f, 1320f, sale = false, blackMarket = true), world.trades.single())
        sim.step()
        assertEquals(1680f, world.booked.single().net)
        assertEquals(120f, world.trades.last().quantity)
    }

    @Test
    fun `the group waits for docking before judging an empty shelf`() {
        val world = foodRun()
        val visits = ArrayList<String>()
        world.onRefresh = { id ->
            visits += id
            world.quote("a", "food", 10f, 8f, excess = 500, shelf = 90)
        }
        val sim = Simulation(world)
        val fleet = FakeFleet("f1", world, x = 4f).apply { stuck = true }
        val agent = sim.add(fleet)
        sim.step()
        world.quote("a", "food", 10f, 8f, excess = 500, shelf = 0)
        sim.step()
        assertTrue(visits.isEmpty())
        assertEquals(AgentPhase.TO_SOURCE, agent.phase)
        fleet.stuck = false
        sim.step()
        assertEquals(listOf("a"), visits)
        assertEquals(90f, fleet.quantityOf("food"))
    }

    @Test
    fun `an empty shelf on arrival drops just that commodity`() {
        val world = foodAndMetalsRun().apply {
            onRefresh = { quote("a", "food", 10f, 8f, excess = 500, shelf = 0) }
        }
        val sim = Simulation(world)
        val agent = sim.add(FakeFleet("f1", world, x = 0f))
        sim.step()
        assertEquals(mapOf("metals" to 300), agent.leg!!.goods())
        assertEquals(6000f, sim.eventsOf<AgentEvent.Bought>().single().cost)
    }

    @Test
    fun `a smaller lot cannot hide a price spike that wipes out remaining profit`() {
        val world = foodRun().apply {
            onRefresh = { quote("a", "food", 24f, 8f, excess = 500, shelf = 100) }
        }
        val sim = Simulation(world)
        sim.add(FakeFleet("f1", world, x = 0f))
        sim.step()
        assertTrue(world.trades.isEmpty())
        assertEquals(AgentEvent.Replanned("buy price rose above plan"), sim.eventsOf<AgentEvent.Replanned>().single())
    }

    @Test
    fun `groups reserve distinct stock even with separate budgets`() {
        for (coordinated in listOf(true, false)) {
            val world = foodRun().apply {
                settings = settings.copy(coordination = settings.coordination.copy(enabled = coordinated, planningSlotSpacingDays = 0f))
                quote("a", "food", 10f, 8f, excess = 500, shelf = 300)
            }
            val sim = Simulation(world)
            val first = sim.add(FakeFleet("f1", world, x = 3f, cargoCapacity = 180f))
            val second = sim.add(FakeFleet("f2", world, x = 3f))
            val third = sim.add(FakeFleet("f3", world, x = 3f))
            sim.step()
            assertEquals(180, first.leg!!.lots.single().quantity)
            assertEquals(120, second.leg!!.lots.single().quantity)
            assertEquals(IdleReason.MARKET_CLAIMED, third.idleReason)
            sim.step()
            assertEquals(300f, world.trades.sumOf { it.quantity.toDouble() }.toFloat())
            assertEquals(0, sim.coordinator.flowFor("other").reserved("a", "food"))
        }
    }

    @Test
    fun `staged fleet travels to the chosen market, buys, sells and records the trade`() {
        val world = foodRun().apply { market("c", x = 10f) }
        val sim = Simulation(world)
        val fleet = FakeFleet("f1", world, x = 10f)
        val agent = sim.add(fleet, AgentPhase.STAGING, staging = "a")
        val startWallet = world.wallet

        sim.run(4)

        val bought = sim.eventsOf<AgentEvent.Bought>().single()
        assertEquals(AgentEvent.Bought("a", listOf(Goods("food", 500)), 5_000f, firstOfRun = true), bought)
        val sold = sim.eventsOf<AgentEvent.Sold>().single()
        assertEquals("b", sold.marketId)
        assertEquals(12_500f, sold.revenue)
        assertEquals(7_500f, sold.profit)
        assertEquals(startWallet, world.wallet)
        assertEquals(listOf(FakeWorld.Booking("f1", "sale", 7_500f)), world.booked)
        assertEquals(1, agent.tradesCompleted)
        assertEquals("A", agent.tradeHistory.single().sourceName)
        assertEquals(listOf(false, false), world.trades.map { it.blackMarket })
        assertEquals(listOf(false, true), world.trades.map { it.sale })
        assertEquals(0f, fleet.quantityOf("food"))
    }

    /** [foodRun] plus metals: A sells 300 at 20, B pays 45 for them. */
    private fun foodAndMetalsRun(world: FakeWorld = FakeWorld()): FakeWorld = foodRun(world).apply {
        quote("a", "metals", buy = 20f, sell = 18f, excess = 300)
        quote("b", "metals", buy = 50f, sell = 45f, deficit = 300)
    }

    @Test
    fun `a mixed cargo records each side at its own venue`() {
        val world = foodAndMetalsRun().apply {
            quote("a", "food", 10f, 8f, excess = 500, blackMarket = true)
            quote("b", "metals", 50f, 45f, deficit = 300, blackMarket = true)
        }
        val sim = Simulation(world)
        sim.blackMarkets += "f1"
        val agent = sim.add(FakeFleet("f1", world, x = 0f))
        sim.run(2)

        assertEquals(
            setOf(
                CommodityTrade("a", "food", 500f, 5000f, sale = false, blackMarket = true),
                CommodityTrade("a", "metals", 300f, 6000f, sale = false, blackMarket = false),
                CommodityTrade("b", "food", 500f, 12500f, sale = true, blackMarket = false),
                CommodityTrade("b", "metals", 300f, 13500f, sale = true, blackMarket = true),
            ),
            world.trades.toSet(),
        )
        assertEquals(4, world.trades.size)
        assertEquals(13500.0, agent.blackMarketSales)
        assertEquals(13500f, world.booked.single().blackMarketSales)
        assertEquals(13500f, TradeSummary.of(listOf(agent), 0L, world).blackMarketSales)
        assertEquals("food", agent.tradeHistory.single { it.blackMarketBuy }.commodityId)
        assertEquals("metals", agent.tradeHistory.single { it.blackMarketSale }.commodityId)
        assertEquals("food", sim.eventsOf<AgentEvent.Bought>().single().goods.single { it.blackMarket }.commodityId)
        assertEquals("metals", sim.eventsOf<AgentEvent.Sold>().single().goods.single { it.blackMarket }.commodityId)
    }

    @Test
    fun `disabling black markets after loading honors the sale but closes the next route`() {
        val world = foodRun().apply { quote("b", "food", 30f, 25f, deficit = 500, blackMarket = true) }
        val sim = Simulation(world)
        sim.blackMarkets += "f1"
        val agent = sim.add(FakeFleet("f1", world, x = 0f))
        sim.step()
        sim.blackMarkets.clear()
        sim.step()
        sim.step(days = 4f)
        assertEquals(AgentPhase.IDLE, agent.phase)
        assertTrue(world.trades.single { it.sale }.blackMarket)
    }

    @Test
    fun `a price drop after disabling black markets does not divert cargo to a worse buyer`() {
        val world = foodRun().apply { quote("b", "food", 30f, 25f, deficit = 500, blackMarket = true) }
        val sim = Simulation(world)
        sim.blackMarkets += "f1"
        sim.add(FakeFleet("f1", world, x = 0f))
        sim.step()

        sim.blackMarkets.clear()
        world.quote("b", "food", 30f, 8f, deficit = 500, blackMarket = true)
        sim.step()

        assertEquals("b", world.trades.single { it.sale }.marketId)
        assertTrue(sim.eventsOf<AgentEvent.Rerouted>().isEmpty())
    }

    @Test
    fun `an unbought lot loses access even when the source has excess and the destination has a shortage`() {
        val world = foodRun().apply { quote("b", "food", 30f, 25f, deficit = 500, blackMarket = true) }
        val sim = Simulation(world)
        sim.blackMarkets += "f1"
        val agent = sim.add(FakeFleet("f1", world, x = 4f))
        sim.step()
        assertEquals(AgentPhase.TO_SOURCE, agent.phase)
        sim.blackMarkets.clear()
        sim.step()
        assertTrue(world.trades.isEmpty())
        assertEquals(AgentPhase.EVALUATING, agent.phase)
    }

    private fun AgentEvent.Bought.units() = goods.associate { it.commodityId to it.quantity }

    @Test
    fun `a mixed leg buys and sells all its commodities in one stop each and books one sale`() {
        val world = foodAndMetalsRun()
        val sim = Simulation(world)
        val fleet = FakeFleet("f1", world, x = 0f)
        val agent = sim.add(fleet)

        sim.run(2) // buy at a, sell at b

        val bought = sim.eventsOf<AgentEvent.Bought>().single()
        assertEquals(mapOf("food" to 500, "metals" to 300), bought.units())
        assertEquals(11_000f, bought.cost)
        val sold = sim.eventsOf<AgentEvent.Sold>().single()
        assertEquals(26_000f, sold.revenue) // 500 x 25 + 300 x 45
        assertEquals(15_000f, sold.profit)
        assertEquals(listOf(FakeWorld.Booking("f1", "sale", 15_000f)), world.booked)
        assertEquals(mapOf("food" to 7_500f, "metals" to 7_500f), agent.tradeHistory.associate { it.commodityId to it.profit })
        assertTrue(fleet.cargo.isEmpty())
    }

    @Test
    fun `a commodity whose price rose too far is left behind and the rest of the leg is bought`() {
        val world = foodAndMetalsRun().apply { market("c", x = 4f) }
        val sim = Simulation(world)
        sim.add(FakeFleet("f1", world, x = 4f))

        sim.step()
        // Fleet arrives at "a" (4 days left to "b"); margin guard needs 2% (0.01 * 4 * 0.5). Metals 44.5 -> 45 is 1.12%.
        world.quote("a", "metals", buy = 44.5f, sell = 18f, excess = 300)
        sim.step()

        assertEquals(mapOf("food" to 500), sim.eventsOf<AgentEvent.Bought>().single().units())
    }

    @Test
    fun `a commodity the destination stopped buying stays aboard and is charged at its price`() {
        val world = foodAndMetalsRun()
        val sim = Simulation(world)
        val fleet = FakeFleet("f1", world, x = 0f)
        sim.add(fleet)

        sim.step() // buys 500 food for 5,000 and 300 metals for 6,000
        world.quote("b", "metals", buy = 50f, sell = 0f)
        sim.step()

        assertEquals(mapOf("food" to 500), sim.eventsOf<AgentEvent.Sold>().single().goods.associate { it.commodityId to it.quantity })
        assertEquals(
            listOf(FakeWorld.Booking("f1", "sale", 7_500f), FakeWorld.Booking("f1", "unsold", -6_000f)),
            world.booked,
        )
        assertEquals(300f, fleet.quantityOf("metals"))
    }

    @Test
    fun `only the first purchase of a run is marked as first`() {
        val world = foodRun()
        val sim = Simulation(world)
        sim.add(FakeFleet("f1", world, x = 0f))

        sim.run(2) // buy, sell
        sim.step(days = 3.5f) // the game's prices have caught up with the first trade: plan the way back
        sim.step() // buy again

        assertEquals(listOf(true, false), sim.eventsOf<AgentEvent.Bought>().map { it.firstOfRun })
    }

    @Test
    fun `a fleet far behind schedule is reported as overdue`() {
        val world = foodRun()
        val sim = Simulation(world)
        val agent = sim.add(FakeFleet("f1", world, x = 4f).apply { stuck = true })

        sim.step() // plans a 12-day leg: 8 days to "a", 4 more to "b"
        sim.step(days = 33f)
        assertFalse(agent.isOverdue(world))
        sim.step(days = 2f) // 35 days on a 12-day leg: past 2 x 12 + 10

        assertTrue(agent.isOverdue(world))
        assertEquals(listOf("f1"), TradeSummary.of(sim.agents.values.map { it.first }, since = 0L, clock = world).overdueFleetIds)
    }

    @Test
    fun `fleets trade on price differences in a stable sector`() {
        val world = FakeWorld().apply {
            market("a", x = 0f)
            market("b", x = 2f)
            quote("a", "food", buy = 10f, sell = 8f, supplied = true)
            quote("b", "food", buy = 30f, sell = 25f, demanded = true)
        }
        val sim = Simulation(world)
        sim.add(FakeFleet("f1", world, x = 0f))

        sim.run(2)

        assertEquals(1_000, sim.eventsOf<AgentEvent.Bought>().single().goods.single().quantity) // fills the holds
        assertEquals(15_000f, sim.eventsOf<AgentEvent.Sold>().single().profit)
    }

    @Test
    fun `a market just traded reflects live trade impact without double-shifting and reopens once prices reset`() {
        var impactBuy = 0
        var impactSell = 0
        val world = FakeWorld().apply {
            market("a", x = 0f)
            market("b", x = 2f)
            quote("a", "food", buy = 10f, sell = 8f, supplied = true)
            quote("b", "food", buy = 30f, sell = 25f, demanded = true)
            // Live curve that immediately reflects completed trades (like vanilla combinedTradeModQuantity / LTV).
            priceModel = object : theinvisiblehand.core.trade.PriceModel {
                private fun rawBuy(q: Int) = 10f * q + 0.01f * q * q
                private fun rawSell(q: Int) = 25f * q - 0.01f * q * q
                override fun buyTotal(marketId: String, commodityId: String, quantity: Int) =
                    rawBuy(impactBuy + quantity) - rawBuy(impactBuy)
                override fun sellTotal(marketId: String, commodityId: String, quantity: Int) =
                    (rawSell(impactSell + quantity) - rawSell(impactSell)).coerceAtLeast(0f)
            }
        }
        val sim = Simulation(world)
        // First fleet buys 200 units (cap by hold), leaving 175 profitable units on the remaining live curve.
        val first = sim.add(FakeFleet("f1", world, x = 0f, cargoCapacity = 200f))
        sim.step()
        impactBuy += 200
        sim.step() // sells at "b"
        impactSell += 200

        // Second fleet sees the live post-200 prices and buys the remaining 175 units rather than being double-charged.
        val second = sim.add(FakeFleet("f2", world, x = 0f))
        sim.step()
        assertEquals(175, second.leg!!.lots.single().quantity)
        impactBuy += 175
        sim.step()
        impactSell += 175

        // Now all 375 profitable units are exhausted on the live curve until the economy refreshes.
        sim.step()
        assertEquals(AgentPhase.IDLE, first.phase)

        impactBuy = 0
        impactSell = 0
        sim.step(days = 3f)
        sim.step()
        assertTrue(sim.eventsOf<AgentEvent.Bought>("f1").size >= 2)
    }

    @Test
    fun `imbalances-only mode ignores plain price differences`() {
        val world = FakeWorld().apply {
            market("a", x = 0f)
            market("b", x = 2f)
            quote("a", "food", buy = 10f, sell = 8f, supplied = true)
            quote("b", "food", buy = 30f, sell = 25f, demanded = true)
            settings = settings.copy(search = settings.search.copy(imbalancesOnly = true))
        }
        val sim = Simulation(world)
        val agent = sim.add(FakeFleet("f1", world, x = 0f))

        sim.step()

        assertEquals(IdleReason.NO_ROUTE, agent.idleReason)
    }

    @Test
    fun `a price trade is dropped when the source stops selling`() {
        val world = FakeWorld().apply {
            market("a", x = 0f)
            market("b", x = 2f)
            market("c", x = 4f)
            quote("a", "food", buy = 10f, sell = 8f, supplied = true)
            quote("b", "food", buy = 30f, sell = 25f, demanded = true)
        }
        val sim = Simulation(world)
        val agent = sim.add(FakeFleet("f1", world, x = 4f))

        sim.step()
        assertEquals(AgentPhase.TO_SOURCE, agent.phase)
        world.quote("a", "food", buy = 10f, sell = 8f, supplied = false)
        sim.step()

        assertEquals(AgentEvent.Replanned("goods no longer offered or wanted"), sim.eventsOf<AgentEvent.Replanned>().single())
    }

    @Test
    fun `offload records only the goods the fleet may sell and credits their proceeds once`() {
        for (allowed in listOf(false, true)) {
            val world = foodRun().apply { quote("a", "metals", 20f, 18f, blackMarket = true) }
            val sim = Simulation(world)
            if (allowed) sim.blackMarkets += "f1"
            val fleet = FakeFleet("f1", world, x = 0f).apply {
                looseCargo["food"] = 50f
                looseCargo["metals"] = 10f
            }
            val agent = sim.add(fleet, AgentPhase.OFFLOADING)

            sim.step()

            val black = if (allowed) 180f else 0f
            val ids = if (allowed) listOf("metals") else emptyList()
            assertEquals(AgentEvent.Offloaded("a", 400f + black, ids), sim.eventsOf<AgentEvent.Offloaded>().single())
            assertEquals(listOf(FakeWorld.Booking("f1", "offload", 400f + black, black)), world.booked)
            assertEquals(black.toDouble(), agent.blackMarketSales)
            assertEquals(setOf("food") + ids, world.trades.map { it.commodityId }.toSet())
            assertEquals(ids, world.trades.filter { it.blackMarket }.map { it.commodityId })
            assertTrue(fleet.looseCargo.isEmpty())
        }
    }

    @Test
    fun `cargo bought on account counts against the credits fleets plan with until it sells`() {
        val world = foodRun()
        val sim = Simulation(world)
        sim.add(FakeFleet("f1", world, x = 0f))

        sim.step() // buys 500 food for 5,000
        assertEquals(world.wallet - 5_000f, sim.coordinator.credits())
        sim.step() // sells it for 12,500
        assertEquals(world.wallet + 7_500f, sim.coordinator.credits())
    }

    @Test
    fun `stopping with cargo aboard charges the cargo at its price`() {
        val world = foodRun()
        val sim = Simulation(world)
        val agent = sim.add(FakeFleet("f1", world, x = 0f))
        sim.step()

        agent.stop(world)

        assertEquals(listOf(FakeWorld.Booking("f1", "unsold", -5_000f)), world.booked)
        assertEquals(0f, agent.unsettledCost)
    }

    @Test
    fun `cargo missing from the hold is charged at its price`() {
        val world = foodRun()
        val sim = Simulation(world)
        val fleet = FakeFleet("f1", world, x = 0f)
        sim.add(fleet)
        sim.step()

        fleet.removeCargo("food", 500f)
        sim.step()

        assertEquals(AgentEvent.CargoLost(listOf(Goods("food", 500)), 5_000f, booked = true), sim.eventsOf<AgentEvent.CargoLost>().single())
        assertEquals(listOf(FakeWorld.Booking("f1", "unsold", -5_000f)), world.booked)
    }

    @Test
    fun `goods missing on arrival are charged as lost, apart from the sale of what is left`() {
        val world = foodAndMetalsRun()
        val sim = Simulation(world)
        val fleet = FakeFleet("f1", world, x = 0f)
        sim.add(fleet)
        sim.step() // buys 500 food for 5,000 and 300 metals for 6,000

        fleet.removeCargo("food", 300f)
        fleet.removeCargo("metals", 300f)
        sim.step()

        val lost = sim.eventsOf<AgentEvent.CargoLost>().single()
        assertEquals(mapOf("food" to 300, "metals" to 300), lost.goods.associate { it.commodityId to it.quantity })
        assertEquals(9_000f, lost.cost)
        val sold = sim.eventsOf<AgentEvent.Sold>().single()
        assertEquals(listOf(Goods("food", 200)), sold.goods)
        assertEquals(3_000f, sold.profit) // 200 food sold for 5,000, bought for 2,000
        assertEquals(listOf(FakeWorld.Booking("f1", "sale", 3_000f), FakeWorld.Booking("f1", "unsold", -9_000f)), world.booked)
    }

    @Test
    fun `a purchase the hold no longer has room for is planned again instead of bought`() {
        val world = foodRun().apply { market("c", x = 4f) }
        val sim = Simulation(world)
        val fleet = FakeFleet("f1", world, x = 4f)
        sim.add(fleet)

        sim.step() // plans 500 food from a to b and sets off for a
        fleet.cargoCapacity = 300f
        sim.run(2) // finds the hold too small at a, then plans what fits

        assertEquals(AgentEvent.Replanned("less room in the hold than planned"), sim.eventsOf<AgentEvent.Replanned>().single())
        assertEquals(listOf(Goods("food", 300)), sim.eventsOf<AgentEvent.Bought>().single().goods)
    }

    @Test
    fun `cargo paid for when it was bought sells straight into the player's credits`() {
        val world = foodRun()
        val sim = Simulation(world)
        val fleet = FakeFleet("f1", world, x = 0f).apply { addCargo("food", 500f) }
        sim.add(fleet, legacyFoodLeg())
        val startWallet = world.wallet

        sim.run(2) // travels to b, sells

        assertEquals(startWallet + 12_500f, world.wallet)
        assertEquals(emptyList<FakeWorld.Booking>(), world.booked)
        assertFalse(sim.eventsOf<AgentEvent.Sold>().single().booked)
    }

    @Test
    fun `stopping with cargo paid for when it was bought charges nothing`() {
        val world = foodRun()
        val agent = legacyFoodLeg()

        agent.stop(world)

        assertEquals(emptyList<FakeWorld.Booking>(), world.booked)
    }

    /** An agent carrying 500 food from a to b, bought for 5,000 under v1, which paid at purchase. */
    private fun legacyFoodLeg() = AutoTradeAgent("f1", AgentPhase.TO_DEST, startedAt = 0L).apply {
        restoreFromLegacy(PlannedLeg("a", "b", listOf(PlannedLot("food", 500, 5_000f)), 12_500f, 7_500f, 4f), 5_000f, 0.0, 0, emptyList())
    }

    @Test
    fun `price spike before purchase abandons the plan`() {
        val world = foodRun().apply { market("c", x = 4f) }
        val sim = Simulation(world)
        val agent = sim.add(FakeFleet("f1", world, x = 4f))

        sim.step()
        assertEquals(AgentPhase.TO_SOURCE, agent.phase)
        world.quote("a", "food", buy = 26f, sell = 8f, excess = 500)
        sim.step()

        assertEquals(AgentEvent.Replanned("buy price rose above plan"), sim.eventsOf<AgentEvent.Replanned>().single())
        assertTrue(sim.eventsOf<AgentEvent.Bought>().isEmpty())
    }

    @Test
    fun `buy price spiking 35 percent still executes when remaining profit clears the guard`() {
        val world = FakeWorld().apply {
            market("a", x = 0f)
            market("b", x = 2f)
            market("c", x = 4f)
            quote("a", "food", buy = 10f, sell = 8f, excess = 500)
            quote("b", "food", buy = 40f, sell = 35f, deficit = 500)
        }
        val sim = Simulation(world)
        val agent = sim.add(FakeFleet("f1", world, x = 4f))

        sim.step()
        assertEquals(AgentPhase.TO_SOURCE, agent.phase)
        world.quote("a", "food", buy = 13.5f, sell = 8f, excess = 500)
        sim.step()

        assertEquals(AgentPhase.TO_DEST, agent.phase)
        assertEquals(6_750f, sim.eventsOf<AgentEvent.Bought>().single().cost)
    }

    @Test
    fun `small buy price increase that turns a thin trade unprofitable aborts the plan`() {
        val world = FakeWorld().apply {
            market("a", x = 0f)
            market("b", x = 2f)
            market("c", x = 4f)
            // Margin 100 -> 115 clears minMarginPerDay over 12 days (15% > 12%); a 10% spike to 110 drops it to 4.5% (< 6%).
            quote("a", "food", buy = 100f, sell = 90f, excess = 200)
            quote("b", "food", buy = 130f, sell = 115f, deficit = 200)
        }
        val sim = Simulation(world)
        val fleet = FakeFleet("f1", world, x = 4f).apply { stuck = true }
        val agent = sim.add(fleet)

        sim.step()
        assertEquals(AgentPhase.TO_SOURCE, agent.phase)
        world.quote("a", "food", buy = 110f, sell = 90f, excess = 200)
        sim.step()

        assertEquals(AgentEvent.Replanned("buy price rose above plan"), sim.eventsOf<AgentEvent.Replanned>().single())
        assertTrue(sim.eventsOf<AgentEvent.Bought>().isEmpty())
    }

    @Test
    fun `opportunistic diversion redirects cargo when a nearby buyer beats a weakened profitable destination`() {
        val world = FakeWorld().apply {
            market("a", x = 0f)
            market("b", x = 10f)
            quote("a", "food", buy = 10f, sell = 8f, excess = 500)
            quote("b", "food", buy = 30f, sell = 25f, deficit = 500)
        }
        val sim = Simulation(world)
        val fleet = FakeFleet("f1", world, x = 0f)
        val agent = sim.add(fleet)

        sim.step() // buys 500 food at "a" for 5,000, heads toward "b"
        fleet.destination = null
        // Still profitable at "b" (10.5 -> 5,250, no 10% loss), but "alt" nearby pays 20 (10,000) and crosses both hysteresis gates.
        world.quote("b", "food", buy = 30f, sell = 10.5f, deficit = 500)
        world.market("alt", x = 2f)
        world.quote("alt", "food", buy = 30f, sell = 20f, deficit = 500)
        sim.step()

        assertEquals("alt", agent.leg?.destId)
        assertEquals(AgentEvent.Rerouted("b", "alt", "better market found"), sim.eventsOf<AgentEvent.Rerouted>().single())
        assertEquals(5_000f - 100f, agent.leg!!.expectedNetProfit, 0.01f)
    }

    @Test
    fun `opportunistic diversion hysteresis blocks a marginally better market`() {
        val world = FakeWorld().apply {
            market("a", x = 0f)
            market("b", x = 4f)
            quote("a", "food", buy = 10f, sell = 8f, excess = 500)
            quote("b", "food", buy = 30f, sell = 25f, deficit = 500)
        }
        val sim = Simulation(world)
        val fleet = FakeFleet("f1", world, x = 0f)
        val agent = sim.add(fleet)

        sim.step() // buys 500 food at "a" for 5,000, heads to "b" (12,500)
        fleet.destination = null
        world.market("alt", x = 4f)
        // Only 3% more revenue than "b", same distance -> blocked by both 10% gain and 25% rate hysteresis.
        world.quote("alt", "food", buy = 30f, sell = 25.75f, deficit = 500)
        sim.step()

        assertEquals("b", agent.leg?.destId)
        assertTrue(sim.eventsOf<AgentEvent.Rerouted>().isEmpty())
    }

    @Test
    fun `opportunistic diversion does not turn around when almost at destination`() {
        val world = FakeWorld().apply {
            market("a", x = 0f)
            market("b", x = 2f)
            quote("a", "food", buy = 10f, sell = 8f, excess = 500)
            quote("b", "food", buy = 30f, sell = 25f, deficit = 500)
        }
        val sim = Simulation(world)
        val fleet = FakeFleet("f1", world, x = 0f)
        val agent = sim.add(fleet)

        sim.step() // buys 500 food at "a" for 5,000, heads to "b"
        fleet.x = 1.8f // 0.2 ly = 0.4 days from "b" (< 0.5 day cutoff)
        fleet.destination = null
        world.quote("b", "food", buy = 30f, sell = 10.5f, deficit = 500)
        world.market("alt", x = 0.5f)
        world.quote("alt", "food", buy = 50f, sell = 40f, deficit = 500)
        sim.step()

        assertEquals("b", agent.leg?.destId)
        assertTrue(sim.eventsOf<AgentEvent.Rerouted>().isEmpty())
    }

    @Test
    fun `cargo is rerouted, not dropped, when the destination closes`() {
        val world = foodRun().apply {
            market("d", x = 3f)
            quote("d", "food", buy = 30f, sell = 20f, deficit = 100)
        }
        val sim = Simulation(world)
        val fleet = FakeFleet("f1", world, x = 0f)
        val agent = sim.add(fleet)

        sim.step()
        assertEquals(AgentPhase.TO_DEST, agent.phase)
        world.markets.getValue("b").accessible = false
        sim.step()

        assertEquals("d", agent.leg?.destId)
        assertEquals("d", fleet.destination)
        sim.step()
        val sold = sim.eventsOf<AgentEvent.Sold>().single()
        assertEquals("d", sold.marketId)
        assertEquals(500 * 20f - 5_000f, sold.profit)
    }

    @Test
    fun `when every sale loses money the fleet picks the smallest loss, not the farthest market`() {
        val world = foodRun().apply {
            market("near", x = 1f)
            market("far", x = 50f)
            quote("near", "food", buy = 30f, sell = 4.5f, deficit = 1)
            quote("far", "food", buy = 30f, sell = 5f, deficit = 1)
        }
        val sim = Simulation(world)
        val fleet = FakeFleet("f1", world, x = 0f)
        val agent = sim.add(fleet)

        sim.step() // buys 500 food at "a" for 5_000, heads for "b"
        world.quote("a", "food", buy = 10f, sell = 1f, excess = 500)
        world.quote("b", "food", buy = 30f, sell = 4f, deficit = 500) // the sale would now lose 60 percent
        fleet.destination = null // still at "a" when it notices
        sim.step()

        // near: 2_250 revenue - 250 travel = -3_000; far: 2_500 - 12_500 = -15_000; b: 2_000 - 500 = -3_500
        assertEquals("near", agent.leg?.destId)
    }

    @Test
    fun `a detour that barely beats the current destination is not taken`() {
        val world = foodRun().apply {
            market("near", x = 1f)
            quote("near", "food", buy = 30f, sell = 3.9f, deficit = 1)
        }
        val sim = Simulation(world)
        val fleet = FakeFleet("f1", world, x = 0f)
        val agent = sim.add(fleet)

        sim.step()
        world.quote("a", "food", buy = 10f, sell = 1f, excess = 500)
        world.quote("b", "food", buy = 30f, sell = 4f, deficit = 500)
        fleet.destination = null
        sim.step()

        // near: 1_950 - 5_000 - 250 = -3_300; b: 2_000 - 5_000 - 500 = -3_500; 200 gain, under 5 percent of 5_000
        assertEquals("b", agent.leg?.destId)
    }

    @Test
    fun `minimum profit setting is applied`() {
        val world = foodRun()
        world.settings = TIHSettings.DEFAULTS.let { it.copy(search = it.search.copy(minProfitPerDay = 5_000f)) }
        val sim = Simulation(world)
        val agent = sim.add(FakeFleet("f1", world, x = 0f))

        sim.step()

        assertEquals(AgentPhase.IDLE, agent.phase)
        assertEquals(IdleReason.NO_ROUTE, agent.idleReason)
        assertEquals(AgentEvent.Idle(IdleReason.NO_ROUTE), sim.eventsOf<AgentEvent.Idle>().single())
    }

    @Test
    fun `fleet idling with no route relocates to the busiest region`() {
        val world = FakeWorld().apply {
            market("outpost", system = "far", x = 100f)
            market("f", x = 0f)
            market("g", x = 1f)
            market("h", x = 2f)
        }
        val sim = Simulation(world)
        val fleet = FakeFleet("f1", world, x = 100f)
        val agent = sim.add(fleet)

        sim.run(4)
        assertEquals(AgentPhase.IDLE, agent.phase)
        assertTrue(sim.eventsOf<AgentEvent.Relocating>().isEmpty())

        sim.run(20)

        assertEquals(AgentEvent.Relocating("h"), sim.eventsOf<AgentEvent.Relocating>().first())
    }

    @Test
    fun `fleet idling with an idle market waits there instead of relocating`() {
        val world = FakeWorld().apply {
            market("outpost", system = "far", x = 100f)
            market("f", x = 0f)
            market("g", x = 1f)
            market("h", x = 2f)
        }
        val sim = Simulation(world)
        val fleet = FakeFleet("f1", world, x = 100f).apply { idleMarket = "f" }
        val agent = sim.add(fleet)

        sim.run(24)

        assertEquals(AgentPhase.IDLE, agent.phase)
        assertTrue(sim.eventsOf<AgentEvent.Relocating>().isEmpty())
        assertEquals("f", fleet.heldAt)
    }

    @Test
    fun `a fleet announces going idle once, and again only after it has traded`() {
        val world = FakeWorld().apply {
            market("a", x = 0f)
            market("b", x = 2f)
        }
        world.settings = TIHSettings.DEFAULTS.let { it.copy(idle = it.idle.copy(relocationEnabled = false)) }
        val sim = Simulation(world)
        sim.add(FakeFleet("f1", world, x = 0f))

        sim.run(30)
        assertEquals(1, sim.eventsOf<AgentEvent.Idle>().size)

        foodRun(world)
        sim.run(4)
        world.markets.values.forEach { it.quotes.clear() }
        sim.run(30)

        assertEquals(1, sim.eventsOf<AgentEvent.Sold>().size)
        assertEquals(2, sim.eventsOf<AgentEvent.Idle>().size)
    }

    @Test
    fun `waiting fleets split a tight budget so both can trade`() {
        val world = foodRun().apply { wallet = 3_000f }
        val sim = Simulation(world)
        val first = sim.add(FakeFleet("f1", world, x = 4f))
        val second = sim.add(FakeFleet("f2", world, x = 0f))

        sim.run(2)

        assertEquals(AgentPhase.TO_DEST, first.phase)
        assertEquals(AgentPhase.TO_DEST, second.phase)
        assertEquals(150, first.leg!!.lots.single().quantity)
        assertEquals(150, second.leg!!.lots.single().quantity)
    }

    @Test
    fun `soft budget share falls back to the full pool when a split cannot meet minimum profit`() {
        val world = foodRun().apply {
            wallet = 2_000f
            // 100 units (half pool) over 4 days earns (1500 - 100)/4 = 350/day < 400; 200 units earns 725/day.
            settings = settings.copy(
                search = settings.search.copy(minProfitPerDay = 400f),
                coordination = settings.coordination.copy(planningSlotSpacingDays = 0f),
            )
        }
        val sim = Simulation(world)
        val first = sim.add(FakeFleet("f1", world, x = 0f))
        val second = sim.add(FakeFleet("f2", world, x = 0f))

        sim.step()

        assertEquals(AgentPhase.TO_DEST, first.phase)
        assertEquals(200, first.leg!!.lots.single().quantity)
        assertEquals(AgentPhase.IDLE, second.phase)
        assertEquals(IdleReason.BUDGET_CLAIMED, second.idleReason)
    }

    @Test
    fun `shadow price rejection drops shadow price before widening the soft budget share`() {
        val world = FakeWorld().apply {
            wallet = 100_000f
            market("a", x = 0f)
            market("b", x = 2f)
            // 4-day trip, 100 -> 107: 150 units (15,000 share) nets 950 (~1.58%/day < 1.8%/day shadow price).
            quote("a", "food", buy = 100f, sell = 90f, excess = 2_000)
            quote("b", "food", buy = 120f, sell = 107f, deficit = 2_000)
            settings = settings.copy(coordination = settings.coordination.copy(planningSlotSpacingDays = 0f))
        }
        val sim = Simulation(world)
        // Holder ties up 70,000 (70% utilization -> 1.8%/day shadow price), leaving 30,000 for two waiting fleets.
        val holderFleet = FakeFleet("holder", world, x = 0f, cargoCapacity = 700f)
        sim.add(holderFleet)
        sim.step()
        holderFleet.stuck = true

        val first = sim.add(FakeFleet("f1", world, x = 0f, cargoCapacity = 500f))
        val second = sim.add(FakeFleet("f2", world, x = 0f, cargoCapacity = 500f))
        sim.step()

        assertEquals(AgentPhase.TO_DEST, first.phase)
        assertEquals(AgentPhase.TO_DEST, second.phase)
        assertEquals(150, first.leg!!.lots.single().quantity)
        assertEquals(150, second.leg!!.lots.single().quantity)
    }

    @Test
    fun `shadow price falls back when no route clears the capital charge`() {
        val world = FakeWorld().apply {
            wallet = 100_000f
            market("a", x = 0f)
            market("b", x = 2f)
            // 4-day trip with ~1.5%/day return: passes minMarginPerDay (1%/day) but sits below full shadow price (3%/day).
            quote("a", "food", buy = 100f, sell = 90f, excess = 1_000)
            quote("b", "food", buy = 120f, sell = 107f, deficit = 1_000)
        }
        val sim = Simulation(world)
        // First fleet ties up 90% of the budget (90,000), raising the shadow price near its 3%/day cap.
        sim.add(FakeFleet("f1", world, x = 0f, cargoCapacity = 900f))
        sim.step()

        val second = sim.add(FakeFleet("f2", world, x = 0f, cargoCapacity = 100f))
        sim.step()

        assertEquals(AgentPhase.TO_DEST, second.phase)
        assertEquals(100, second.leg!!.lots.single().quantity)
    }

    @Test
    fun `second fleet distinguishes budget contention from market contention`() {
        val world = foodRun().apply { wallet = 3_000f }
        val sim = Simulation(world)
        // First fleet plans alone and spends the whole 3,000 budget on 300 of 500 food.
        val first = sim.add(FakeFleet("f1", world, x = 4f))
        sim.step()
        val second = sim.add(FakeFleet("f2", world, x = 0f))
        sim.step()

        assertEquals(AgentPhase.TO_DEST, first.phase)
        assertEquals(AgentPhase.IDLE, second.phase)
        assertEquals(IdleReason.BUDGET_CLAIMED, second.idleReason)

        // When the first fleet takes both the budget and all remaining market flow, both constraints block.
        val tight = foodRun().apply {
            wallet = 3_000f
            quote("a", "food", buy = 10f, sell = 8f, excess = 300, shelf = 300)
            quote("b", "food", buy = 30f, sell = 25f, deficit = 300)
        }
        val tightSim = Simulation(tight)
        tightSim.add(FakeFleet("f1", tight, x = 4f))
        tightSim.step()
        val blocked = tightSim.add(FakeFleet("f2", tight, x = 0f))
        tightSim.step()
        assertEquals(IdleReason.CLAIMED_BY_OTHERS, blocked.idleReason)
    }

    @Test
    fun `only the current leg is claimed and a queued hop yields when another fleet claims its stock`() {
        val world = foodRun().apply {
            market("c", x = 4f)
            quote("b", "metals", buy = 20f, sell = 15f, excess = 300, shelf = 300)
            quote("c", "metals", buy = 60f, sell = 50f, deficit = 300)
            settings = settings.copy(coordination = settings.coordination.copy(planningSlotSpacingDays = 0f))
        }
        val sim = Simulation(world)
        val firstFleet = FakeFleet("f1", world, x = 0f)
        val first = sim.add(firstFleet)

        sim.step() // f1 plans food a->b with metals b->c queued, buys food at "a"
        val flowBeforeSecond = sim.coordinator.flowFor("f2")
        assertEquals("b", first.leg?.destId)
        assertEquals(500, flowBeforeSecond.deficitUsed("b", "food"))
        assertEquals(0, flowBeforeSecond.excessUsed("b", "metals"))
        assertEquals(0, flowBeforeSecond.reserved("b", "metals"))
        assertEquals(0, flowBeforeSecond.deficitUsed("c", "metals"))

        // Second fleet claims all 300 metals b->c and heads toward "b" before f1 arrives.
        val secondFleet = FakeFleet("f2", world, x = 4f).apply { stuck = true }
        val second = sim.add(secondFleet)
        sim.step() // f1 arrives at "b", sells food, checks queued b->c, yields to f2's claim; f2 plans b->c

        assertEquals(AgentPhase.TO_SOURCE, second.phase)
        assertEquals(300, second.leg!!.lots.single().quantity)
        // On the next tick f1 sells food at "b" (if not yet sold) and must not steal f2's reserved metals.
        if (first.phase == AgentPhase.TO_DEST) sim.step()
        assertEquals(300, world.markets.getValue("b").quotes.getValue("metals").shelf)
        assertTrue(first.phase != AgentPhase.TO_DEST || first.leg?.lots?.none { it.commodityId == "metals" } == true)

        // Let f2 reach "b", buy the 300 metals, and sell them at "c" with no empty trip.
        secondFleet.stuck = false
        sim.run(2)
        val metalsSold = sim.eventsOf<AgentEvent.Sold>("f2").single()
        assertEquals("c", metalsSold.marketId)
        assertEquals(listOf(Goods("metals", 300)), metalsSold.goods)
        assertTrue(sim.eventsOf<AgentEvent.Replanned>("f2").isEmpty())
    }

    @Test
    fun `idle diagnosis checks the full first-hop width instead of stopping after two rejected pairs`() {
        val world = FakeWorld().apply {
            wallet = 10_000f
            market("a", x = 0f)
            // Two distant markets with higher opening gross profit per day than "near", but rejected by minMarginPerDay.
            market("far1", x = 50f)
            market("far2", x = 51f)
            market("near", x = 2f)
            quote("a", "food", buy = 100f, sell = 90f, excess = 1_000)
            quote("a", "metals", buy = 10f, sell = 8f, excess = 200)
            quote("far1", "food", buy = 200f, sell = 160f, deficit = 1_000) // 100 days, 60% gross < 100% required
            quote("far2", "food", buy = 200f, sell = 159f, deficit = 1_000)
            quote("near", "metals", buy = 25f, sell = 20f, deficit = 200) // 4 days, nets 1,900
            settings = settings.copy(coordination = settings.coordination.copy(planningSlotSpacingDays = 0f))
        }
        val sim = Simulation(world)
        // First fleet exhausts the 10,000 budget on "near" (only 100 units of metals at 100? Use food to tie up all 10,000).
        world.market("drain", x = 1f)
        world.quote("drain", "food", buy = 160f, sell = 140f, deficit = 100)
        val drainFleet = FakeFleet("f1", world, x = 0f, cargoCapacity = 100f)
        sim.add(drainFleet)
        sim.step() // f1 buys 100 food for 10,000, draining the budget completely
        drainFleet.stuck = true

        val blocked = sim.add(FakeFleet("f2", world, x = 0f))
        sim.step()

        assertEquals(IdleReason.BUDGET_CLAIMED, blocked.idleReason)
    }

    @Test
    fun `legacy cash-paid cargo in transit counts toward unconstrained budget diagnosis`() {
        val world = foodRun().apply {
            wallet = 1_000f
            // 100 units with 1,000 budget earns (1500 - 100)/4 = 350/day < 500; 500 units with 5,000 budget earns 1,850/day.
            settings = settings.copy(
                search = settings.search.copy(minProfitPerDay = 500f),
                coordination = settings.coordination.copy(planningSlotSpacingDays = 0f),
            )
        }
        // Deserialize a pre-v2.1.0 agent carrying cash-paid cargo (costOnAccount missing -> false, cargoCost = 9,000).
        val xstream = com.thoughtworks.xstream.XStream(com.thoughtworks.xstream.io.xml.DomDriver()).apply {
            ignoreUnknownElements()
            com.thoughtworks.xstream.XStream.setupDefaultSecurity(this)
            allowTypesByWildcard(arrayOf("theinvisiblehand.**"))
        }
        val legacy = xstream.fromXML(
            """
            <theinvisiblehand.core.autotrade.AutoTradeAgent>
              <fleetId>legacy</fleetId>
              <phase>TO_DEST</phase>
              <leg>
                <sourceId>x</sourceId>
                <destId>y</destId>
                <commodityId>metals</commodityId>
                <quantity>300</quantity>
                <expectedBuyCost>9000.0</expectedBuyCost>
                <expectedRevenue>15000.0</expectedRevenue>
                <expectedNetProfit>6000.0</expectedNetProfit>
                <estimatedDays>4.0</estimatedDays>
              </leg>
              <queued/>
              <cargoCost>9000.0</cargoCost>
              <idleSince>-1</idleSince>
              <lastPlanned>0</lastPlanned>
              <lastReroute>-1</lastReroute>
              <lastIdleNotice>-1</lastIdleNotice>
              <recentRelocations/>
              <startedAt>0</startedAt>
              <history/>
            </theinvisiblehand.core.autotrade.AutoTradeAgent>
            """.trimIndent(),
        ) as AutoTradeAgent
        val sim = Simulation(world)
        sim.add(FakeFleet("legacy", world, x = 0f).apply { stuck = true }, legacy)
        sim.paused += "legacy" // keep it in transit without ticking on fake markets x/y

        val second = sim.add(FakeFleet("f2", world, x = 0f))
        sim.step()

        assertEquals(10_000f, sim.coordinator.unconstrainedBudget())
        assertEquals(IdleReason.BUDGET_CLAIMED, second.idleReason)
    }

    @Test
    fun `paused fleets away on other orders do not split budget or raise shadow price`() {
        val world = foodRun().apply { wallet = 3_000f }
        val sim = Simulation(world)
        sim.add(FakeFleet("away", world, x = 0f))
        sim.paused += "away"
        val active = sim.add(FakeFleet("active", world, x = 0f))

        assertEquals(3_000f, sim.coordinator.planningBudgetFor("active"))
        assertEquals(0f, sim.coordinator.budgetShadowPrice("active"))

        sim.step()
        assertEquals(300, active.leg!!.lots.single().quantity)
    }

    @Test
    fun `recent trade claims stay in full until the stale-price window expires`() {
        val world = foodRun()
        val sim = Simulation(world)
        sim.add(FakeFleet("f1", world, x = 0f))

        sim.step() // buys 500 food at "a" at t = 0
        assertEquals(500, sim.coordinator.flowFor("f2").excessUsed("a", "food"))

        world.advanceDays(AutoTradeAgent.RECENT_TRADE_DAYS - 0.5f)
        assertEquals(500, sim.coordinator.flowFor("f2").excessUsed("a", "food"))

        world.advanceDays(0.5f)
        assertEquals(0, sim.coordinator.flowFor("f2").excessUsed("a", "food"))
    }

    @Test
    fun `fleet blocked by market claims relocates after waiting while budget-blocked fleet stays put`() {
        fun setup(budgetBlocked: Boolean): Triple<Simulation, FakeFleet, AutoTradeAgent> {
            val world = foodRun().apply {
                settings = settings.copy(
                    coordination = settings.coordination.copy(planningSlotSpacingDays = 0f),
                    idle = settings.idle.copy(relocateAfterDays = 5f, relocationRadiusLy = 10f),
                )
                if (budgetBlocked) wallet = 3_000f
                else {
                    quote("a", "food", buy = 10f, sell = 8f, excess = 300, shelf = 300)
                    quote("b", "food", buy = 30f, sell = 25f, deficit = 300)
                }
                market("far", system = "sys_far", x = 5f, size = 8)
            }
            val sim = Simulation(world)
            val firstFleet = FakeFleet("f1", world, x = 4f)
            sim.add(firstFleet)
            sim.step() // first fleet claims the full budget/market on its own
            val second = sim.add(FakeFleet("f2", world, x = 0f))
            return Triple(sim, firstFleet, second)
        }

        val (marketSim, marketFirst, marketBlocked) = setup(budgetBlocked = false)
        marketSim.step()
        assertEquals(IdleReason.MARKET_CLAIMED, marketBlocked.idleReason)
        marketFirst.stuck = true // keep the first fleet in transit holding the claim
        marketSim.world.advanceDays(5f)
        marketSim.step()
        assertEquals(AgentPhase.RELOCATING, marketBlocked.phase)

        val (budgetSim, budgetFirst, budgetBlocked) = setup(budgetBlocked = true)
        budgetSim.step()
        assertEquals(IdleReason.BUDGET_CLAIMED, budgetBlocked.idleReason)
        budgetFirst.stuck = true // keep the first fleet in transit holding the budget
        budgetSim.world.advanceDays(5f)
        budgetSim.step()
        assertEquals(AgentPhase.IDLE, budgetBlocked.phase)
    }

    @Test
    fun `a fleet winding down sells what it carries and starts no further leg`() {
        val world = foodRun().apply {
            market("c", x = 4f)
            quote("b", "metals", buy = 20f, sell = 15f, excess = 300)
            quote("c", "metals", buy = 60f, sell = 50f, deficit = 300)
        }
        val sim = Simulation(world)
        val fleet = FakeFleet("f1", world, x = 0f)
        val agent = sim.add(fleet)
        sim.step() // plans food a->b with metals b->c queued, buys the food
        assertEquals(AgentPhase.TO_DEST, agent.phase)

        sim.windingDown += "f1"
        sim.run(4)

        assertEquals(1, sim.eventsOf<AgentEvent.Sold>().size)
        assertEquals(1, sim.eventsOf<AgentEvent.Bought>().size)
        assertEquals(AgentPhase.EVALUATING, agent.phase)
        assertNull(agent.leg)
        assertEquals(0f, fleet.quantityOf("metals"))
    }

    @Test
    fun `planning slots are granted one fleet at a time`() {
        val world = foodRun()
        val sim = Simulation(world)
        val first = sim.add(FakeFleet("f1", world, x = 0f))
        val second = sim.add(FakeFleet("f2", world, x = 0f))

        sim.step()

        assertEquals(AgentPhase.TO_DEST, first.phase)
        assertEquals(AgentPhase.EVALUATING, second.phase)
        assertEquals(Activity.WaitingToPlan, (sim.agents.getValue("f2").second).lastActivity)
    }

    @Test
    fun `fuel is traded only within free tank space`() {
        val world = FakeWorld().apply {
            market("a", x = 0f)
            market("b", x = 2f)
            quote("a", "fuel", buy = 10f, sell = 8f, excess = 500)
            quote("b", "fuel", buy = 30f, sell = 25f, deficit = 500)
        }
        val sim = Simulation(world)
        val fleet = FakeFleet("f1", world, x = 0f, fuelCapacity = 120f)
        sim.add(fleet)

        sim.step()

        assertEquals(120, sim.eventsOf<AgentEvent.Bought>().single().goods.single().quantity)
    }

    @Test
    fun `restored v1 trade keeps its cargo cost`() {
        val agent = AutoTradeAgent("f1", AgentPhase.TO_DEST, startedAt = 0L)
        val leg = PlannedLeg("a", "b", listOf(PlannedLot("food", 500, 5_000f)), 12_500f, 7_000f, 4f)

        agent.restoreFromLegacy(leg, 5_100f, legacyProfit = 1_000.0, legacyTrades = 3, legacyHistory = emptyList())

        assertEquals(5_100f, agent.commitment()?.paidCost)
        assertEquals(3, agent.tradesCompleted)
        assertNull(agent.bestTrade)
    }

    @Test
    fun `lastDiagnostics is recorded on planning failure and cleared once a route is found`() {
        val world = foodRun()
        world.settings = TIHSettings.DEFAULTS.let { it.copy(search = it.search.copy(minProfitPerDay = 5_000f)) }
        val sim = Simulation(world)
        val agent = sim.add(FakeFleet("f1", world, x = 0f))

        sim.step()
        assertEquals(AgentPhase.IDLE, agent.phase)
        assertTrue((agent.lastDiagnostics?.pairsChecked ?: 0) > 0)
        assertTrue((agent.lastDiagnostics?.rejections?.get("below_min_profit") ?: 0) > 0)

        world.settings = TIHSettings.DEFAULTS
        world.advanceDays(world.settings.coordination.replanCooldownDays + 1f)
        sim.step()
        assertEquals(AgentPhase.TO_DEST, agent.phase)
        assertNull(agent.lastDiagnostics)
    }

    @Test
    fun `relocating fleet takes an en-route backhaul that clears detour fuel instead of flying empty`() {
        val world = FakeWorld().apply {
            market("outpost", system = "far", x = 100f)
            market("f", system = "core1", x = 0f)
            market("g", system = "core2", x = 1f)
            market("h", system = "core3", x = 2f)
            // Margin 6,000 over ~200 days (tripFuel = 5,000, directFuel = 4,900 -> net = 1,000, ~5/day < minProfitPerDay).
            // Normal planning rejects it, but as a relocation backhaul it beats flying empty by 5,900 credits!
            quote("outpost", "food", buy = 10f, sell = 8f, excess = 100)
            quote("h", "food", buy = 90f, sell = 70f, deficit = 100)
            settings = settings.copy(
                search = settings.search.copy(minProfitPerDay = 200f, minMarginPerDay = 0.005f),
                idle = settings.idle.copy(relocateAfterDays = 10f, relocationRadiusLy = 5f),
            )
        }
        val sim = Simulation(world)
        val fleet = FakeFleet("f1", world, x = 100f)
        val agent = sim.add(fleet)

        sim.step()
        assertEquals(AgentPhase.IDLE, agent.phase)
        assertEquals(IdleReason.NO_ROUTE, agent.idleReason)

        world.advanceDays(10f)
        sim.step()

        assertEquals(AgentPhase.TO_DEST, agent.phase)
        assertEquals("outpost", agent.leg?.sourceId)
        assertEquals("h", agent.leg?.destId)
        assertTrue(sim.eventsOf<AgentEvent.Relocating>().isEmpty())
    }

    @Test
    fun `opportunistic diversion ignores markets without shortage when imbalancesOnly is enabled`() {
        val world = FakeWorld().apply {
            market("a", x = 0f)
            market("b", x = 10f)
            quote("a", "food", buy = 10f, sell = 8f, excess = 500)
            quote("b", "food", buy = 30f, sell = 25f, deficit = 500)
            settings = settings.copy(search = settings.search.copy(imbalancesOnly = true))
        }
        val sim = Simulation(world)
        val fleet = FakeFleet("f1", world, x = 0f)
        val agent = sim.add(fleet)

        sim.step() // buys 500 food at "a", heads toward "b"
        fleet.destination = null
        // Still profitable at "b" with shortage, while "alt" pays much more and is closer but has no shortage.
        world.quote("b", "food", buy = 30f, sell = 12f, deficit = 500)
        world.market("alt", x = 2f)
        world.quote("alt", "food", buy = 30f, sell = 20f, deficit = 0, demanded = true)
        sim.step()

        assertEquals("b", agent.leg?.destId)
        assertTrue(sim.eventsOf<AgentEvent.Rerouted>().isEmpty())
    }

    @Test
    fun `opportunistic diversion skips stale-legal candidates and forced reroute ignores cooldown`() {
        val world = FakeWorld().apply {
            market("a", x = 0f)
            market("b", x = 10f)
            quote("a", "food", buy = 10f, sell = 8f, excess = 500)
            quote("b", "food", buy = 30f, sell = 25f, deficit = 500)
        }
        // Snapshot still reports "stale" as legal even after live quote switches to illegal.
        var staleSnapshot: List<theinvisiblehand.core.trade.MarketView>? = null
        val markets = object : TradeMarkets by world {
            override fun snapshot() = staleSnapshot ?: world.snapshot()
        }
        val fleet = FakeFleet("f1", world, x = 0f)
        val events = ArrayList<AgentEvent>()
        val agent = AutoTradeAgent("f1", AgentPhase.EVALUATING, world.now())
        val coordinator = TradeCoordinator(
            agents = { listOf(agent) },
            clock = world,
            settings = { world.settings },
            ledger = world,
        )
        fun ctx() = AgentContext(world, world.settings, markets, world, coordinator, { _, e -> events += e })

        agent.tick(fleet, ctx()) // buys 500 food at "a", heads to "b"
        fleet.destination = null

        // Prepare cached snapshot while "stale" looks legal, then flip "stale" illegal live.
        world.market("stale", x = 2f)
        world.quote("stale", "food", buy = 30f, sell = 22f, deficit = 500, blackMarket = false)
        staleSnapshot = world.snapshot()
        world.quote("stale", "food", buy = 30f, sell = 22f, deficit = 500, blackMarket = true)
        world.quote("b", "food", buy = 30f, sell = 12f, deficit = 500)
        world.market("legal", x = 3f)
        world.quote("legal", "food", buy = 30f, sell = 20f, deficit = 500, blackMarket = false)
        // Snapshot still only has legal "stale" (and not illegal) while live quote rejects "stale".
        val snapWithBoth = staleSnapshot!!.toMutableList()
        snapWithBoth += world.snapshot().single { it.id == "legal" }
        staleSnapshot = snapWithBoth

        world.advanceDays(0.5f)
        agent.tick(fleet, ctx()) // opportunistic reroute must skip "stale" and pick "legal"
        assertEquals("legal", agent.leg?.destId)
        assertEquals(AgentEvent.Rerouted("b", "legal", "better market found"), events.filterIsInstance<AgentEvent.Rerouted>().single())

        // Within the 2-day cooldown, "legal" turns illegal (currentRevenue == 0f); forced reroute must not be blocked.
        fleet.destination = null
        world.advanceDays(0.5f)
        world.quote("legal", "food", buy = 30f, sell = 20f, deficit = 500, blackMarket = true)
        world.quote("b", "food", buy = 30f, sell = 15f, deficit = 500, blackMarket = false)
        staleSnapshot = null
        agent.tick(fleet, ctx())

        assertEquals("b", agent.leg?.destId)
        assertEquals(2, events.filterIsInstance<AgentEvent.Rerouted>().size)
    }

    @Test
    fun `partial lot drop rebuilds expectedRevenue and persistent drop checks are throttled`() {
        val world = foodAndMetalsRun().apply {
            // Destination far enough that fleet stays in transit across multiple 0.5-day ticks.
            markets.getValue("b").let {
                markets["b"] = FakeWorld.Market("b", it.system, x = 20f, y = 0f, size = it.size).also { m ->
                    m.quotes.putAll(it.quotes)
                }
            }
            quote("a", "food", buy = 10f, sell = 8f, excess = 500, shelf = 500)
            quote("a", "metals", buy = 20f, sell = 18f, excess = 300, shelf = 300)
            quote("b", "food", buy = 30f, sell = 25f, deficit = 500)
            quote("b", "metals", buy = 50f, sell = 45f, deficit = 300)
            // On arrival at "a", food is gone, leaving only metals (expectedRevenue should rebuild to 13,500).
            onRefresh = { quote("a", "food", buy = 10f, sell = 8f, excess = 500, shelf = 0) }
        }
        var snapshotCalls = 0
        val countingMarkets = object : TradeMarkets by world {
            override fun snapshot(): List<theinvisiblehand.core.trade.MarketView> {
                snapshotCalls++
                return world.snapshot()
            }
        }
        val fleet = FakeFleet("f1", world, x = 0f).apply { stuck = true }
        val agent = AutoTradeAgent("f1", AgentPhase.EVALUATING, world.now())
        val coordinator = TradeCoordinator(
            agents = { listOf(agent) },
            clock = world,
            settings = { world.settings },
            ledger = world,
        )
        fun ctx() = AgentContext(world, world.settings, countingMarkets, world, coordinator, { _, _ -> })

        agent.tick(fleet, ctx()) // plans food+metals, buys only metals (300 * 45 = 13,500)
        assertEquals(AgentPhase.TO_DEST, agent.phase)
        assertEquals(13_500f, agent.leg!!.expectedRevenue, 0.01f)
        val baselineScans = snapshotCalls

        // Price drops below 85% of rebuilt 13,500 (to 10,500): triggers one immediate scan, then throttles for 2 days.
        world.quote("b", "metals", buy = 50f, sell = 35f, deficit = 300)
        world.advanceDays(0.5f)
        agent.tick(fleet, ctx())
        assertEquals(baselineScans + 1, snapshotCalls)

        // Next ticks before OPPORTUNITY_CHECK_DAYS (2 days) must not scan again.
        repeat(2) {
            world.advanceDays(0.5f)
            agent.tick(fleet, ctx())
        }
        assertEquals(baselineScans + 1, snapshotCalls)

        // Once 2 full days have passed since the drop check, scanning runs again.
        world.advanceDays(1f)
        agent.tick(fleet, ctx())
        assertEquals(baselineScans + 2, snapshotCalls)
    }

    @Test
    fun `high economy bonuses do not cause plan-abort loop when raw profit per day is below execution floor`() {
        val world = FakeWorld().apply {
            market("a", x = 0f)
            market("b", x = 5f) // 10 days
            // 100 units, buy 10 (cost 1,000), sell 14 (margin 400), zero fuel -> raw 40/day (< 50 execution floor),
            // even though excessBonusMax=1 + deficitBonusMax=1 triples adjusted profit to 120/day (> minProfitPerDay=100).
            quote("a", "food", buy = 10f, sell = 8f, excess = 100, shelf = 100)
            quote("b", "food", buy = 20f, sell = 14f, deficit = 100)
            settings = settings.copy(
                search = settings.search.copy(
                    excessBonusMax = 1f,
                    deficitBonusMax = 1f,
                    minProfitPerDay = 100f,
                    minMarginPerDay = 0.01f,
                ),
            )
        }
        val zeroFuelPrices = object : theinvisiblehand.core.trade.PriceModel {
            override fun buyTotal(marketId: String, commodityId: String, quantity: Int) = 10f * quantity
            override fun sellTotal(marketId: String, commodityId: String, quantity: Int) = 14f * quantity
        }
        val zeroFuelWorld = object : TradeMarkets by world {
            override fun unitCosts() = theinvisiblehand.core.trade.UnitCosts(supplies = 100f, fuel = 0f)
            override fun prices() = zeroFuelPrices
        }
        val fleet = FakeFleet("f1", world, x = 0f)
        val events = ArrayList<AgentEvent>()
        val agent = AutoTradeAgent("f1", AgentPhase.EVALUATING, world.now())
        val coordinator = TradeCoordinator(
            agents = { listOf(agent) },
            clock = world,
            settings = { world.settings },
            ledger = world,
        )
        val ctx = AgentContext(world, world.settings, zeroFuelWorld, world, coordinator, { _, e -> events += e })

        agent.tick(fleet, ctx)
        assertEquals(AgentPhase.IDLE, agent.phase)
        assertEquals(IdleReason.NO_ROUTE, agent.idleReason)
        assertTrue(events.filterIsInstance<AgentEvent.Replanned>().isEmpty())
    }

    @Test
    fun `backhaul aborted when margin falls below remaining detour fuel resumes relocating to original target`() {
        val world = FakeWorld().apply {
            // Fleet starts at (0, 0). Relocation target "h" sits in the core cluster at (20, 0) (direct = 20 ly, fuel = 1,000).
            // Source "s" sits at (10, 10) (~14.14 ly from fleet, ~14.14 ly from "h" -> total ~28.28 ly, fuel ~1,414, detour ~414).
            market("outpost", system = "far", x = 0f, y = 0f)
            market("s", system = "detour", x = 10f, y = 10f)
            market("f", system = "core1", x = 20.5f, y = 0f, size = 4)
            market("g", system = "core2", x = 21f, y = 0f, size = 4)
            market("h", system = "core3", x = 20f, y = 0f, size = 8)
            // Initial margin: 100 * (20 - 10) = 1,000 (> detour 414).
            quote("s", "food", buy = 10f, sell = 8f, excess = 100, shelf = 100)
            quote("h", "food", buy = 30f, sell = 20f, deficit = 100)
            settings = settings.copy(
                search = settings.search.copy(minProfitPerDay = 200f, minMarginPerDay = 0.001f),
                idle = settings.idle.copy(relocateAfterDays = 10f, relocationRadiusLy = 5f),
            )
        }
        val sim = Simulation(world)
        val fleet = FakeFleet("f1", world, x = 0f, y = 0f).apply { stuck = true }
        val agent = sim.add(fleet)

        sim.step()
        assertEquals(AgentPhase.IDLE, agent.phase)
        world.advanceDays(10f)
        sim.step()
        assertEquals(AgentPhase.TO_SOURCE, agent.phase)
        assertEquals("s", agent.leg?.sourceId)
        assertEquals("h", agent.leg?.destId)
        assertEquals("h", agent.backhaulTargetId)

        // Margin drops to 600 (> detour 414, but net = 600 - 1414 = -814 < 0): backhaul keeps going.
        world.quote("h", "food", buy = 30f, sell = 16f, deficit = 100)
        sim.step()
        assertEquals(AgentPhase.TO_SOURCE, agent.phase)
        assertEquals("h", agent.backhaulTargetId)

        // Margin drops to 200 (still > 0, clears relaxed unit margin guard, but < remaining detour fuel ~414).
        world.quote("h", "food", buy = 30f, sell = 12f, deficit = 100)
        sim.step()

        assertEquals(AgentPhase.RELOCATING, agent.phase)
        assertEquals("h", agent.targetMarketId)
        assertNull(agent.leg)
        assertNull(agent.backhaulTargetId)
        assertEquals(AgentEvent.Relocating("h"), sim.eventsOf<AgentEvent.Relocating>().single())
        assertTrue(world.trades.isEmpty())
    }

    @Test
    fun `idle diagnostics deduplicate market pairs, keep only final fallback pass, and clear on NO_MARKETS`() {
        val world = FakeWorld().apply {
            wallet = 10_000f
            market("a", x = 0f)
            market("b", x = 2f)
            // Two commodities on the same single market pair (a -> b), both failing minProfitPerDay across all 3 passes.
            quote("a", "food", buy = 10f, sell = 8f, excess = 500)
            quote("b", "food", buy = 30f, sell = 25f, deficit = 500)
            quote("a", "metals", buy = 20f, sell = 18f, excess = 300)
            quote("b", "metals", buy = 50f, sell = 45f, deficit = 300)
            settings = settings.copy(
                search = settings.search.copy(minProfitPerDay = 5_000f),
                coordination = settings.coordination.copy(planningSlotSpacingDays = 0f),
            )
        }
        val sim = Simulation(world)
        // A legacy agent ties up 7,000 of 10,000 so shadowPrice > 0, and another waiting fleet forces share < budget.
        val xs = com.thoughtworks.xstream.XStream(com.thoughtworks.xstream.io.xml.DomDriver()).apply {
            ignoreUnknownElements()
            com.thoughtworks.xstream.XStream.setupDefaultSecurity(this)
            allowTypesByWildcard(arrayOf("theinvisiblehand.**"))
        }
        val holder = xs.fromXML(
            """
            <theinvisiblehand.core.autotrade.AutoTradeAgent>
              <fleetId>holder</fleetId>
              <phase>TO_DEST</phase>
              <leg>
                <sourceId>x</sourceId><destId>y</destId><commodityId>ore</commodityId><quantity>100</quantity>
                <expectedBuyCost>7000.0</expectedBuyCost><expectedRevenue>9000.0</expectedRevenue>
                <expectedNetProfit>2000.0</expectedNetProfit><estimatedDays>4.0</estimatedDays>
              </leg>
              <cargoCost>7000.0</cargoCost>
            </theinvisiblehand.core.autotrade.AutoTradeAgent>
            """.trimIndent(),
        ) as AutoTradeAgent
        sim.add(FakeFleet("holder", world, x = 0f).apply { stuck = true }, holder)
        sim.paused += "holder"
        sim.add(FakeFleet("waiter", world, x = 0f))
        val probe = sim.add(FakeFleet("f2", world, x = 0f))

        val diagEvents = ArrayList<theinvisiblehand.core.trade.SearchDiagnostics>()
        val coord = TradeCoordinator(
            agents = { sim.agents.values.map { it.first } },
            clock = world,
            settings = { world.settings },
            ledger = world,
            canPlan = { it !in sim.paused },
        )
        assertTrue(coord.budgetShadowPrice("f2") > 0f)
        assertTrue(coord.planningBudgetFor("f2") < coord.budgetFor("f2"))
        val ctx = AgentContext(world, world.settings, world, world, coord, { _, _ -> }, diagnosticsLog = { _, d -> diagEvents += d })
        probe.tick(sim.agents.getValue("f2").second, ctx)

        assertEquals(AgentPhase.IDLE, probe.phase)
        assertEquals(1, diagEvents.single().pairsChecked)
        assertEquals(1, probe.lastDiagnostics?.pairsChecked)
        // Two commodities on one pair: at most 2 rejections (not 4 or 6 from stacked fallback passes).
        val totalRejections = probe.lastDiagnostics!!.rejections.values.sum()
        assertTrue(totalRejections in 1..2, "expected single-pass rejections, got ${probe.lastDiagnostics}")

        // Dropping accessible markets below 2 must clear stale lastDiagnostics on NO_MARKETS.
        world.markets.getValue("b").accessible = false
        world.advanceDays(world.settings.coordination.replanCooldownDays + 1f)
        probe.tick(sim.agents.getValue("f2").second, ctx)

        assertEquals(AgentPhase.IDLE, probe.phase)
        assertEquals(IdleReason.NO_MARKETS, probe.idleReason)
        assertNull(probe.lastDiagnostics)
    }
}
