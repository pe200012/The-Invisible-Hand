package theinvisiblehand.autotrade

import com.fs.starfarer.api.EveryFrameScript
import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.CampaignFleetAPI
import com.fs.starfarer.api.campaign.econ.MarketAPI
import com.fs.starfarer.api.impl.campaign.intel.MessageIntel
import com.fs.starfarer.api.util.IntervalUtil
import com.fs.starfarer.api.util.Misc
import theinvisiblehand.config.ModSettings
import theinvisiblehand.core.autotrade.Activity
import theinvisiblehand.core.autotrade.AgentContext
import theinvisiblehand.core.autotrade.AgentEvent
import theinvisiblehand.core.autotrade.AgentPhase
import theinvisiblehand.core.autotrade.AutoTradeAgent
import theinvisiblehand.core.autotrade.FundingKind
import theinvisiblehand.core.autotrade.LotBasis
import theinvisiblehand.core.autotrade.LotLedger
import theinvisiblehand.core.autotrade.NetworkOperatingFee
import theinvisiblehand.core.autotrade.TradeCoordinator
import theinvisiblehand.core.autotrade.TradeSummary
import theinvisiblehand.core.combat.CombatIncidentLedger
import theinvisiblehand.core.combat.CombatLossReceipt
import theinvisiblehand.core.combat.CombatResolutionRules
import theinvisiblehand.core.logistics.CarrierIdentity
import theinvisiblehand.core.logistics.DutyMode
import theinvisiblehand.core.logistics.FleetDutyRules
import theinvisiblehand.core.time.NEVER
import theinvisiblehand.dispatch.LootDispatchManager
import theinvisiblehand.procurement.ProcurementManager
import theinvisiblehand.core.trade.BudgetSnapshot
import theinvisiblehand.game.BalancePolicy
import theinvisiblehand.game.CampaignClock
import theinvisiblehand.game.CombatReconciler
import theinvisiblehand.game.Economy
import theinvisiblehand.game.FleetDutyPolicy
import theinvisiblehand.game.Fleets
import theinvisiblehand.game.GameMode
import theinvisiblehand.game.Markets
import theinvisiblehand.game.NexBridge
import theinvisiblehand.game.StarsectorTradeFleet
import theinvisiblehand.game.StarsectorTradeMarkets
import theinvisiblehand.game.TIHCombatListener
import theinvisiblehand.logistics.Logistics
import theinvisiblehand.text.Text
import java.io.Serializable

/**
 * Drives every auto-trading fleet. One instance lives in the sector's persistent data and runs as a
 * sector script. Saved: never rename or move this class.
 */
class AutoTradeManager private constructor() : EveryFrameScript, Serializable {

    enum class StartResult { STARTED, ALREADY_TRADING, NOT_A_TASK_GROUP, BUYING, DISPATCHING }

    enum class StopReason(val textKey: String, val playerOrdered: Boolean) {
        PLAYER("intel.stopped.player", true),
        TASK_REPLACED("intel.stopped.taskReplaced", false),
        FLEET_LOST("intel.stopped.fleetLost", false),
    }

    private var agents: LinkedHashMap<String, AutoTradeAgent> = LinkedHashMap()
    private var intels: HashMap<String, AutoTradeIntel> = HashMap()

    /** Start of the period the next summary report covers. */
    private var lastSummaryAt: Long = NEVER

    /** Global monotonic takeover/assignment sequence shared across all four managers. */
    private var nextAssignmentEpoch: Int = 0

    /** Persistent open cost-basis lots stored independently of active [agents]. */
    private var lotLedger: LotLedger = LotLedger()

    /** Locked half-month upkeep snapshot so automatic spending never shrinks the reserve floor mid-period. */
    private var budgetFloorLocked: Float = 0f

    /** Signed whole-credit remainder compensating Starsector's `float` wallet rounding (M04). */
    var walletRoundingRemainder: Long = 0L

    /** Settlement period id (`cycle-month`) when [budgetFloorLocked] was last captured. */
    private var budgetFloorPeriodId: String? = null

    /** Snapshot of `reserveHalfMonthUpkeep` corresponding to [budgetFloorLocked]. */
    private var budgetFloorEnabledSnapshot: Boolean = false

    /**
     * First full month (`cycle-month`) in which Extended Mode's standalone network operating fee is charged.
     * Existing saves anchor to the next full month so the migration month stays shadow-only (`upkeep = 0`).
     * Never pushed forward on repeated loads.
     */
    var operatingFeeStartPeriod: String? = null
        private set

    /** Anchors [operatingFeeStartPeriod] once; repeated calls never defer an already-set anchor. */
    fun ensureOperatingFeeStartPeriod(newGame: Boolean) {
        val current = runtime().ledger.currentPeriodId()
        operatingFeeStartPeriod = resolveOperatingFeeStartPeriod(operatingFeeStartPeriod, current, newGame)
    }

    @Transient
    private var runtime: Runtime? = null

