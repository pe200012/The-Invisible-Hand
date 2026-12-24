package theinvisiblehand.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import theinvisiblehand.core.autotrade.Activity
import theinvisiblehand.core.autotrade.AgentContext
import theinvisiblehand.core.autotrade.AgentPhase
import theinvisiblehand.core.autotrade.AutoTradeAgent
import theinvisiblehand.core.autotrade.CoordinatorView
import theinvisiblehand.core.autotrade.FakeFleet
import theinvisiblehand.core.autotrade.FakeWorld
import theinvisiblehand.core.autotrade.PlannedLeg
import theinvisiblehand.core.autotrade.PlannedLot
import theinvisiblehand.core.combat.CombatIncidentLedger
import theinvisiblehand.core.combat.CombatOutcome
import theinvisiblehand.core.combat.CombatResolutionInput
import theinvisiblehand.core.combat.CombatResolutionRules
import theinvisiblehand.core.combat.DespawnKind
import theinvisiblehand.core.dispatch.CargoKey
import theinvisiblehand.core.dispatch.CargoKind
import theinvisiblehand.core.dispatch.DispatchEstimates
import theinvisiblehand.core.dispatch.DispatchMode
import theinvisiblehand.core.dispatch.DispatchRecord
import theinvisiblehand.core.logistics.CarrierIdentity
import theinvisiblehand.core.logistics.FleetDutyRules
import theinvisiblehand.core.settings.TIHSettings
import theinvisiblehand.core.trade.FlowUsage
import theinvisiblehand.core.transfer.TransferDestination
import theinvisiblehand.core.transfer.TransferLine
import theinvisiblehand.core.transfer.TransferOrder
import theinvisiblehand.core.transfer.TransferStage

class FixBCoreTest {

    // --- M09: DISBAND in progress, REBUILD -> ASSEMBLE, and death evidence before replacement ---

    @Test
    fun `M09 DISBAND in flight freezes instead of settling, death settles destruction, and death beats replacement`() {
        val base = CombatResolutionInput(
            inBattle = false,
            isNexDisband = false,
            entityAlive = true,
            isDespawning = false,
            hasMembers = true,
            isNexRebuildOrRepair = false,
            groupIdMatchesNewEntity = false,
            battleReported = false,
            despawnReported = false,
            despawnKind = DespawnKind.NONE,
            shipLossObserved = false,
            missingDays = 0f,
            isNexDisbandInProgress = true,
        )

        // Alive fleet flying a DISBAND task stays frozen (cargo has not yet been transferred to player).
        assertEquals(CombatOutcome.NEX_DISBAND_IN_PROGRESS, CombatResolutionRules.decide(base))

        // Attacked and destroyed en route during DISBAND settles as CONFIRMED_DESTROYED, not NEX_DISBANDED.
        assertEquals(
            CombatOutcome.CONFIRMED_DESTROYED,
            CombatResolutionRules.decide(
                base.copy(
                    entityAlive = false,
                    hasMembers = false,
                    despawnReported = true,
                    despawnKind = DespawnKind.DESTROYED_BY_BATTLE,
                ),
            ),
        )

        // Only confirmed disband delivery resolves as NEX_DISBANDED.
        assertEquals(
            CombatOutcome.NEX_DISBANDED,
            CombatResolutionRules.decide(base.copy(entityAlive = false, hasMembers = false, isNexDisband = true, despawnKind = DespawnKind.REACHED_DESTINATION)),
        )

        // Confirmed death evidence on old entity takes precedence over newer replacement entity sharing groupId.
        assertEquals(
            CombatOutcome.CONFIRMED_DESTROYED,
            CombatResolutionRules.decide(
                base.copy(
                    entityAlive = false,
                    hasMembers = false,
                    isNexDisbandInProgress = false,
                    groupIdMatchesNewEntity = true,
                    despawnReported = true,
                    despawnKind = DespawnKind.DESTROYED_BY_BATTLE,
                ),
            ),
        )

        // Without confirmed death evidence, newer replacement entity still maps to ENTITY_REPLACED.
        assertEquals(
            CombatOutcome.ENTITY_REPLACED,
            CombatResolutionRules.decide(
                base.copy(
                    entityAlive = false,
                    hasMembers = false,
                    isNexDisbandInProgress = false,
                    groupIdMatchesNewEntity = true,
                    despawnKind = DespawnKind.OTHER,
                ),
            ),
        )
    }

