package theinvisiblehand.core.autotrade

import org.junit.jupiter.api.Assertions.assertEquals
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
    fun `staged fleet travels to the chosen market, buys, sells and records the trade`() {
        val world = foodRun().apply { market("c", x = 10f) }
        val sim = Simulation(world)
        val fleet = FakeFleet("f1", world, x = 10f)
        val agent = sim.add(fleet, AgentPhase.STAGING, staging = "a")
        val startCredits = world.credits

        sim.run(4)

        val bought = sim.eventsOf<AgentEvent.Bought>().single()
        assertEquals(AgentEvent.Bought("a", "food", 500, 5_000f, firstOfRun = true), bought)
        val sold = sim.eventsOf<AgentEvent.Sold>().single()
        assertEquals("b", sold.marketId)
        assertEquals(12_500f, sold.revenue)
        assertEquals(7_500f, sold.profit)
        assertEquals(startCredits + 7_500f, world.credits)
        assertEquals(1, agent.tradesCompleted)
        assertEquals("A", agent.tradeHistory.single().sourceName)
        assertEquals(listOf("a" to 500f), world.buyImpacts)
        assertEquals(listOf("b" to 500f), world.sellImpacts)
        assertEquals(0f, fleet.quantityOf("food"))
    }

    @Test
    fun `only the first purchase of a run is marked as first`() {
        val world = foodRun()
        val sim = Simulation(world)
        sim.add(FakeFleet("f1", world, x = 0f))

        sim.run(4) // buy, sell, plan the way back, buy again

        assertEquals(listOf(true, false), sim.eventsOf<AgentEvent.Bought>().map { it.firstOfRun })
    }

    @Test
    fun `fleet offloads loose cargo before planning`() {
        val world = foodRun()
        val sim = Simulation(world)
        val fleet = FakeFleet("f1", world, x = 0f).apply { looseCargo = 50f }
        sim.add(fleet, AgentPhase.OFFLOADING)

        sim.step()

        assertEquals(AgentEvent.Offloaded("a", 500f), sim.eventsOf<AgentEvent.Offloaded>().single())
        assertEquals(0f, fleet.looseCargo)
    }

    @Test
    fun `price spike before purchase abandons the plan`() {
        val world = foodRun().apply { market("c", x = 4f) }
        val sim = Simulation(world)
        val agent = sim.add(FakeFleet("f1", world, x = 4f))

        sim.step()
        assertEquals(AgentPhase.TO_SOURCE, agent.phase)
        world.quote("a", "food", buy = 13f, sell = 8f, excess = 500)
        sim.step()

        assertEquals(AgentEvent.Replanned("buy price rose above plan"), sim.eventsOf<AgentEvent.Replanned>().single())
        assertTrue(sim.eventsOf<AgentEvent.Bought>().isEmpty())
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
    fun `minimum profit setting is applied`() {
        val world = foodRun()
        world.settings = TIHSettings.DEFAULTS.let { it.copy(search = it.search.copy(minProfitPerDay = 5_000f)) }
        val sim = Simulation(world)
        val agent = sim.add(FakeFleet("f1", world, x = 0f))

        sim.step()

        assertEquals(AgentPhase.IDLE, agent.phase)
        assertEquals(IdleReason.NO_ROUTE, agent.idleReason)
        assertEquals(5_000f, sim.eventsOf<AgentEvent.Idle>().single().minProfitPerDay)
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
    fun `idle notices respect the cooldown`() {
        val world = FakeWorld().apply {
            market("a", x = 0f)
            market("b", x = 1f)
        }
        world.settings = TIHSettings.DEFAULTS.let { it.copy(idle = it.idle.copy(relocationEnabled = false)) }
        val sim = Simulation(world)
        sim.add(FakeFleet("f1", world, x = 0f))

        sim.run(12) // six days; notices at most every five

        assertEquals(2, sim.eventsOf<AgentEvent.Idle>().size)
    }

    @Test
    fun `second fleet waits when the first holds the market flow and budget`() {
        val world = foodRun().apply { credits = 6_000f }
        val sim = Simulation(world)
        val first = sim.add(FakeFleet("f1", world, x = 4f)) // plans first, buys at "a" one step later
        val second = sim.add(FakeFleet("f2", world, x = 0f))

        sim.run(2)

        assertEquals(AgentPhase.TO_DEST, first.phase)
        assertEquals(AgentPhase.IDLE, second.phase)
        assertEquals(IdleReason.CLAIMED_BY_OTHERS, second.idleReason)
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

        assertEquals(120, sim.eventsOf<AgentEvent.Bought>().single().quantity)
    }

    @Test
    fun `restored v1 trade keeps its cargo cost`() {
        val agent = AutoTradeAgent("f1", AgentPhase.TO_DEST, startedAt = 0L)
        val leg = PlannedLeg("a", "b", "food", 500, 5_000f, 12_500f, 7_000f, 4f)

        agent.restoreFromLegacy(leg, 5_100f, legacyProfit = 1_000.0, legacyTrades = 3, legacyHistory = emptyList())

        assertEquals(5_100f, agent.commitment()?.paidCost)
        assertEquals(3, agent.tradesCompleted)
        assertNull(agent.bestTrade)
    }
}
