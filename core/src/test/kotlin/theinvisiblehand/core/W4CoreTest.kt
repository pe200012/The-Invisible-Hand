package theinvisiblehand.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import theinvisiblehand.core.autotrade.Activity
import theinvisiblehand.core.autotrade.AgentContext
import theinvisiblehand.core.autotrade.AgentEvent
import theinvisiblehand.core.autotrade.AgentPhase
import theinvisiblehand.core.autotrade.AutoTradeAgent
import theinvisiblehand.core.autotrade.CoordinatorView
import theinvisiblehand.core.autotrade.FakeFleet
import theinvisiblehand.core.autotrade.FakeWorld
import theinvisiblehand.core.autotrade.PlannedLeg
import theinvisiblehand.core.autotrade.PlannedLot
import theinvisiblehand.core.autotrade.TradeMarkets
import theinvisiblehand.core.combat.CombatIncidentLedger
import theinvisiblehand.core.combat.CombatLossReceipt
import theinvisiblehand.core.combat.CombatOutcome
import theinvisiblehand.core.combat.CombatResolutionInput
import theinvisiblehand.core.combat.CombatResolutionRules
import theinvisiblehand.core.combat.DespawnKind
import theinvisiblehand.core.dispatch.DispatchEstimates
import theinvisiblehand.core.logistics.DutyMode
import theinvisiblehand.core.logistics.FleetDutyRules
import theinvisiblehand.core.logistics.FleetHealthSnapshot
import theinvisiblehand.core.logistics.PreFlightBlock
import theinvisiblehand.core.logistics.RetreatReason
import theinvisiblehand.core.settings.InsuranceSettings
import theinvisiblehand.core.settings.TIHSettings
import theinvisiblehand.core.trade.FlowUsage
import theinvisiblehand.core.trade.RouteInsurance

class W4CoreTest {

    @Test
    fun `live settings apply to the next trade leg in both directions`() {
        for (unshielded in listOf(false, true)) {
            assertEquals(unshielded, FleetDutyRules.contractUnshielded(!unshielded, 0, unshielded, true))
            assertEquals(!unshielded, FleetDutyRules.contractUnshielded(!unshielded, 0, unshielded, false))
            assertFalse(FleetDutyRules.contractUnshielded(!unshielded, 108, unshielded, true))
        }
    }

    // --- Block A: FleetDutyRules ---------------------------------------------------------------