    @Transient
    private var budgetFloorDirty: Boolean = false

    fun nextEpoch(): Int {
        nextAssignmentEpoch += 1
        return nextAssignmentEpoch
    }

    fun lotLedger(): LotLedger = lotLedger

    fun onSettingsChanged() {
        budgetFloorDirty = true
    }

    /**
     * Returns the locked reserve floor `B = max(cashReserveCredits, lockedHalfMonthUpkeep)`.
     * Half-month upkeep is snapshotted once per month or run start (never recomputed from shrinking cash).
     */
    fun reserveFloorCredits(): Float {
        val budget = ModSettings.current.budget
        val periodId = runtime().ledger.currentPeriodId()
        val needsLock = budgetFloorDirty ||
            budgetFloorPeriodId == null ||
            budgetFloorPeriodId != periodId ||
            budgetFloorEnabledSnapshot != budget.reserveHalfMonthUpkeep
        if (needsLock) {
            budgetFloorLocked = if (budget.reserveHalfMonthUpkeep) computeHalfMonthUpkeep() else 0f
            budgetFloorPeriodId = periodId
            budgetFloorEnabledSnapshot = budget.reserveHalfMonthUpkeep
            budgetFloorDirty = false
        }
        return maxOf(budget.cashReserveCredits, if (budget.reserveHalfMonthUpkeep) budgetFloorLocked else 0f)
    }

    private fun computeHalfMonthUpkeep(): Float {
        var totalMonthly = 0f
        for (fleetId in agents.keys) {
            val fleet = Fleets.byId(fleetId) ?: continue
            totalMonthly += NexBridge.estimatedMonthlyUpkeep(fleet) ?: 0f
        }
        return (totalMonthly * 0.5f).coerceAtLeast(0f)
    }

    /**
     * One-time idempotent 3-state migration for legacy in-transit cargo (called after [SaveMigrationV1]).
     * - `costOnAccount == true` with active cargo -> [FundingKind.LEGACY_ACCOUNT]
     * - `costOnAccount == false` with bought in-transit cargo -> [FundingKind.LEGACY_CASH]
     * - no in-transit cargo -> no lot created
     * Never retroactively withdraws credits.
     */
    fun migrateLegacyLotsIfNeeded() {
        var migrated = 0
        for (agent in agents.values) {
            if (agent.usesLotLedger) continue
            val leg = agent.leg
            val kind = classifyLegacyCargo(
                phase = agent.phase,
                hasLeg = leg != null,
                cargoCost = agent.cargoCost,
                lotsEmpty = leg?.lots.isNullOrEmpty(),
                costOnAccount = agent.legacyCostOnAccount,
            )
            if (kind != null && leg != null) {
                val totalCostLong = Math.round(agent.cargoCost).toLong().coerceAtLeast(0L)
                val weights = leg.lots.map { it.buyCost.toDouble().coerceAtLeast(0.0) }
                val shares = LotBasis.allocateCosts(weights, totalCostLong)
                val serial = lotLedger.nextLegSerial()
                val stableOrderId = agent.orderId ?: "legacy_${agent.fleetId}"
                val groupId = agent.carrierEpoch?.substringBefore('|') ?: Fleets.byId(agent.fleetId)?.let { NexBridge.groupId(it) }
                lotLedger.add(
                    leg.lots.mapIndexed { idx, lot ->
                        LotBasis(
                            orderId = stableOrderId,
                            legSerial = serial,
                            receiptId = "legacy_mig_${agent.fleetId}_$serial",
                            commodityId = lot.commodityId,
                            qtyOriginal = lot.quantity,
                            costOriginal = shares[idx],
                            fundingKind = kind,
                            carrierEpoch = agent.carrierEpoch,
                            fleetId = agent.fleetId,
                            groupId = groupId,
                        )
                    },
                )
                migrated++
            }
            agent.markLotLedgerMigrated()
        }
        if (migrated > 0) log.info("Migrated $migrated legacy auto-trade fleet cargo lot(s) into LotLedger")
    }

    /** Records an explicit handover of cargo to the present player (asset transfer out, no operating loss). */
    fun transferCargoToPlayer(fleetId: String, commodityId: String, quantity: Int) {
        if (quantity <= 0) return
        val slices = lotLedger.transferToPlayer(fleetId, commodityId, quantity)
        val accountCost = slices.filter { it.basis.fundingKind == FundingKind.LEGACY_ACCOUNT }.sumOf { it.cost }
        if (accountCost > 0L) runtime().ledger.recordLegacyAccountLoss(fleetId, accountCost)
        CombatReconciler.get().onCargoRemoved(fleetId, commodityId, quantity.toFloat(), agents[fleetId]?.carrierEpoch)
    }