    // --- Q01: Single-tick observation window for alive empty-member entity ----------------------

    @Test
    fun `Q01 alive zero-member entity waits one observation tick before declaring destruction`() {
        val base = CombatResolutionInput(
            inBattle = false,
            isNexDisband = false,
            entityAlive = true,
            isDespawning = false,
            hasMembers = false,
            isNexRebuildOrRepair = false,
            groupIdMatchesNewEntity = false,
            battleReported = true,
            despawnReported = true,
            despawnKind = DespawnKind.DESTROYED_BY_BATTLE,
            shipLossObserved = true,
            missingDays = 0f,
            emptyMembersConfirmed = false,
        )
        assertEquals(CombatOutcome.EMPTY_MEMBERS_OBSERVING, CombatResolutionRules.decide(base))
        assertEquals(CombatOutcome.SURVIVED_WITH_LOSS, CombatResolutionRules.decide(base.copy(hasMembers = true)))
        assertEquals(CombatOutcome.CONFIRMED_DESTROYED, CombatResolutionRules.decide(base.copy(emptyMembersConfirmed = true)))
    }

    // --- M10: Quarantine handles empty fleets, pre-owned cargo, repeated fights & leg shrinking -

    @Test
    fun `M10 updatedQuarantine isolates empty-fleet loot, spares pre-owned goods, avoids double-count and caps at cargo`() {
        // Empty fleet wins 50 units of loot -> isolate all 50.
        val emptyWin = CombatResolutionRules.updatedQuarantine(
            preBattleTotalQty = 0f,
            preBattleExpectedQty = 0f,
            alreadyQuarantinedQty = 0f,
            orderRemainingQty = 0f,
            postBattleQty = 50f,
        )
        assertEquals(50f, emptyWin, 1e-4f)

        // Pre-battle owned non-order cargo (20) unchanged -> 0 quarantined; +15 new loot -> 15 quarantined.
        assertEquals(
            0f,
            CombatResolutionRules.updatedQuarantine(20f, 0f, 0f, 0f, 20f),
            1e-4f,
        )
        assertEquals(
            15f,
            CombatResolutionRules.updatedQuarantine(20f, 0f, 0f, 0f, 35f),
            1e-4f,
        )

        // Consecutive battles keeping same 40 excess loot above 100 order cargo -> stays 40, never 80.
        val afterFight1 = CombatResolutionRules.updatedQuarantine(100f, 100f, 0f, 100f, 140f)
        assertEquals(40f, afterFight1, 1e-4f)
        val afterFight2 = CombatResolutionRules.updatedQuarantine(140f, 100f, afterFight1, 100f, 140f)
        assertEquals(40f, afterFight2, 1e-4f)

        // Post-battle loss drops cargo from 140 to 120 -> quarantined amount capped at 120 - 100 = 20.
        val afterDrop = CombatResolutionRules.updatedQuarantine(140f, 100f, afterFight2, 100f, 120f)
        assertEquals(20f, afterDrop, 1e-4f)

        // Ledger helpers clamp and consume cleanly.
        val ledger = CombatIncidentLedger()
        ledger.setQuarantined("grp|f1|1", "COMMODITY:food", 40f)
        ledger.syncQuarantineToCargo("grp|f1|1", "COMMODITY:food", 18f)
        assertEquals(18f, ledger.quarantinedQuantity("grp|f1|1", "COMMODITY:food"), 1e-4f)
        ledger.consumeQuarantine("grp|f1|1", "COMMODITY:food", 10f)
        assertEquals(8f, ledger.quarantinedQuantity("grp|f1|1", "COMMODITY:food"), 1e-4f)
        ledger.consumeQuarantine("grp|f1|1", "COMMODITY:food", 10f)
        assertEquals(0f, ledger.quarantinedQuantity("grp|f1|1", "COMMODITY:food"), 1e-4f)
    }