    @Test
    fun `FleetDutyRules differentiates shielded vs unshielded contracts and respects insured legs`() {
        val shielded = FleetDutyRules.planFlags(DutyMode.SHIELDED)
        assertTrue(shielded.setSafetyFlags)
        assertFalse(shielded.revokeSafetyFlags)
        assertFalse(shielded.setDoNotGetSidetracked)
        assertTrue(shielded.setBusyLease)
        assertTrue(shielded.setNoMilitaryResponse)

        val unshielded = FleetDutyRules.planFlags(DutyMode.UNSHIELDED)
        assertFalse(unshielded.setSafetyFlags)
        assertTrue(unshielded.revokeSafetyFlags)
        assertTrue(unshielded.setDoNotGetSidetracked)
        assertTrue(unshielded.setBusyLease)
        assertTrue(unshielded.setNoMilitaryResponse)

        // Normal mode never unshields
        assertFalse(FleetDutyRules.contractUnshielded(extendedMode = false, insurancePaid = 0L, existingUnshielded = false, hasActiveProtectedLeg = false))
        // Extended Mode with existing paid normal insurance finishes shielded first
        assertFalse(FleetDutyRules.contractUnshielded(extendedMode = true, insurancePaid = 1_500L, existingUnshielded = false, hasActiveProtectedLeg = false))
        // Extended Mode with an existing protected in-transit leg finishes shielded first
        assertFalse(FleetDutyRules.contractUnshielded(extendedMode = true, insurancePaid = 0L, existingUnshielded = false, hasActiveProtectedLeg = true))
        // New Extended Mode contract unshields immediately
        assertTrue(FleetDutyRules.contractUnshielded(extendedMode = true, insurancePaid = 0L, existingUnshielded = false, hasActiveProtectedLeg = false))
        assertTrue(FleetDutyRules.contractUnshielded(extendedMode = true, insurancePaid = 0L, existingUnshielded = true, hasActiveProtectedLeg = true))

        // Order overwrite guards
        assertTrue(FleetDutyRules.mayOverwriteOrders(isFleeing = false, inBattle = false))
        assertFalse(FleetDutyRules.mayOverwriteOrders(isFleeing = true, inBattle = false))
        assertFalse(FleetDutyRules.mayOverwriteOrders(isFleeing = false, inBattle = true))
        assertFalse(FleetDutyRules.mayOverwriteOrders(isFleeing = true, inBattle = true))

        // Bare legacy FLEET_BUSY cleanup requires explicit legacy migration plus corroboration (m02)
        assertFalse(FleetDutyRules.mayClearLegacyBareBusy(hasLegacyReason = true, holdsOurTask = true))
        assertTrue(FleetDutyRules.mayClearLegacyBareBusy(hasLegacyReason = true, holdsOurTask = true, isLegacyMigration = true))
        assertFalse(FleetDutyRules.mayClearLegacyBareBusy(hasLegacyReason = false, holdsOurTask = true, isLegacyMigration = true))
        assertFalse(FleetDutyRules.mayClearLegacyBareBusy(hasLegacyReason = true, holdsOurTask = false, isLegacyMigration = true))
    }

    @Test
    fun `AutoTradeAgent never overwrites orders while fleeing, in battle, or on managed retreat pause`() {
        val world = FakeWorld(TIHSettings.DEFAULTS)
        world.market("a", x = 0f, y = 0f)
        world.quote("a", "food", buy = 100f, sell = 95f, excess = 500, supplied = true, shelf = 500)
        world.market("b", x = 10f, y = 0f)
        world.quote("b", "food", buy = 150f, sell = 140f, deficit = 500, demanded = true, shelf = 500)
        val coord = object : CoordinatorView {
            override fun credits() = 100_000f
            override fun budgetFor(fleetId: String) = 100_000f
            override fun unconstrainedBudget() = 100_000f
            override fun flowFor(fleetId: String) = FlowUsage()
            override fun mayPlan(agent: AutoTradeAgent) = true
            override fun marketsWorkedByOthers(fleetId: String) = emptyList<Set<String>>()
        }

        // Fleeing/battle suppresses both travelTo and hold
        val baseFleeing = FakeFleet("f1", world, x = 0f, y = 0f)
        val fleeingFleet = object : theinvisiblehand.core.autotrade.TradeFleet by baseFleeing {
            override fun isFleeingOrInBattle(): Boolean = true
            override fun travelTo(marketId: String, activity: Activity) = error("Must not overwrite orders while fleeing/in battle")
            override fun hold(marketId: String?, activity: Activity) = error("Must not hold while fleeing/in battle")
        }
        val fleeingAgent = AutoTradeAgent("f1", AgentPhase.EVALUATING, world.now())
        val ctx = AgentContext(world, world.settings, world, world, coord, { _, _ -> })
        fleeingAgent.tick(fleeingFleet, ctx)

        // Managed retreat/rebuild/missing_grace pauses also suppress hold()
        for (pause in listOf("retreat_repair:LOW_HULL:a", AutoTradeAgent.PAUSE_NEX_REBUILD, AutoTradeAgent.PAUSE_MISSING_GRACE, AutoTradeAgent.PAUSE_IN_BATTLE)) {
            val basePaused = FakeFleet("f2", world, x = 5f, y = 0f)
            val fleet = object : theinvisiblehand.core.autotrade.TradeFleet by basePaused {
                override fun travelTo(marketId: String, activity: Activity) = error("Must not travel while $pause")
                override fun hold(marketId: String?, activity: Activity) = error("Must not hold while $pause")
            }
            val agent = AutoTradeAgent("f2", AgentPhase.TO_DEST, world.now()).apply { setManagedPause(pause, "a") }
            agent.tick(fleet, ctx)
            assertEquals(pause, agent.pausedReason)
        }
    }

