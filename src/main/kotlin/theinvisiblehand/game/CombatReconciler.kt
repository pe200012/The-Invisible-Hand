package theinvisiblehand.game

import com.fs.starfarer.api.EveryFrameScript
import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.CampaignFleetAPI
import com.fs.starfarer.api.campaign.econ.MarketAPI
import com.fs.starfarer.api.impl.campaign.ids.Conditions
import com.fs.starfarer.api.impl.campaign.intel.MessageIntel
import com.fs.starfarer.api.util.IntervalUtil
import com.fs.starfarer.api.util.Misc
import theinvisiblehand.autotrade.AutoTradeManager
import theinvisiblehand.autotrade.TradeNotifications
import theinvisiblehand.core.combat.CombatIncidentLedger
import theinvisiblehand.core.combat.CombatOutcome
import theinvisiblehand.core.combat.CombatResolutionInput
import theinvisiblehand.core.combat.CombatResolutionRules
import theinvisiblehand.core.combat.DespawnKind
import theinvisiblehand.core.combat.PendingCombatIncident
import theinvisiblehand.core.logistics.DutyMode
import theinvisiblehand.core.logistics.FleetDutyRules
import theinvisiblehand.core.logistics.FleetHealthSnapshot
import theinvisiblehand.core.logistics.RetreatReason
import theinvisiblehand.core.time.NEVER
import theinvisiblehand.dispatch.LootDispatchManager
import theinvisiblehand.procurement.ProcurementManager
import theinvisiblehand.text.Text
import theinvisiblehand.transfer.TransferManager
import java.io.Serializable

/**
 * Pure metadata tracked per managed fleet so replacement entities, Nex disband() and missing fleets
 * can be reconciled without storing any Starsector object references. Saved: never rename or move.
 */
class TrackedFleetMeta(
    val fleetId: String,
    var groupId: String?,
    var carrierEpoch: String?,
    var unshieldedContract: Boolean,
    var lastKnownSystemId: String? = null,
    var lastSeenCargo: HashMap<String, Float> = HashMap(),
) : Serializable {
    @Suppress("SENSELESS_COMPARISON")
    private fun readResolve(): Any {
        if (lastSeenCargo == null) lastSeenCargo = HashMap()
        return this
    }

    companion object {
        private const val serialVersionUID = 1L
    }
}

/**
 * Unified campaign-thread combat reconciler, listener-cleanup coordinator and duty-flag lease keeper.
 *
 * Intentionally runs **outside** `Economy.busy()` so battle freezes, local accounting write-offs,
 * deferred listener removal and short-lived `FLEET_BUSY` leases never stall during LTV economy ticks.
 * Never performs market writes or calls `TradeBooks.report`. Saved: never rename or move this class.
 */
class CombatReconciler private constructor() : EveryFrameScript, Serializable {

    private var ledger: CombatIncidentLedger = CombatIncidentLedger()
    private var tracked: HashMap<String, TrackedFleetMeta> = HashMap()
    private var lastReconcileAt: Long = NEVER

    @Transient
    private var interval: IntervalUtil? = null

    @Transient
    private var retiredCleanupFleets: HashSet<String>? = null

    @Transient
    private var reconciling: Boolean = false

    fun ledger(): CombatIncidentLedger = ledger

    fun isFrozen(fleetId: String?): Boolean {
        if (fleetId.isNullOrEmpty()) return false
        if (Fleets.byId(fleetId)?.battle != null) return true
        if (ledger.pending.values.any { !it.resolved && it.fleetId == fleetId }) return true
        return false
    }

    fun defeatWarningFor(fleetId: String, systemId: String?): Boolean =
        ledger.defeatWarningFor(fleetId, systemId, CampaignClock::daysSince) != null

    fun quarantinedQuantity(fleetId: String, commodityId: String): Float =
        ledger.quarantinedQuantity(fleetId, TIHCombatListener.encodeKey("COMMODITY", commodityId, null))