    /** Objects rebuilt after loading; nothing in here is saved. */
    private inner class Runtime {
        val interval = IntervalUtil(TICK_MIN_DAYS, TICK_MAX_DAYS)
        val ledger = TradeLedger(
            fleetName = { intels[it]?.fleetName },
            lotLedgerProvider = { lotLedger },
            reserveFloorProvider = { reserveFloorCredits() },
            hardCommitmentsProvider = { ProcurementManager.get().hardCommitmentsCredits() },
            carrierEpochProvider = { agents[it]?.carrierEpoch },
            groupIdProvider = { id ->
                agents[id]?.carrierEpoch?.substringBefore('|')
                    ?: Fleets.byId(id)?.let { NexBridge.groupId(it) }
            },
        )
        val coordinator = TradeCoordinator(
            agents = { agents.values },
            clock = CampaignClock,
            settings = { ModSettings.current },
            ledger = ledger,
            canPlan = { id -> !LootDispatchManager.get().isCarrying(id) && !Logistics.holds(id) && !Logistics.waitsFor(id) },
        )
        val notifications = TradeNotifications { intels[it] }
    }

    private fun runtime(): Runtime = runtime ?: Runtime().also { runtime = it }

    fun agent(fleetId: String): AutoTradeAgent? = agents[fleetId]

    fun allAgents(): Collection<AutoTradeAgent> = agents.values

    /** Unified spendable cash snapshot shared by auto-trade and procurement orders (M21). */
    fun currentBudgetSnapshot(): BudgetSnapshot = runtime().ledger.budgetSnapshot(agents.values)

    fun isTrading(fleetId: String): Boolean = fleetId in agents

    private fun dutyModeFor(agent: AutoTradeAgent): DutyMode {
        val protectedLeg = agent.phase == AgentPhase.TO_DEST && agent.leg != null && !agent.unshieldedContract
        val unshielded = FleetDutyRules.contractUnshielded(
            extendedMode = BalancePolicy.unshieldedFleets(),
            insurancePaid = agent.leg?.insurancePaid ?: 0L,
            existingUnshielded = agent.unshieldedContract,
            hasActiveProtectedLeg = protectedLeg,
        )
        return if (unshielded) DutyMode.UNSHIELDED else DutyMode.SHIELDED
    }

    fun start(fleet: CampaignFleetAPI, stagingMarketId: String?): StartResult {
        if (isTrading(fleet.id)) return StartResult.ALREADY_TRADING
        // Do not hijack a group reserved by a loot dispatch (including TO_SITE) or another logistics order,
        // or overwrite Nex tasks while fleeing, engaged in battle or frozen pending reconciliation (M07).
        if (Logistics.isDispatched(fleet.id) ||
            CombatReconciler.get().isFrozen(fleet.id) ||
            !FleetDutyPolicy.canModifyAssignments(fleet)
        ) return StartResult.DISPATCHING
        // Its new agent would sell the purchases aboard as leftover cargo.
        if (Logistics.holds(fleet.id) || Logistics.waitsFor(fleet.id)) return StartResult.BUYING
        val phase = if (stagingMarketId != null) AgentPhase.STAGING else AgentPhase.OFFLOADING
        val agent = AutoTradeAgent(fleet.id, phase, CampaignClock.now(), stagingMarketId)
        val orderId = "tih_trade_${Misc.genUID()}"
        val epoch = nextEpoch()
        val status = ActivityText.status(Activity.WaitingToPlan)
        if (!NexBridge.assignAutoTradeTask(fleet, ModSettings.current.behavior.taskTimeLimitDays, status, orderId, epoch)) {
            return StartResult.NOT_A_TASK_GROUP
        }
        agent.orderId = orderId
        agent.assignmentEpoch = epoch
        agent.carrierEpoch = NexBridge.carrierEpoch(fleet, epoch)
        agent.unshieldedContract = BalancePolicy.unshieldedFleets()
        agent.markLotLedgerMigrated()
        adopt(fleet, agent, intel = null)
        // Lock a fresh reserve snapshot when auto-trade begins a run.
        budgetFloorDirty = true
        return StartResult.STARTED
    }

    /** Registers an agent, e.g. one migrated from a v1 save. A new intel entry is created when [intel] is null. */
    fun adopt(fleet: CampaignFleetAPI, agent: AutoTradeAgent, intel: AutoTradeIntel?) {
        agents[fleet.id] = agent
        fleet.memoryWithoutUpdate.set(MEM_TRADING, true)
        val mode = dutyModeFor(agent)
        agent.unshieldedContract = mode == DutyMode.UNSHIELDED
        FleetDutyPolicy.reconcile(fleet, mode, holdsOurTask = true)
        CombatReconciler.get().trackFleet(fleet, NexBridge.groupId(fleet), agent.carrierEpoch, agent.unshieldedContract)
        val entry = intel ?: AutoTradeIntel(fleet.id, fleet.name)
        intels[fleet.id] = entry
        val manager = Global.getSector().intelManager
        if (!manager.hasIntel(entry)) manager.addIntel(entry, true)
    }