    @Test
    fun `AutoTradeAgent replans pre-flight when source or destination is blockaded`() {
        val world = FakeWorld(TIHSettings.DEFAULTS)
        world.market("a", x = 0f, y = 0f)
        world.quote("a", "food", buy = 100f, sell = 95f, excess = 500, supplied = true, shelf = 500)
        world.market("b", x = 10f, y = 0f)
        world.quote("b", "food", buy = 200f, sell = 180f, deficit = 500, demanded = true, shelf = 500)
        val markets = object : TradeMarkets by world {
            override fun isBlockaded(marketId: String): Boolean = marketId == "b"
        }
        val coord = object : CoordinatorView {
            override fun credits() = 100_000f
            override fun budgetFor(fleetId: String) = 100_000f
            override fun unconstrainedBudget() = 100_000f
            override fun flowFor(fleetId: String) = FlowUsage()
            override fun mayPlan(agent: AutoTradeAgent) = true
            override fun marketsWorkedByOthers(fleetId: String) = emptyList<Set<String>>()
        }
        val events = ArrayList<AgentEvent>()
        val fleet = FakeFleet("f1", world, x = 0f, y = 0f)
        val agent = AutoTradeAgent("f1", AgentPhase.TO_SOURCE, world.now())
        val leg = PlannedLeg("a", "b", listOf(PlannedLot("food", 100, 10_000f)), 18_000f, 8_000f, 2f)
        AutoTradeAgent::class.java.getDeclaredField("leg").apply { isAccessible = true }.set(agent, leg)
        agent.tick(fleet, AgentContext(world, world.settings, markets, world, coord, { _, e -> events += e }))
        assertEquals(AgentPhase.EVALUATING, agent.phase)
        assertTrue(events.any { it is AgentEvent.Replanned && it.reason.contains("blockaded") })
    }

    // --- Block B: Combat resolution protocol (C1 / C2) -----------------------------------------