    fun trackFleet(
        fleet: CampaignFleetAPI,
        groupId: String?,
        carrierEpoch: String?,
        unshieldedContract: Boolean,
        expectedGoods: Map<String, Float> = emptyMap(),
    ) {
        val meta = tracked.getOrPut(fleet.id) {
            TrackedFleetMeta(fleet.id, groupId, carrierEpoch, unshieldedContract)
        }
        if (groupId != null) meta.groupId = groupId
        if (carrierEpoch != null) meta.carrierEpoch = carrierEpoch
        meta.unshieldedContract = unshieldedContract
        fleet.starSystem?.id?.let { meta.lastKnownSystemId = it }
        if (expectedGoods.isNotEmpty()) {
            meta.lastSeenCargo.clear()
            meta.lastSeenCargo.putAll(expectedGoods)
        }
        TIHCombatListener.ensureRegistered(fleet, carrierEpoch)
    }

    fun untrackFleetIfIdle(fleet: CampaignFleetAPI) {
        val active = isManagedAnywhere(fleet.id)
        if (active) return
        tracked.remove(fleet.id)
        TIHCombatListener.retireAll(fleet)
    }

    fun scheduleRetiredCleanup(fleetId: String) {
        val set = retiredCleanupFleets ?: HashSet<String>().also { retiredCleanupFleets = it }
        set += fleetId
    }

    /** Callback entry from [TIHCombatListener.reportBattleOccurred]: only marks dirty and snapshots facts. */
    fun onBattleOccurred(
        fleetId: String,
        groupId: String?,
        carrierEpoch: String?,
        shipLossObserved: Boolean,
        lostMemberIds: Collection<String>,
        currentCargo: Map<String, Float>,
        systemId: String?,
    ) {
        val meta = tracked[fleetId]
        val expected = collectExpectedGoods(fleetId).ifEmpty { meta?.lastSeenCargo.orEmpty() }
        ledger.recordBattle(
            fleetId = fleetId,
            groupId = groupId ?: meta?.groupId,
            carrierEpoch = carrierEpoch ?: meta?.carrierEpoch,
            now = CampaignClock.now(),
            shipLossObserved = shipLossObserved,
            lostMemberIds = lostMemberIds,
            expectedGoods = expected,
            preBattleCargo = meta?.lastSeenCargo.orEmpty(),
            systemId = systemId ?: meta?.lastKnownSystemId,
        )
        if (meta != null && currentCargo.isNotEmpty() && !shipLossObserved) {
            meta.lastSeenCargo.clear()
            meta.lastSeenCargo.putAll(currentCargo)
        }
    }

    /** Callback entry from [TIHCombatListener.reportFleetDespawnedToListener]: only marks dirty and records reason. */
    fun onFleetDespawned(
        fleetId: String,
        groupId: String?,
        carrierEpoch: String?,
        despawnKind: DespawnKind,
        currentCargo: Map<String, Float>,
        systemId: String?,
    ) {
        val meta = tracked[fleetId]
        val expected = collectExpectedGoods(fleetId).ifEmpty { meta?.lastSeenCargo.orEmpty() }
        val inc = ledger.recordDespawn(
            fleetId = fleetId,
            groupId = groupId ?: meta?.groupId,
            carrierEpoch = carrierEpoch ?: meta?.carrierEpoch,
            now = CampaignClock.now(),
            despawnKind = despawnKind,
            expectedGoods = expected,
            preBattleCargo = meta?.lastSeenCargo.orEmpty(),
            systemId = systemId ?: meta?.lastKnownSystemId,
        )
        if (currentCargo.isNotEmpty() && inc.preBattleCargo.isEmpty()) {
            inc.preBattleCargo.putAll(currentCargo)
        }
    }