    /**
     * Hands a task group that was away on other business back to its auto-trade agent, which carries on
     * where it left off. [releasingOrderId] excludes solely the single order currently handing ownership
     * back (M01) while still rejecting any third-party holder.
     */
    fun resume(
        fleet: CampaignFleetAPI,
        releasingOrderId: String? = null,
        releasingEpoch: String? = null,
    ): Boolean {
        val agent = agents[fleet.id] ?: return false
        if (CombatReconciler.get().isFrozen(fleet.id) || !FleetDutyPolicy.canModifyAssignments(fleet)) return false
        if (Logistics.blocksAutoTradeResume(fleet.id, releasingOrderId)) return false
        val orderId = agent.orderId ?: "tih_trade_${Misc.genUID()}".also { agent.orderId = it }
        val epoch = nextEpoch()
        val status = ActivityText.status(Activity.WaitingToPlan)
        if (!NexBridge.assignAutoTradeTask(fleet, ModSettings.current.behavior.taskTimeLimitDays, status, orderId, epoch)) return false
        agent.assignmentEpoch = epoch
        agent.carrierEpoch = NexBridge.carrierEpoch(fleet, epoch)
        val mode = dutyModeFor(agent)
        agent.unshieldedContract = mode == DutyMode.UNSHIELDED
        FleetDutyPolicy.reconcile(fleet, mode, holdsOurTask = true)
        CombatReconciler.get().trackFleet(fleet, NexBridge.groupId(fleet), agent.carrierEpoch, agent.unshieldedContract)
        return true
    }

    /** Where [fleet] waits while it finds no trade and once auto-trading stops; null when unset or no longer open to it. */
    fun idleMarket(fleet: CampaignFleetAPI): MarketAPI? =
        Markets.byId(fleet.memoryWithoutUpdate.getString(MEM_IDLE_MARKET))?.takeIf { it.primaryEntity != null && Markets.isTradeable(it, fleet.faction) }

    fun setIdleMarket(fleet: CampaignFleetAPI, market: MarketAPI?) {
        val memory = fleet.memoryWithoutUpdate
        if (market == null) memory.unset(MEM_IDLE_MARKET) else memory.set(MEM_IDLE_MARKET, market.id)
    }

    fun allowsBlackMarkets(fleet: CampaignFleetAPI): Boolean = fleet.memoryWithoutUpdate.getBoolean(MEM_BLACK_MARKETS)

    fun setBlackMarkets(fleet: CampaignFleetAPI, allowed: Boolean) {
        val memory = fleet.memoryWithoutUpdate
        if (allowed) memory.set(MEM_BLACK_MARKETS, true) else memory.unset(MEM_BLACK_MARKETS)
    }

    fun stop(fleetId: String, reason: StopReason, forceAfterReconcile: Boolean = false) {
        val agent = agents[fleetId] ?: return
        val fleet = Fleets.byId(fleetId)
        // Never remove agent/listener or mutate Nex tasks mid-battle/fleeing; defer stop until after reconciliation (M07).
        if (!forceAfterReconcile &&
            (CombatReconciler.get().isFrozen(fleetId) ||
                (fleet != null && (fleet.battle != null || (reason.playerOrdered && !FleetDutyPolicy.canModifyAssignments(fleet)))))
        ) {
            if (reason.playerOrdered) agent.setManagedPause(AutoTradeAgent.PAUSE_STOP_PENDING)
            log.info("Auto-trade stop deferred for $fleetId until combat reconciliation completes (reason=$reason)")
            return
        }
        agents.remove(fleetId)
        agent.stop(runtime().ledger)
        val hasOpenLots = lotLedger.hasOpenFor(fleetId)
        if (fleet != null) {
            fleet.memoryWithoutUpdate.unset(MEM_TRADING)
            // A group away carrying a loot dispatch or buying keeps that task and its safety; the dispatch or
            // order releases it afterwards.
            val busy = LootDispatchManager.get().isCarrying(fleet.id) || Logistics.holds(fleet.id)
            if (!busy) {
                FleetDutyPolicy.release(fleet, hasOurTaskOrLegacyOwnership = true)
                // Keep combat listener alive while stopped fleet still holds open lots so destruction settles I* (M02).
                if (!hasOpenLots) TIHCombatListener.retireAll(fleet)
            }
            if (reason.playerOrdered &&
                FleetDutyPolicy.canModifyAssignments(fleet) &&
                NexBridge.holdsAutoTradeTask(fleet, agent.orderId, agent.assignmentEpoch.takeIf { it > 0 })
            ) {
                fleet.clearAssignments()
                // A procurement or transfer waiting for the group's holds sets off now instead.
                if (!Logistics.takeOverWaiting(fleet)) {
                    NexBridge.releaseToOrbit(fleet, (idleMarket(fleet) ?: Markets.nearest(fleet))?.primaryEntity, agent.orderId, agent.assignmentEpoch.takeIf { it > 0 })
                }
            }
        }
        intels.remove(fleetId)?.markStopped(reason.textKey)
        log.info("Auto-trade stopped for $fleetId: $reason (openLotsRetained=$hasOpenLots)")
    }