    @Test
    fun `M10 applySurvivingCargoLoss shrinks PlannedLeg and quarantined loot is excluded from normal sales`() {
        val world = FakeWorld(TIHSettings.DEFAULTS)
        world.market("a", x = 0f, y = 0f)
        world.quote("a", "food", buy = 100f, sell = 90f, excess = 500, supplied = true, shelf = 500)
        world.market("b", x = 10f, y = 0f)
        world.quote("b", "food", buy = 200f, sell = 180f, deficit = 500, demanded = true, shelf = 500)
        val agent = AutoTradeAgent("f1", AgentPhase.TO_DEST, world.now())
        val leg = PlannedLeg("a", "b", listOf(PlannedLot("food", 100, 10_000f)), 18_000f, 8_000f, 2f)
        AutoTradeAgent::class.java.getDeclaredField("leg").apply { isAccessible = true }.set(agent, leg)
        AutoTradeAgent::class.java.getDeclaredField("cargoCost").apply { isAccessible = true }.set(agent, 10_000f)

        // Write off 40 units / 4,000 cost after surviving combat.
        agent.applySurvivingCargoLoss("food", 40, 4_000f)
        assertEquals(60, agent.leg!!.lots.single().quantity)
        assertEquals(6_000f, agent.leg!!.lots.single().buyCost, 1e-3f)
        assertEquals(6_000f, agent.cargoCost, 1e-3f)

        // Fleet actually carries 60 order units + 30 quarantined loot -> sellable quantity must stay 60, never 90.
        val baseFleet = FakeFleet("f1", world, x = 10f, y = 0f).apply { addCargo("food", 90f) }
        val fleet = object : theinvisiblehand.core.autotrade.TradeFleet by baseFleet {
            override fun quarantinedQuantityOf(commodityId: String): Float = if (commodityId == "food") 30f else 0f
            override fun isAt(marketId: String): Boolean = marketId == "b"
            override fun travelTo(marketId: String, activity: Activity) {}
        }
        val coord = object : CoordinatorView {
            override fun credits() = 100_000f
            override fun budgetFor(fleetId: String) = 100_000f
            override fun unconstrainedBudget() = 100_000f
            override fun flowFor(fleetId: String) = FlowUsage()
            override fun mayPlan(agent: AutoTradeAgent) = true
            override fun marketsWorkedByOthers(fleetId: String) = emptyList<Set<String>>()
        }
        agent.tick(fleet, AgentContext(world, world.settings, world, world, coord, { _, _ -> }))
        assertEquals(30f, baseFleet.quantityOf("food"), 1e-3f)

        // Writing off all remaining units returns agent to EVALUATING.
        val agent2 = AutoTradeAgent("f2", AgentPhase.TO_DEST, world.now())
        val leg2 = PlannedLeg("a", "b", listOf(PlannedLot("food", 20, 2_000f)), 3_000f, 1_000f, 1f)
        AutoTradeAgent::class.java.getDeclaredField("leg").apply { isAccessible = true }.set(agent2, leg2)
        AutoTradeAgent::class.java.getDeclaredField("cargoCost").apply { isAccessible = true }.set(agent2, 2_000f)
        agent2.applySurvivingCargoLoss("food", 20, 2_000f)
        assertNull(agent2.leg)
        assertEquals(AgentPhase.EVALUATING, agent2.phase)
    }

    // --- M11: External unknown acknowledgement -------------------------------------------------

    @Test
    fun `M11 acknowledgeExternalUnknown clears pending marker without affecting non-external pauses`() {
        val agent = AutoTradeAgent("f1", AgentPhase.EVALUATING, 0L)
        agent.setManagedPause("external_unknown:sell:tx=1:market=a")
        agent.acknowledgeExternalUnknown()
        assertNull(agent.pausedReason)

        agent.setManagedPause("retreat_repair:LOW_HULL:a")
        agent.acknowledgeExternalUnknown()
        assertEquals("retreat_repair:LOW_HULL:a", agent.pausedReason)
    }