    /**
     * Called by any of the four managers instead of killing an order on a single `Fleets.byId == null`.
     * Registers or advances a pending incident so Nex disband, group replacement and 2-day unknown-missing
     * grace are always respected.
     */
    fun handleMissingFleet(fleetId: String, groupId: String?, carrierEpoch: String?) {
        val meta = tracked[fleetId]
        val resolvedGroup = groupId ?: meta?.groupId
        val resolvedEpoch = carrierEpoch ?: meta?.carrierEpoch
        val inc = ledger.getOrCreateActive(
            fleetId = fleetId,
            groupId = resolvedGroup,
            carrierEpoch = resolvedEpoch,
            now = CampaignClock.now(),
            expectedGoods = collectExpectedGoods(fleetId).ifEmpty { meta?.lastSeenCargo.orEmpty() },
            systemId = meta?.lastKnownSystemId,
        )
        if (inc.missingSince == NEVER) inc.missingSince = CampaignClock.now()
        reconcileIncident(inc)
    }

    /** Ensures listeners are deduplicated and duty flags are reconciled on every save load. */
    fun ensureListenersOnLoad() {
        for (info in collectActiveFleets()) {
            val fleet = Fleets.byId(info.fleetId) ?: continue
            trackFleet(fleet, info.groupId ?: NexBridge.groupId(fleet), info.carrierEpoch, info.unshielded)
            val mode = if (info.unshielded) DutyMode.UNSHIELDED else DutyMode.SHIELDED
            FleetDutyPolicy.reconcile(fleet, mode, holdsOurTask = true)
            scheduleRetiredCleanup(fleet.id)
        }
        cleanupRetiredListeners()
        reconcileNow()
    }

    /** Player action clearing a retreat/repair or external-unknown pause so commercial duty resumes. */
    fun resumeFromPause(fleetId: String) {
        AutoTradeManager.get().resumeFromPause(fleetId)
        LootDispatchManager.get().resumeFromPause(fleetId)
        ProcurementManager.get().resumeFromPause(fleetId)
        TransferManager.get().resumeFromPause(fleetId)
        val fleet = Fleets.byId(fleetId) ?: return
        val unshielded = isUnshieldedContract(fleetId)
        FleetDutyPolicy.reconcile(fleet, if (unshielded) DutyMode.UNSHIELDED else DutyMode.SHIELDED)
    }

    override fun advance(amount: Float) {
        val hasDirty = ledger.pending.values.any { !it.resolved }
        val tick = interval ?: IntervalUtil(TICK_MIN_DAYS, TICK_MAX_DAYS).also { interval = it }
        tick.advance(Misc.getDays(amount))
        if (!hasDirty && !tick.intervalElapsed()) return
        reconcileNow()
    }

    /** Runs listener cleanup, active lease refresh, rebuild detection and pending combat resolution. */
    fun reconcileNow() {
        if (reconciling) return
        reconciling = true
        try {
            cleanupRetiredListeners()
            ledger.pruneExpiredWarnings(CampaignClock::daysSince)
            syncActiveFleetsAndLeases()
            for (inc in ledger.pending.values.filter { !it.resolved }.toList()) {
                try {
                    reconcileIncident(inc)
                } catch (e: RuntimeException) {
                    log.error("Combat incident reconciliation failed for ${inc.incidentId} (fleet=${inc.fleetId})", e)
                }
            }
            lastReconcileAt = CampaignClock.now()
        } finally {
            reconciling = false
        }
    }

    private fun cleanupRetiredListeners() {
        val set = retiredCleanupFleets ?: return
        if (set.isEmpty()) return
        for (fleetId in set.toList()) {
            Fleets.byId(fleetId)?.let { TIHCombatListener.removeRetired(it) }
            set.remove(fleetId)
        }
    }