    @Test
    fun `CombatResolutionRules enforces 7-step terminal ordering strictly`() {
        val base = CombatResolutionInput(
            inBattle = false,
            isNexDisband = false,
            entityAlive = false,
            isDespawning = false,
            hasMembers = false,
            isNexRebuildOrRepair = false,
            groupIdMatchesNewEntity = false,
            battleReported = false,
            despawnReported = false,
            despawnKind = DespawnKind.NONE,
            shipLossObserved = false,
            missingDays = 0f,
        )

        // 1. Active battle always freezes first
        assertEquals(CombatOutcome.IN_BATTLE, CombatResolutionRules.decide(base.copy(inBattle = true, isNexDisband = true, despawnKind = DespawnKind.DESTROYED_BY_BATTLE)))
        // 2. Nex disband wins over REACHED_DESTINATION / entity gone
        assertEquals(CombatOutcome.NEX_DISBANDED, CombatResolutionRules.decide(base.copy(isNexDisband = true, despawnKind = DespawnKind.REACHED_DESTINATION)))
        // 3. Nex rebuild/repair pauses commercial orders on surviving entity
        assertEquals(CombatOutcome.NEX_REBUILD_TAKEN_OVER, CombatResolutionRules.decide(base.copy(entityAlive = true, hasMembers = true, isNexRebuildOrRepair = true)))
        // 4. Confirmed death evidence wins over newer replacement entity sharing groupId (M09)
        assertEquals(CombatOutcome.CONFIRMED_DESTROYED, CombatResolutionRules.decide(base.copy(groupIdMatchesNewEntity = true, despawnKind = DespawnKind.DESTROYED_BY_BATTLE)))
        // Without death evidence, same groupId rebuilt as new entity never revives old manifests
        assertEquals(CombatOutcome.ENTITY_REPLACED, CombatResolutionRules.decide(base.copy(groupIdMatchesNewEntity = true, despawnKind = DespawnKind.OTHER)))
        // 5. abortDespawn (still alive with surviving members, not despawning) resolves as survived with loss
        assertEquals(
            CombatOutcome.SURVIVED_WITH_LOSS,
            CombatResolutionRules.decide(base.copy(entityAlive = true, hasMembers = true, isDespawning = false, despawnReported = true, despawnKind = DespawnKind.DESTROYED_BY_BATTLE)),
        )
        // 6. Confirmed destruction for DESTROYED_BY_BATTLE or NO_MEMBERS
        assertEquals(CombatOutcome.CONFIRMED_DESTROYED, CombatResolutionRules.decide(base.copy(despawnReported = true, despawnKind = DespawnKind.DESTROYED_BY_BATTLE)))
        assertEquals(CombatOutcome.CONFIRMED_DESTROYED, CombatResolutionRules.decide(base.copy(despawnReported = true, despawnKind = DespawnKind.NO_MEMBERS)))
        // 7. Unknown disappearance waits 2 days before expiring
        assertEquals(CombatOutcome.MISSING_GRACE, CombatResolutionRules.decide(base.copy(missingDays = 0.5f)))
        assertEquals(CombatOutcome.MISSING_GRACE, CombatResolutionRules.decide(base.copy(missingDays = 1.99f)))
        assertEquals(CombatOutcome.MISSING_EXPIRED, CombatResolutionRules.decide(base.copy(missingDays = 2.0f)))
    }

    @Test
    fun `CombatIncidentLedger merges despawn-before-battle, deduplicates write-offs and isolates enemy loot`() {
        val ledger = CombatIncidentLedger()
        // Despawn arrives BEFORE reportBattleOccurred -> same incidentId
        val first = ledger.recordDespawn("f1", "g1", "g1|f1|1", now = 100L, DespawnKind.DESTROYED_BY_BATTLE, expectedGoods = mapOf("COMMODITY:food" to 100f))
        val second = ledger.recordBattle("f1", "g1", "g1|f1|1", now = 110L, shipLossObserved = true, lostMemberIds = listOf("m1"))
        assertEquals(first.incidentId, second.incidentId)
        assertTrue(second.despawnReported)
        assertTrue(second.battleReported)
        assertEquals(DespawnKind.DESTROYED_BY_BATTLE, second.despawnKind)

        // Idempotent write-off per incidentId + lotId
        assertTrue(ledger.claimWriteOff(first.incidentId, "ord1:1:food"))
        assertFalse(ledger.claimWriteOff(first.incidentId, "ord1:1:food"))
        ledger.recordReceipt(CombatLossReceipt(first.incidentId, "ord1:1:food", "ord1", "food", 40f, 4000L, 120L))
        ledger.recordReceipt(CombatLossReceipt(first.incidentId, "ord1:1:food", "ord1", "food", 40f, 4000L, 120L))
        assertEquals(1, ledger.lossReceipts.size)

        // Enemy loot isolation: expected 100, post-battle 140 -> net shortfall 0, order keeps 100, excess 40 quarantined
        assertEquals(0f, CombatResolutionRules.netShortfall(100f, 140f), 1e-4f)
        assertEquals(100f, CombatResolutionRules.orderRemaining(100f, 140f), 1e-4f)
        assertEquals(40f, CombatResolutionRules.excessLoot(100f, 140f), 1e-4f)
        ledger.quarantineLoot("f1", "COMMODITY:food", 40f)
        assertEquals(40f, ledger.quarantinedQuantity("f1", "COMMODITY:food"), 1e-4f)

        // Provable net shortfall: expected 100, remaining 65 -> 35 lost
        assertEquals(35f, CombatResolutionRules.netShortfall(100f, 65f), 1e-4f)

        // 7-day defeat warning TTL
        var nowDays = 0f
        ledger.recordDefeatWarning("sys_core", "f1", now = 0L)
        assertNotNull(ledger.defeatWarningFor("f1", "sys_core") { nowDays })
        nowDays = 6.9f
        assertNotNull(ledger.defeatWarningFor("f1", "sys_core") { nowDays })
        nowDays = 7.1f
        assertNull(ledger.defeatWarningFor("f1", "sys_core") { nowDays })
    }