    override fun advance(amount: Float) {
        // Freeze checks, listener cleanup, duty leases and local combat write-offs run outside Economy.busy().
        CombatReconciler.get().reconcileIfDirty()
        if (Economy.busy()) return
        migrateLegacyLotsIfNeeded()
        val rt = runtime()
        rt.interval.advance(Misc.getDays(amount))
        if (!rt.interval.intervalElapsed()) return

        val settings = ModSettings.current
        for (agent in rt.coordinator.inPlanningOrder()) {
            val fleet = Fleets.byId(agent.fleetId)
            if (fleet == null) {
                CombatReconciler.get().handleMissingFleet(agent.fleetId, agent.carrierEpoch?.substringBefore('|'), agent.carrierEpoch)
                continue
            }
            if (CombatReconciler.get().isFrozen(fleet.id)) continue
            if (agent.pausedReason == AutoTradeAgent.PAUSE_STOP_PENDING && FleetDutyPolicy.canModifyAssignments(fleet)) {
                stop(agent.fleetId, StopReason.PLAYER)
                continue
            }
            // Away carrying a loot dispatch or on a procurement or transfer order, which hands the group back through resume().
            if (LootDispatchManager.get().isCarrying(fleet.id) || Logistics.holds(fleet.id)) continue
            if (!FleetDutyPolicy.canModifyAssignments(fleet)) continue
            if (agent.pausedReason == AutoTradeAgent.PAUSE_NEX_REBUILD ||
                agent.pausedReason == AutoTradeAgent.PAUSE_NEX_DISBAND ||
                agent.pausedReason == AutoTradeAgent.PAUSE_STOP_PENDING ||
                agent.pausedReason == AutoTradeAgent.PAUSE_MISSING_GRACE ||
                agent.pausedReason == AutoTradeAgent.PAUSE_IN_BATTLE ||
                agent.pausedReason?.startsWith(AutoTradeAgent.PAUSE_RETREAT_PREFIX) == true
            ) {
                continue
            }
            if (!CarrierIdentity.matchesFleet(agent.carrierEpoch, fleet.id) ||
                !NexBridge.holdsAutoTradeTask(fleet, agent.orderId, agent.assignmentEpoch.takeIf { it > 0 })
            ) {
                NexBridge.logTaskReplacement(fleet, "AutoTradeTask", agent.orderId, agent.assignmentEpoch, agent.carrierEpoch)
                stop(agent.fleetId, StopReason.TASK_REPLACED)
                continue
            }
            if (agent.pausedReason?.startsWith("external_unknown:") == true) continue
            val mode = dutyModeFor(agent)
            agent.unshieldedContract = mode == DutyMode.UNSHIELDED
            FleetDutyPolicy.reconcile(fleet, mode, holdsOurTask = true)
            val context = AgentContext(
                clock = CampaignClock,
                settings = settings,
                markets = StarsectorTradeMarkets.forFaction(fleet.faction),
                ledger = rt.ledger,
                coordinator = rt.coordinator,
                events = { f, event ->
                    if (event is AgentEvent.Paused) notifyPaused(f.name, event.reason) else rt.notifications.emit(f, event)
                },
                diagnosticsLog = { f, d -> log.info("${f.name}: no route; $d") },
                windDown = Logistics.waitsFor(fleet.id),
                allowBlackMarkets = allowsBlackMarkets(fleet),
            )
            val started = System.nanoTime()
            try {
                agent.tick(StarsectorTradeFleet(fleet), context)
                val millis = (System.nanoTime() - started) / 1_000_000
                if (millis >= SLOW_TICK_MILLIS) log.info("${fleet.name}: update took $millis ms (now ${agent.phase})")
            } catch (e: RuntimeException) {
                // One broken fleet must not stop the others or crash the campaign.
                log.error("Auto-trade tick failed for ${fleet.name} in $agent", e)
            }
        }
        reportIfDue(settings.notifications.summaryDays)
    }

    // --- combat reconciliation hooks -----------------------------------------------------------

    fun pauseForDisband(fleetId: String) {
        val agent = agents[fleetId] ?: return
        if (agent.pausedReason == AutoTradeAgent.PAUSE_NEX_DISBAND) return
        agent.setManagedPause(AutoTradeAgent.PAUSE_NEX_DISBAND)
        log.info("Auto-trade frozen while Nex DISBAND is en route on $fleetId")
    }

    fun resumeFromDisband(fleetId: String) {
        val agent = agents[fleetId] ?: return
        if (agent.pausedReason == AutoTradeAgent.PAUSE_NEX_DISBAND) agent.clearPause()
    }

    fun pauseForRebuild(fleetId: String) {
        val agent = agents[fleetId] ?: return
        if (agent.pausedReason == AutoTradeAgent.PAUSE_NEX_REBUILD) return
        agent.setManagedPause(AutoTradeAgent.PAUSE_NEX_REBUILD)
        log.info("Auto-trade paused for Nex rebuild/resupply on $fleetId")
    }