    private fun syncActiveFleetsAndLeases() {
        val now = CampaignClock.now()
        for (info in collectActiveFleets()) {
            val fleet = Fleets.byId(info.fleetId)
            if (fleet == null) {
                if (ledger.activeFor(info.fleetId, info.carrierEpoch) == null) {
                    handleMissingFleet(info.fleetId, info.groupId, info.carrierEpoch)
                }
                continue
            }
            val groupId = info.groupId ?: NexBridge.groupId(fleet)
            trackFleet(fleet, groupId, info.carrierEpoch, info.unshielded)
            // Capture an active battle even if no callback fired yet.
            if (fleet.battle != null) {
                ledger.getOrCreateActive(
                    fleetId = fleet.id,
                    groupId = groupId,
                    carrierEpoch = info.carrierEpoch,
                    now = now,
                    expectedGoods = collectExpectedGoods(fleet.id),
                    systemId = fleet.starSystem?.id,
                )
                continue
            }
            // Release any missing-grace pause once the fleet is confirmed alive again.
            resumeMissingGraceIfAlive(fleet.id)
            if (NexBridge.isRebuildOrRepairOrder(fleet)) {
                pauseForRebuild(fleet.id)
                continue
            } else {
                resumeFromRebuild(fleet.id)
            }
            // Keep duty flags reconciled and leases renewed independently of Economy.busy() (never touch stopped lots-only fleets).
            if (!info.lotsOnly && !isPausedForRetreat(fleet.id)) {
                val mode = if (info.unshielded) DutyMode.UNSHIELDED else DutyMode.SHIELDED
                FleetDutyPolicy.reconcile(fleet, mode, holdsOurTask = true)
            }
        }
    }