    // --- M17: Courier storage freight preserved across STORE -> SELL -> STORE ------------------

    @Test
    fun `M17 redirectCost preserves storeFreightPaid across STORE to SELL to STORE round-trips`() {
        // 1,000 units, 20 ly original site->storage, rate 0.25 -> full due = 5,000.
        assertEquals(5_000f, DispatchEstimates.storeFreightDue(1_000f, 20f, 0.25f, 0f), 1e-3f)

        // Initial STORE paid 5,000; switch STORE -> SELL keeps storeFreightPaid=5,000; switch back SELL -> STORE at 20 ly pays 0.
        assertEquals(
            0f,
            DispatchEstimates.redirectCost(
                currentMode = DispatchMode.SELL,
                newMode = DispatchMode.STORE,
                units = 1_000f,
                currentBurn = 200f,
                newBurn = 200f,
                paidStoreLy = 0f,
                newStoreLy = 20f,
                ratePerUnitLy = 0.25f,
                storeFreightPaid = 5_000f,
            ),
            1e-3f,
        )

        // Switch back SELL -> STORE to farther storage at 28 ly pays only the 8 ly delta (2,000).
        assertEquals(
            2_000f,
            DispatchEstimates.redirectCost(
                currentMode = DispatchMode.SELL,
                newMode = DispatchMode.STORE,
                units = 1_000f,
                currentBurn = 200f,
                newBurn = 200f,
                paidStoreLy = 0f,
                newStoreLy = 28f,
                ratePerUnitLy = 0.25f,
                storeFreightPaid = 5_000f,
            ),
            1e-3f,
        )

        val record = DispatchRecord("d1", 10L)
        assertFalse(record.hasSiteHyper)
        assertEquals(0f, record.storeFreightPaid, 1e-4f)
    }

    // --- m03: Paused loaded cargo still counts toward TOP_UP inTransit -------------------------

    @Test
    fun `m03 paused transfer counts loaded manifest but not unpicked remaining toward TOP_UP`() {
        val food = CargoKey(CargoKind.COMMODITY, "food")
        val paused = TransferOrder(
            "t1", "f1", 0L, "src",
            lines = listOf(TransferLine(CargoKind.COMMODITY, "food", null, "Food", wanted = 100f).apply { taken = 60f }),
            ships = emptyList(),
        ).apply {
            destination = TransferDestination.STORAGE
            destinationMarketId = "dest"
            stage = TransferStage.DELIVERING
            pausedReason = "retreat_repair:LOW_HULL:safe"
            loadGoods(food, 60f)
        }
        val returning = TransferOrder(
            "t2", "f2", 0L, "src",
            lines = listOf(TransferLine(CargoKind.COMMODITY, "food", null, "Food", wanted = 40f).apply { taken = 40f }),
            ships = emptyList(),
        ).apply {
            destination = TransferDestination.STORAGE
            destinationMarketId = "dest"
            stage = TransferStage.RETURNING
            loadGoods(food, 40f)
        }
        val inbound = TransferOrder.inTransitQuantities(listOf(paused, returning), "dest", intoStockpile = false)
        assertEquals(60f, inbound[food] ?: 0f, 1e-4f)
    }

    // --- m02 & Q03: Pure contract guards -------------------------------------------------------

    @Test
    fun `m02 and Q03 enforce strict legacy-only bare busy clearing and tokenized task matching`() {
        assertFalse(FleetDutyRules.mayClearLegacyBareBusy(hasLegacyReason = true, holdsOurTask = true))
        assertTrue(FleetDutyRules.mayClearLegacyBareBusy(hasLegacyReason = true, holdsOurTask = true, isLegacyMigration = true))
        assertFalse(CarrierIdentity.matchesToken(null, 0, "ord_new", 1))
        assertFalse(CarrierIdentity.matchesToken(null, 0, "ord_new", 0))
        assertTrue(CarrierIdentity.matchesToken("ord_new", 1, "ord_new", 1))
    }
}