    fun resumeFromRebuild(fleetId: String) {
        val agent = agents[fleetId] ?: return
        if (agent.pausedReason == AutoTradeAgent.PAUSE_NEX_REBUILD) agent.clearPause()
    }

    fun pauseForMissingGrace(fleetId: String) {
        val agent = agents[fleetId] ?: return
        if (agent.pausedReason == AutoTradeAgent.PAUSE_MISSING_GRACE) return
        agent.setManagedPause(AutoTradeAgent.PAUSE_MISSING_GRACE)
    }

    fun resumeFromMissingGrace(fleetId: String) {
        val agent = agents[fleetId] ?: return
        if (agent.pausedReason == AutoTradeAgent.PAUSE_MISSING_GRACE) agent.clearPause()
    }

    fun pauseForRetreat(fleetId: String, reasonCode: String, portId: String) {
        val agent = agents[fleetId] ?: return
        agent.setManagedPause(reasonCode, portId)
    }

    fun resumeFromPause(fleetId: String) {
        agents[fleetId]?.clearPause()
    }

    /** Acknowledges an external_unknown trade report without replaying the transaction (M11). */
    fun acknowledgeExternalUnknown(fleetId: String) {
        agents[fleetId]?.acknowledgeExternalUnknown()
    }

    /** Writes off only the provable net cargo shortfall after surviving combat, idempotently per incident and lot. */
    fun applySurvivingLoss(fleet: CampaignFleetAPI, incidentId: String, combatLedger: CombatIncidentLedger): Boolean {
        val openLots = lotLedger.openFor(fleet.id)
        if (openLots.isEmpty()) return false
        val cargo = Fleets.cargo(fleet)
        var anyLoss = false
        val byCommodity = openLots.groupBy { it.commodityId }
        for ((commodityId, lots) in byCommodity) {
            val expected = lots.sumOf { it.qtyOpen }.toFloat()
            val remaining = cargo.getCommodityQuantity(commodityId)
            val shortfall = CombatResolutionRules.netShortfall(expected, remaining).toInt()
            if (shortfall <= 0) continue
            var toWriteOff = shortfall
            for (lot in lots.sortedBy { it.legSerial }) {
                if (toWriteOff <= 0) break
                val lotKey = "${lot.orderId}:${lot.legSerial}:${lot.commodityId}"
                if (!combatLedger.claimWriteOff(incidentId, lotKey)) continue
                val slice = lot.consume(minOf(toWriteOff, lot.qtyOpen))
                if (slice.quantity <= 0) continue
                toWriteOff -= slice.quantity
                anyLoss = true
                // Keep in-transit PlannedLeg synchronized with lot write-off so replacements cannot wash into unmatchedRev (M10).
                agents[fleet.id]?.applySurvivingCargoLoss(lot.commodityId, slice.quantity, slice.cost.toFloat())
                when (lot.fundingKind) {
                    FundingKind.PREPAID_MONTHLY -> runtime().ledger.recordPrepaidLoss(fleet.id, slice.cost)
                    FundingKind.LEGACY_ACCOUNT -> runtime().ledger.recordLegacyAccountLoss(fleet.id, slice.cost)
                    FundingKind.LEGACY_CASH -> Unit
                }
                combatLedger.recordReceipt(
                    CombatLossReceipt(
                        incidentId = incidentId,
                        lotOrLineId = lotKey,
                        orderId = lot.orderId,
                        commodityOrShipId = lot.commodityId,
                        quantity = slice.quantity.toFloat(),
                        cost = slice.cost,
                        timestamp = CampaignClock.now(),
                        isShip = false,
                        groupId = lot.groupId,
                        carrierEpoch = lot.carrierEpoch,
                    ),
                )
            }
        }
        return anyLoss
    }

    /**
     * Confirms total destruction: idempotently writes off all open lots once (even if the fleet was
     * stopped and its agent already removed — M02) and stops any active agent.
     */
    fun settleConfirmedDestroyed(fleetId: String, incidentId: String, combatLedger: CombatIncidentLedger) {
        val hasAgent = agents.containsKey(fleetId)
        val openLots = lotLedger.openFor(fleetId)
        if (!hasAgent && openLots.isEmpty()) return
        for (lot in openLots) {
            val lotKey = "${lot.orderId}:${lot.legSerial}:${lot.commodityId}:${lot.lotSeq}"
            if (!combatLedger.claimWriteOff(incidentId, lotKey)) continue
            val slice = lot.consume(lot.qtyOpen)
            if (slice.quantity <= 0) continue
            when (lot.fundingKind) {
                FundingKind.PREPAID_MONTHLY -> runtime().ledger.recordPrepaidLoss(fleetId, slice.cost)
                FundingKind.LEGACY_ACCOUNT -> runtime().ledger.recordLegacyAccountLoss(fleetId, slice.cost)
                FundingKind.LEGACY_CASH -> Unit
            }
            combatLedger.recordReceipt(
                CombatLossReceipt(
                    incidentId = incidentId,
                    lotOrLineId = lotKey,
                    orderId = lot.orderId,
                    commodityOrShipId = lot.commodityId,
                    quantity = slice.quantity.toFloat(),
                    cost = slice.cost,
                    timestamp = CampaignClock.now(),
                    isShip = false,
                    groupId = lot.groupId,
                    carrierEpoch = lot.carrierEpoch,
                ),
            )
        }
        lotLedger.closeByKind(fleetId, FundingKind.PREPAID_MONTHLY)
        lotLedger.closeByKind(fleetId, FundingKind.LEGACY_ACCOUNT)
        lotLedger.closeByKind(fleetId, FundingKind.LEGACY_CASH)
        if (hasAgent) stop(fleetId, StopReason.FLEET_LOST, forceAfterReconcile = true)
    }