    private fun reconcileIncident(inc: PendingCombatIncident) {
        val now = CampaignClock.now()
        val rawEntity = Global.getSector().getEntityById(inc.fleetId) as? CampaignFleetAPI ?: Fleets.byId(inc.fleetId)
        val entityAlive = rawEntity != null && rawEntity.isAlive && !rawEntity.isExpired
        val hasMembers = rawEntity?.fleetData?.membersListCopy?.isNotEmpty() == true
        val isDespawning = rawEntity?.isDespawning == true
        val inBattle = rawEntity?.battle != null
        val isNexDisband = NexBridge.isGroupDisbanded(inc.groupId, inc.fleetId) &&
            (inc.despawnKind == DespawnKind.REACHED_DESTINATION || !entityAlive || rawEntity?.let { NexBridge.isDisbandingTask(it) } == true)
        val isNexRebuild = entityAlive && NexBridge.isRebuildOrRepairOrder(rawEntity)
        val replacement = NexBridge.findActiveFleetByGroupId(inc.groupId)?.takeIf { it.id != inc.fleetId }
        val groupIdMatchesNewEntity = replacement != null && !entityAlive
        if (!entityAlive && !isNexDisband && inc.missingSince == NEVER) {
            inc.missingSince = now
        }
        val missingDays = if (inc.missingSince != NEVER) CampaignClock.daysSince(inc.missingSince) else 0f

        val outcome = CombatResolutionRules.decide(
            CombatResolutionInput(
                inBattle = inBattle,
                isNexDisband = isNexDisband,
                entityAlive = entityAlive,
                isDespawning = isDespawning,
                hasMembers = hasMembers,
                isNexRebuildOrRepair = isNexRebuild,
                groupIdMatchesNewEntity = groupIdMatchesNewEntity,
                battleReported = inc.battleReported,
                despawnReported = inc.despawnReported,
                despawnKind = inc.despawnKind,
                shipLossObserved = inc.shipLossObserved,
                missingDays = missingDays,
            ),
        )
        log.info("Reconciling ${inc.incidentId} fleet=${inc.fleetId} outcome=$outcome despawn=${inc.despawnKind} missingDays=$missingDays")
        when (outcome) {
            CombatOutcome.NONE -> ledger.resolve(inc, outcome)
            CombatOutcome.IN_BATTLE -> Unit
            CombatOutcome.NEX_DISBANDED -> {
                AutoTradeManager.get().settleNexDisbanded(inc.fleetId)
                LootDispatchManager.get().settleNexDisbanded(inc.fleetId)
                ProcurementManager.get().settleNexDisbanded(inc.fleetId)
                TransferManager.get().settleNexDisbanded(inc.fleetId)
                ledger.resolve(inc, outcome)
                tracked.remove(inc.fleetId)
            }
            CombatOutcome.NEX_REBUILD_TAKEN_OVER -> {
                pauseForRebuild(inc.fleetId)
                if (rawEntity != null && (inc.battleReported || inc.shipLossObserved)) {
                    applySurvivingReconciliation(rawEntity, inc, retreatAfter = false)
                }
                ledger.resolve(inc, outcome)
            }
            CombatOutcome.ENTITY_REPLACED -> {
                AutoTradeManager.get().settleEntityReplaced(inc.fleetId, inc.incidentId, ledger)
                LootDispatchManager.get().settleEntityReplaced(inc.fleetId, inc.incidentId, ledger)
                ProcurementManager.get().settleEntityReplaced(inc.fleetId, inc.incidentId, ledger)
                TransferManager.get().settleEntityReplaced(inc.fleetId, inc.incidentId, ledger)
                ledger.resolve(inc, outcome)
                tracked.remove(inc.fleetId)
            }
            CombatOutcome.SURVIVED_WITH_LOSS -> {
                if (rawEntity != null) {
                    applySurvivingReconciliation(rawEntity, inc, retreatAfter = true)
                }
                ledger.resolve(inc, outcome)
            }
            CombatOutcome.CONFIRMED_DESTROYED -> {
                ledger.recordDefeatWarning(inc.systemId ?: tracked[inc.fleetId]?.lastKnownSystemId, inc.fleetId, now)
                AutoTradeManager.get().settleConfirmedDestroyed(inc.fleetId, inc.incidentId, ledger)
                LootDispatchManager.get().settleConfirmedDestroyed(inc.fleetId, inc.incidentId, ledger)
                ProcurementManager.get().settleConfirmedDestroyed(inc.fleetId, inc.incidentId, ledger)
                TransferManager.get().settleConfirmedDestroyed(inc.fleetId, inc.incidentId, ledger)
                ledger.resolve(inc, outcome)
                tracked.remove(inc.fleetId)
            }
            CombatOutcome.MISSING_GRACE -> {
                pauseForMissingGrace(inc.fleetId)
            }
            CombatOutcome.MISSING_EXPIRED -> {
                AutoTradeManager.get().settleMissingExpired(inc.fleetId, inc.incidentId, ledger)
                LootDispatchManager.get().settleMissingExpired(inc.fleetId, inc.incidentId, ledger)
                ProcurementManager.get().settleMissingExpired(inc.fleetId, inc.incidentId, ledger)
                TransferManager.get().settleMissingExpired(inc.fleetId, inc.incidentId, ledger)
                ledger.resolve(inc, outcome)
                tracked.remove(inc.fleetId)
            }
        }
    }

    private fun applySurvivingReconciliation(fleet: CampaignFleetAPI, inc: PendingCombatIncident, retreatAfter: Boolean) {
        // Refresh all three holds before comparing remaining cargo against expected order goods.
        Fleets.cargo(fleet)
        val systemId = inc.systemId ?: fleet.starSystem?.id
        var anyLoss = inc.shipLossObserved
        if (AutoTradeManager.get().applySurvivingLoss(fleet, inc.incidentId, ledger)) anyLoss = true
        if (LootDispatchManager.get().applySurvivingLoss(fleet, inc.incidentId, ledger)) anyLoss = true
        if (ProcurementManager.get().applySurvivingLoss(fleet, inc.incidentId, ledger)) anyLoss = true
        if (TransferManager.get().applySurvivingLoss(fleet, inc.incidentId, ledger)) anyLoss = true
        // Quarantine non-order loot exceeding pre-battle expectations so auto-offload never washes enemy drops.
        val expectedNow = collectExpectedGoods(fleet.id)
        for (stack in fleet.cargo.stacksCopy) {
            val key = CargoRules.keyOf(stack) ?: continue
            val encoded = TIHCombatListener.encodeKey(key.kind.name, key.id, key.data)
            val expected = expectedNow[encoded] ?: inc.expectedGoods[encoded] ?: 0f
            val excess = CombatResolutionRules.excessLoot(expected, stack.size)
            if (excess > 0.01f && (inc.expectedGoods.isNotEmpty() || expectedNow.isNotEmpty())) {
                ledger.quarantineLoot(fleet.id, encoded, excess)
            }
        }
        if (anyLoss) {
            ledger.recordDefeatWarning(systemId, fleet.id, CampaignClock.now())
        }
        if (retreatAfter) {
            evaluateRetreatAndRepair(fleet, systemId)
        }
    }