    // --- Block C: Hard pre-flight block & post-battle retreat ----------------------------------

    @Test
    fun `preFlightBlock and needsRetreatAndRepair apply simplified hard rules only`() {
        assertNull(FleetDutyRules.preFlightBlock(tradeable = true, blockaded = false, inBattle = false, isFleeing = false, canFit = true))
        assertEquals(PreFlightBlock.IN_BATTLE, FleetDutyRules.preFlightBlock(true, false, true, false, true))
        assertEquals(PreFlightBlock.FLEEING, FleetDutyRules.preFlightBlock(true, false, false, true, true))
        assertEquals(PreFlightBlock.NOT_TRADEABLE, FleetDutyRules.preFlightBlock(false, false, false, false, true))
        assertEquals(PreFlightBlock.BLOCKADED, FleetDutyRules.preFlightBlock(true, true, false, false, true))
        assertEquals(PreFlightBlock.INSUFFICIENT_CAPACITY, FleetDutyRules.preFlightBlock(true, false, false, false, false))

        assertNull(FleetDutyRules.needsRetreatAndRepair(FleetHealthSnapshot(0.80f, 0.70f, 500f, 200f, 100f, 400f, 100f, 50f)))
        assertEquals(
            RetreatReason.INSUFFICIENT_CAPACITY,
            FleetDutyRules.needsRetreatAndRepair(FleetHealthSnapshot(0.90f, 0.90f, 300f, 200f, 100f, 350f, 100f, 50f)),
        )
        assertEquals(
            RetreatReason.LOW_HULL,
            FleetDutyRules.needsRetreatAndRepair(FleetHealthSnapshot(0.59f, 0.90f, 500f, 200f, 100f, 100f, 50f, 20f)),
        )
        assertEquals(
            RetreatReason.LOW_CR,
            FleetDutyRules.needsRetreatAndRepair(FleetHealthSnapshot(0.80f, 0.49f, 500f, 200f, 100f, 100f, 50f, 20f)),
        )
    }

    // --- Block D: Extended Courier escort fee & Extended zero insurance ------------------------

    @Test
    fun `courierEscortCost follows max(5000, burnCost times 0_25) in Extended Mode and is zero in normal mode`() {
        assertEquals(0f, DispatchEstimates.courierEscortCost(extendedMode = false, escortFP = 20, burnCost = 40_000f), 1e-4f)
        assertEquals(0f, DispatchEstimates.courierEscortCost(extendedMode = true, escortFP = 0, burnCost = 40_000f), 1e-4f)
        assertEquals(5_000f, DispatchEstimates.courierEscortCost(extendedMode = true, escortFP = 20, burnCost = 10_000f), 1e-4f)
        assertEquals(10_000f, DispatchEstimates.courierEscortCost(extendedMode = true, escortFP = 20, burnCost = 40_000f), 1e-4f)

        // Hostile Extended Mode insurance remains strictly 0
        val ins = RouteInsurance.quote(
            extendedMode = true,
            settings = InsuranceSettings(baseRate = 0.005f, riskRate = 0.045f, escortDiscount = 0.65f),
            insuredValue = 1_000_000.0,
            effectiveDp = 0f,
            cargoSpace = 1000f,
            ly = 30f,
            disrupted = true,
            knownHostileThreat = true,
        )
        assertEquals(0L, ins)
    }
}