    /**
     * Nexerelin `disband()` already copied cargo to the player fleet: never book a total loss or duplicate cargo.
     * Prepaid lots leave automatic accounting as an asset transfer to the player; legacy account lots settle owed principal.
     * Also closes open lots belonging to already-stopped fleets (M02).
     */
    fun settleNexDisbanded(fleetId: String) {
        val agent = agents[fleetId]
        val hasLots = lotLedger.hasOpenFor(fleetId)
        if (agent == null && !hasLots) return
        for (lot in lotLedger.closeByKind(fleetId, FundingKind.PREPAID_MONTHLY)) {
            log.info("Nex disband transferred prepaid lot ${lot.orderId} ${lot.commodityId} x${lot.qtyOpen} to player (no loss booked).")
        }
        val legacyOwed = lotLedger.closeByKind(fleetId, FundingKind.LEGACY_ACCOUNT).sumOf { it.costOpen }
        if (legacyOwed > 0L) runtime().ledger.recordLegacyAccountLoss(fleetId, legacyOwed)
        lotLedger.closeByKind(fleetId, FundingKind.LEGACY_CASH)
        if (agent != null && !agent.usesLotLedger && agent.legacyCostOnAccount && agent.cargoCost > 0f) {
            runtime().ledger.recordLegacyAccountLoss(fleetId, Math.round(agent.cargoCost).toLong())
        }
        if (agent != null) stop(fleetId, StopReason.TASK_REPLACED, forceAfterReconcile = true)
    }

    /** Same group id rebuilt a brand-new entity: stop the old agent without reviving old lots onto the new fleet. */
    fun settleEntityReplaced(fleetId: String, incidentId: String, combatLedger: CombatIncidentLedger) {
        if (!agents.containsKey(fleetId) && !lotLedger.hasOpenFor(fleetId)) return
        settleConfirmedDestroyed(fleetId, incidentId, combatLedger)
    }

    /**
     * Unknown disappearance outlasted the 2-day grace window: settles every open LEGACY_ACCOUNT lot
     * using a per-lot unique key and removes each lot strictly AFTER booking succeeds (M02, M23).
     */
    fun settleMissingExpired(fleetId: String, incidentId: String, combatLedger: CombatIncidentLedger) {
        val agent = agents[fleetId]
        val hasLots = lotLedger.hasOpenFor(fleetId)
        if (agent == null && !hasLots) return
        log.warn("Auto-trade fleet $fleetId remained missing past grace window (incident=$incidentId); settling open lots.")
        if (agent != null) {
            val message = MessageIntel(Text.get("combat.notify.missingExpiredTitle"), Misc.getNegativeHighlightColor())
            Text.line(message, "combat.notify.missingExpired", listOf((intels[fleetId]?.fleetName ?: fleetId) to Misc.getHighlightColor()))
            message.icon = TradeNotifications.ICON
            message.sound = "ui_intel_log_update"
            Text.notify(message, null)
        }
        if (hasLots) {
            settleLegacyAccountExpired(
                fleetId = fleetId,
                incidentId = incidentId,
                lotLedger = lotLedger,
                combatLedger = combatLedger,
                recordLoss = { owed -> runtime().ledger.recordLegacyAccountLoss(fleetId, owed) },
            )
            lotLedger.closeByKind(fleetId, FundingKind.LEGACY_CASH)
        }
        if (agent != null) stop(fleetId, StopReason.FLEET_LOST, forceAfterReconcile = true)
    }

    private fun notifyPaused(fleetName: String, reason: String) {
        val external = reason.startsWith("external_unknown:")
        val titleKey = if (external) "notify.autoTradePausedTitle" else "notify.autoTradePausedHoldTitle"
        val bodyKey = if (external) "notify.autoTradePaused" else "notify.autoTradePausedHold"
        val message = MessageIntel(Text.get(titleKey), Misc.getNegativeHighlightColor())
        Text.line(message, bodyKey, listOf(fleetName to Misc.getHighlightColor()))
        message.icon = TradeNotifications.ICON
        message.sound = "ui_intel_log_update"
        Text.notify(message, null)
    }