    private fun evaluateRetreatAndRepair(fleet: CampaignFleetAPI, defeatSystemId: String?) {
        val members = fleet.fleetData?.membersListCopy.orEmpty()
        if (members.isEmpty()) return
        val avgHull = members.map { it.status?.hullFraction ?: 1f }.average().toFloat()
        val combatMembers = members.filter { !it.isMothballed && !it.isCivilian && it.canBeDeployedForCombat() }
        val avgCrRatio = if (combatMembers.isEmpty()) {
            1f
        } else {
            combatMembers.map {
                val maxCr = maxOf(0.01f, it.repairTracker?.maxCR ?: 1f)
                ((it.repairTracker?.cr ?: 1f) / maxCr).coerceIn(0f, 1f)
            }.average().toFloat()
        }
        val cargo = Fleets.cargo(fleet)
        val neededCargo = cargo.spaceUsed
        val neededFuel = cargo.fuel
        val neededPersonnel = cargo.totalPersonnel.toFloat()
        val reason = FleetDutyRules.needsRetreatAndRepair(
            FleetHealthSnapshot(
                averageHullFraction = avgHull,
                avgCombatCrRatio = avgCrRatio,
                remainingCargoCapacity = cargo.maxCapacity,
                remainingFuelCapacity = cargo.maxFuel,
                remainingPersonnelCapacity = cargo.maxPersonnel,
                neededCargo = neededCargo,
                neededFuel = neededFuel,
                neededPersonnel = neededPersonnel,
            ),
        ) ?: return
        val safePort = findNearestSafeFriendlyPort(fleet, defeatSystemId) ?: return
        val reasonCode = "${AutoTradeAgentPrefix.RETREAT_PREFIX}${reason.name}:${safePort.id}"
        AutoTradeManager.get().pauseForRetreat(fleet.id, reasonCode, safePort.id)
        LootDispatchManager.get().pauseForRetreat(fleet.id, reasonCode)
        ProcurementManager.get().pauseForRetreat(fleet.id, reasonCode, safePort.id)
        TransferManager.get().pauseForRetreat(fleet.id, reasonCode, safePort.id)
        if (FleetDutyPolicy.canModifyAssignments(fleet)) {
            Fleets.goTo(fleet, safePort.primaryEntity, Text.format("combat.activity.retreating", safePort.name))
        }
        notifyRetreat(fleet, safePort, reason)
    }

    private fun findNearestSafeFriendlyPort(fleet: CampaignFleetAPI, avoidSystemId: String?): MarketAPI? {
        val candidates = Markets.tradeable(fleet.faction).filter { !it.hasCondition(Conditions.BLOCKADED) && it.primaryEntity != null }
        val outsideAvoid = if (avoidSystemId != null) candidates.filter { it.starSystem?.id != avoidSystemId } else candidates
        return (outsideAvoid.ifEmpty { candidates }).minByOrNull { Misc.getDistanceLY(fleet, it.primaryEntity) }
    }

    private fun notifyRetreat(fleet: CampaignFleetAPI, port: MarketAPI, reason: RetreatReason) {
        val message = MessageIntel(Text.get("combat.notify.retreatTitle"), Misc.getNegativeHighlightColor())
        Text.line(
            message,
            "combat.notify.retreat",
            listOf(
                fleet.name to Misc.getHighlightColor(),
                Text.get("combat.retreat.reason.${reason.name}") to Misc.getNegativeHighlightColor(),
                port.name to (port.textColorForFactionOrPlanet ?: Misc.getHighlightColor()),
            ),
        )
        message.icon = TradeNotifications.ICON
        message.sound = "ui_intel_log_update"
        Text.notify(message, null)
    }

    private fun pauseForRebuild(fleetId: String) {
        AutoTradeManager.get().pauseForRebuild(fleetId)
        LootDispatchManager.get().pauseForRebuild(fleetId)
        ProcurementManager.get().pauseForRebuild(fleetId)
        TransferManager.get().pauseForRebuild(fleetId)
    }

    private fun resumeFromRebuild(fleetId: String) {
        AutoTradeManager.get().resumeFromRebuild(fleetId)
        LootDispatchManager.get().resumeFromRebuild(fleetId)
        ProcurementManager.get().resumeFromRebuild(fleetId)
        TransferManager.get().resumeFromRebuild(fleetId)
    }

    private fun pauseForMissingGrace(fleetId: String) {
        AutoTradeManager.get().pauseForMissingGrace(fleetId)
        LootDispatchManager.get().pauseForMissingGrace(fleetId)
        ProcurementManager.get().pauseForMissingGrace(fleetId)
        TransferManager.get().pauseForMissingGrace(fleetId)
    }

    private fun resumeMissingGraceIfAlive(fleetId: String) {
        AutoTradeManager.get().resumeFromMissingGrace(fleetId)
        LootDispatchManager.get().resumeFromMissingGrace(fleetId)
        ProcurementManager.get().resumeFromMissingGrace(fleetId)
        TransferManager.get().resumeFromMissingGrace(fleetId)
    }

    private fun isPausedForRetreat(fleetId: String): Boolean =
        AutoTradeManager.get().agent(fleetId)?.pausedReason?.startsWith(AutoTradeAgentPrefix.RETREAT_PREFIX) == true ||
            ProcurementManager.get().orderOf(fleetId)?.pausedReason?.startsWith(AutoTradeAgentPrefix.RETREAT_PREFIX) == true ||
            TransferManager.get().orderOf(fleetId)?.pausedReason?.startsWith(AutoTradeAgentPrefix.RETREAT_PREFIX) == true ||
            LootDispatchManager.get().recordOfFleet(fleetId)?.pausedReason?.startsWith(AutoTradeAgentPrefix.RETREAT_PREFIX) == true

    private fun isManagedAnywhere(fleetId: String): Boolean =
        AutoTradeManager.get().isTrading(fleetId) ||
            AutoTradeManager.get().lotLedger().hasOpenFor(fleetId) ||
            LootDispatchManager.get().isCarrying(fleetId) ||
            ProcurementManager.get().orderOf(fleetId) != null ||
            TransferManager.get().orderOf(fleetId) != null

    private fun isUnshieldedContract(fleetId: String): Boolean =
        LootDispatchManager.get().recordOfFleet(fleetId)?.unshieldedContract
            ?: ProcurementManager.get().orderOf(fleetId)?.unshieldedContract
            ?: TransferManager.get().orderOf(fleetId)?.unshieldedContract
            ?: AutoTradeManager.get().agent(fleetId)?.unshieldedContract
            ?: false

    private data class ActiveFleetInfo(
        val fleetId: String,
        val groupId: String?,
        val carrierEpoch: String?,
        val unshielded: Boolean,
        val lotsOnly: Boolean = false,
    )