    private fun reportIfDue(periodDays: Float) {
        if (periodDays <= 0f) return
        if (lastSummaryAt == NEVER) {
            lastSummaryAt = CampaignClock.now()
            return
        }
        if (CampaignClock.daysSince(lastSummaryAt) < periodDays) return
        val summary = TradeSummary.of(agents.values, lastSummaryAt, CampaignClock)
        lastSummaryAt = CampaignClock.now()
        if (summary.fleets > 0) runtime().notifications.summary(summary, periodDays)
    }

    override fun isDone(): Boolean = false

    override fun runWhilePaused(): Boolean = false

    @Suppress("SENSELESS_COMPARISON")
    private fun readResolve(): Any {
        if (agents == null) agents = LinkedHashMap()
        if (intels == null) intels = HashMap()
        if (lotLedger == null) lotLedger = LotLedger()
        if (lastSummaryAt == 0L) lastSummaryAt = NEVER // absent from saves made before the field existed
        return this
    }

    companion object {
        private const val serialVersionUID = 1L
        internal const val PERSIST_KEY = "tih_auto_trade_manager"

        /** Three-state legacy cargo classification for migration after SaveMigrationV1. */
        internal fun classifyLegacyCargo(
            phase: AgentPhase,
            hasLeg: Boolean,
            cargoCost: Float,
            lotsEmpty: Boolean,
            costOnAccount: Boolean,
        ): FundingKind? {
            if (phase != AgentPhase.TO_DEST || !hasLeg || cargoCost <= 0f || lotsEmpty) return null
            return if (costOnAccount) FundingKind.LEGACY_ACCOUNT else FundingKind.LEGACY_CASH
        }

        /**
         * Settles every open [FundingKind.LEGACY_ACCOUNT] lot for an expired missing fleet (M23).
         * Uses a unique key per lot (`orderId:legSerial:commodityId:receiptId:ordinal:expired`) so
         * multi-commodity legs and split lots never collide, and removes each lot strictly AFTER
         * [recordLoss] succeeds so a failure leaves unsettled lots intact for retry.
         */
        internal fun settleLegacyAccountExpired(
            fleetId: String,
            incidentId: String,
            lotLedger: LotLedger,
            combatLedger: CombatIncidentLedger,
            recordLoss: (Long) -> Unit,
        ): Long {
            val openLegacy = lotLedger.openFor(fleetId)
                .filter { it.fundingKind == FundingKind.LEGACY_ACCOUNT }
                .sortedWith(compareBy({ it.orderId }, { it.legSerial }, { it.commodityId }, { it.lotSeq }))
            var totalSettled = 0L
            for (lot in openLegacy) {
                val writeOffKey = "${lot.orderId}:${lot.legSerial}:${lot.commodityId}:${lot.lotSeq}:expired"
                if (combatLedger.hasApplied(incidentId, writeOffKey)) {
                    lotLedger.removeOne(lot)
                    continue
                }
                val owed = lot.costOpen
                if (owed > 0L) {
                    recordLoss(owed)
                    totalSettled += owed
                }
                combatLedger.claimWriteOff(incidentId, writeOffKey)
                lotLedger.removeOne(lot)
            }
            return totalSettled
        }

        /** Locks the first full charging month once; never defers an existing anchor on reload. */
        internal fun resolveOperatingFeeStartPeriod(existing: String?, currentPeriodId: String, newGame: Boolean): String {
            if (!existing.isNullOrBlank()) return existing
            return if (newGame) currentPeriodId else NetworkOperatingFee.nextFullPeriod(currentPeriodId)
        }

        /** Fleet memory flag; rules.csv picks the auto-trade option's tooltip by it. The v1 key is kept. */
        const val MEM_TRADING = "\$tih_trading"

        /** Fleet memory: the id of the market set as the task group's idle location. Outlives auto-trading. */
        const val MEM_IDLE_MARKET = "\$tih_idle_market"

        private const val MEM_BLACK_MARKETS = "\$tih_auto_trade_black_markets"

        /** Updates at least this slow are logged; route planning is the expensive part. */
        private const val SLOW_TICK_MILLIS = 20L
        private const val TICK_MIN_DAYS = 0.25f
        private const val TICK_MAX_DAYS = 0.35f
        private val log = Global.getLogger(AutoTradeManager::class.java)

        /** The sector's manager, created on first use. */
        fun get(): AutoTradeManager {
            val data = Global.getSector().persistentData
            return data[PERSIST_KEY] as? AutoTradeManager ?: AutoTradeManager().also { data[PERSIST_KEY] = it }
        }

        /** Makes sure the manager runs; call once per game load. */
        fun install() {
            val sector = Global.getSector()
            if (!sector.hasScript(AutoTradeManager::class.java)) sector.addScript(get())
        }
    }
}