    private fun collectActiveFleets(): List<ActiveFleetInfo> {
        val byId = LinkedHashMap<String, ActiveFleetInfo>()
        // Include stopped fleets still holding open lots so destruction settles I* even without an agent (M02).
        for (lot in AutoTradeManager.get().lotLedger().allOpen()) {
            if (lot.fleetId.isBlank() || lot.fleetId in byId) continue
            byId[lot.fleetId] = ActiveFleetInfo(
                fleetId = lot.fleetId,
                groupId = lot.groupId ?: lot.carrierEpoch?.substringBefore('|'),
                carrierEpoch = lot.carrierEpoch,
                unshielded = false,
                lotsOnly = true,
            )
        }
        for (a in AutoTradeManager.get().allAgents()) {
            byId[a.fleetId] = ActiveFleetInfo(
                a.fleetId,
                a.carrierEpoch?.substringBefore('|'),
                a.carrierEpoch,
                a.unshieldedContract,
            )
        }
        for (r in LootDispatchManager.get().activeCarrierRecords()) {
            val fid = r.fleetId ?: continue
            byId[fid] = ActiveFleetInfo(
                fid,
                r.carrierEpoch?.substringBefore('|'),
                r.carrierEpoch,
                r.unshieldedContract,
            )
        }
        for (o in ProcurementManager.get().allOrders()) {
            byId[o.fleetId] = ActiveFleetInfo(
                o.fleetId,
                o.carrierEpoch?.substringBefore('|'),
                o.carrierEpoch,
                o.unshieldedContract,
            )
        }
        for (o in TransferManager.get().allOrders()) {
            byId[o.fleetId] = ActiveFleetInfo(
                o.fleetId,
                o.carrierEpoch?.substringBefore('|'),
                o.carrierEpoch,
                o.unshieldedContract,
            )
        }
        return byId.values.toList()
    }

    private fun collectExpectedGoods(fleetId: String): Map<String, Float> {
        val out = LinkedHashMap<String, Float>()
        for (lot in AutoTradeManager.get().lotLedger().openFor(fleetId)) {
            out.merge(TIHCombatListener.encodeKey("COMMODITY", lot.commodityId, null), lot.qtyOpen.toFloat()) { a, b -> a + b }
        }
        LootDispatchManager.get().recordOfFleet(fleetId)?.takeIf { LootDispatchManager.get().hasCargoAboard(it) }?.let { r ->
            for (line in r.manifest) {
                out.merge(TIHCombatListener.encodeKey(line.kind.name, line.id, line.data), line.quantity) { a, b -> a + b }
            }
        }
        ProcurementManager.get().orderOf(fleetId)?.let { o ->
            for (line in o.manifest) {
                out.merge(TIHCombatListener.encodeKey(line.kind.name, line.id, line.data), line.quantity) { a, b -> a + b }
            }
        }
        TransferManager.get().orderOf(fleetId)?.let { o ->
            for (line in o.manifest) {
                out.merge(TIHCombatListener.encodeKey(line.kind.name, line.id, line.data), line.quantity) { a, b -> a + b }
            }
        }
        return out
    }

    override fun isDone(): Boolean = false

    override fun runWhilePaused(): Boolean = false

    @Suppress("SENSELESS_COMPARISON")
    private fun readResolve(): Any {
        if (ledger == null) ledger = CombatIncidentLedger()
        if (tracked == null) tracked = HashMap()
        if (lastReconcileAt == 0L) lastReconcileAt = NEVER
        return this
    }

    private object AutoTradeAgentPrefix {
        const val RETREAT_PREFIX = "retreat_repair:"
    }

    companion object {
        private const val serialVersionUID = 1L
        private const val PERSIST_KEY = "tih_combat_reconciler"
        private const val TICK_MIN_DAYS = 0.08f
        private const val TICK_MAX_DAYS = 0.15f
        private val log = Global.getLogger(CombatReconciler::class.java)

        fun get(): CombatReconciler {
            val data = Global.getSector().persistentData
            return data[PERSIST_KEY] as? CombatReconciler ?: CombatReconciler().also { data[PERSIST_KEY] = it }
        }

        fun install() {
            val sector = Global.getSector()
            if (!sector.hasScript(CombatReconciler::class.java)) sector.addScript(get())
        }
    }
}
