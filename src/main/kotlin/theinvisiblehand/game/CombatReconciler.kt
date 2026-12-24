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
import theinvisiblehand.config.ModSettings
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
    var inNexRebuild: Boolean = false,
    var lastExpectedGoods: HashMap<String, Float> = HashMap(),
    var pendingRetreatPortId: String? = null,
) : Serializable {
    @Suppress("SENSELESS_COMPARISON")
    private fun readResolve(): Any {
        if (lastSeenCargo == null) lastSeenCargo = HashMap()
        if (lastExpectedGoods == null) lastExpectedGoods = HashMap()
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
        // Nex can take control before the next lease tick. Do not mistake that for a new player order.
        val fleet = Fleets.byId(fleetId)
        if (fleet != null && (fleet.battle != null || NexBridge.isRebuildOrRepairOrder(fleet) || NexBridge.isDisbandingTask(fleet))) return true
        if (ledger.pending.values.any { !it.resolved && it.fleetId == fleetId }) return true
        return false
    }

    fun defeatWarningFor(fleetId: String, systemId: String?): Boolean =
        ledger.defeatWarningFor(fleetId, systemId, CampaignClock::daysSince) != null

    fun quarantinedQuantity(fleetId: String, commodityId: String, carrierEpoch: String? = null): Float {
        val encoded = TIHCombatListener.encodeKey("COMMODITY", commodityId, null)
        if (!carrierEpoch.isNullOrEmpty() && ledger.quarantinedByFleet.containsKey(carrierEpoch)) {
            return ledger.quarantinedQuantity(carrierEpoch, encoded)
        }
        return ledger.quarantinedQuantity(fleetId, encoded)
    }

    fun onCargoRemoved(fleetId: String, commodityId: String, removedQty: Float, carrierEpoch: String? = null) {
        val encoded = TIHCombatListener.encodeKey("COMMODITY", commodityId, null)
        if (!carrierEpoch.isNullOrEmpty()) ledger.consumeQuarantine(carrierEpoch, encoded, removedQty)
        ledger.consumeQuarantine(fleetId, encoded, removedQty)
    }

    private fun clearQuarantineFor(fleetId: String, carrierEpoch: String?) {
        if (!carrierEpoch.isNullOrEmpty()) ledger.clearQuarantine(carrierEpoch)
        ledger.clearQuarantine(fleetId)
    }

    private fun quarantineKey(fleetId: String, carrierEpoch: String?): String =
        if (!carrierEpoch.isNullOrEmpty()) carrierEpoch else fleetId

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
        val expected = if (meta != null && meta.lastExpectedGoods.isNotEmpty()) {
            meta.lastExpectedGoods
        } else {
            collectExpectedGoods(fleetId)
        }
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
        val expected = if (meta != null && meta.lastExpectedGoods.isNotEmpty()) {
            meta.lastExpectedGoods
        } else {
            collectExpectedGoods(fleetId)
        }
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
     * Registers a missing fleet once. The interval handles Nex disband, group replacement and the
     * two-day grace period for unknown disappearances.
     */
    fun handleMissingFleet(fleetId: String, groupId: String?, carrierEpoch: String?) {
        val meta = tracked[fleetId]
        val resolvedGroup = groupId ?: meta?.groupId
        val resolvedEpoch = carrierEpoch ?: meta?.carrierEpoch
        if (ledger.activeFor(fleetId, resolvedEpoch) != null) return
        val inc = ledger.getOrCreateActive(
            fleetId = fleetId,
            groupId = resolvedGroup,
            carrierEpoch = resolvedEpoch,
            now = CampaignClock.now(),
            expectedGoods = collectExpectedGoods(fleetId).ifEmpty { meta?.lastSeenCargo.orEmpty() },
            systemId = meta?.lastKnownSystemId,
        )
        if (inc.missingSince == NEVER) inc.missingSince = CampaignClock.now()
        if (!reconciling) reconcileIfDirty()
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
        tracked[fleetId]?.pendingRetreatPortId = null
        AutoTradeManager.get().resumeFromPause(fleetId)
        LootDispatchManager.get().resumeFromPause(fleetId)
        ProcurementManager.get().resumeFromPause(fleetId)
        TransferManager.get().resumeFromPause(fleetId)
        val fleet = Fleets.byId(fleetId) ?: return
        val unshielded = isUnshieldedContract(fleetId)
        FleetDutyPolicy.reconcile(fleet, if (unshielded) DutyMode.UNSHIELDED else DutyMode.SHIELDED)
    }

    override fun advance(amount: Float) {
        val tick = interval ?: IntervalUtil(TICK_MIN_DAYS, TICK_MAX_DAYS).also { interval = it }
        tick.advance(Misc.getDays(amount))
        if (tick.intervalElapsed() && lastReconcileAt != CampaignClock.now()) reconcileNow()
        else reconcileIfDirty()
    }

    /** Managers may run before this script. Only a new callback warrants an early pass. */
    fun reconcileIfDirty() {
        if (ledger.hasDirtyIncidents()) reconcileNow()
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
                    // Clear before processing so a nested callback can request another pass.
                    inc.dirty = false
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
            val meta = tracked[fleet.id]
            // Capture an active battle even if no callback fired yet.
            if (fleet.battle != null) {
                ledger.getOrCreateActive(
                    fleetId = fleet.id,
                    groupId = groupId,
                    carrierEpoch = info.carrierEpoch,
                    now = now,
                    expectedGoods = meta?.lastExpectedGoods?.takeIf { it.isNotEmpty() } ?: collectExpectedGoods(fleet.id),
                    preBattleCargo = meta?.lastSeenCargo.orEmpty(),
                    systemId = fleet.starSystem?.id,
                )
                continue
            }
            // Refresh pre-battle baseline and clamp quarantined loot while fleet is out of battle (M10).
            if (meta != null && ledger.activeFor(fleet.id, info.carrierEpoch) == null) {
                val snap = TIHCombatListener.snapshotCargo(fleet)
                meta.lastSeenCargo.clear()
                meta.lastSeenCargo.putAll(snap)
                val exp = collectExpectedGoods(fleet.id)
                meta.lastExpectedGoods.clear()
                meta.lastExpectedGoods.putAll(exp)
                val qKey = quarantineKey(fleet.id, info.carrierEpoch)
                for (qId in ledger.quarantinedByFleet[qKey]?.keys?.toList().orEmpty()) {
                    ledger.syncQuarantineToCargo(qKey, qId, snap[qId] ?: 0f)
                }
                if (qKey != fleet.id) {
                    for (qId in ledger.quarantinedByFleet[fleet.id]?.keys?.toList().orEmpty()) {
                        ledger.syncQuarantineToCargo(fleet.id, qId, snap[qId] ?: 0f)
                    }
                }
            }
            // Release any missing-grace pause once the fleet is confirmed alive again.
            resumeMissingGraceIfAlive(fleet.id)
            // Freeze (never close out) while Nex DISBAND task is still flying to deliver cargo (M09).
            if (NexBridge.isDisbandingTask(fleet)) {
                pauseForDisband(fleet.id)
                continue
            } else {
                resumeFromDisband(fleet.id)
            }
            // Keep paused across REBUILD/RESUPPLY and follow-up ASSEMBLE, then restore token (M09).
            val wasInRebuild = meta?.inNexRebuild == true
            val (stayPausedForRebuild, nextSawRebuild) = shouldStayPausedForRebuild(
                sawRebuild = wasInRebuild,
                isRebuildOrResupply = NexBridge.isRebuildOrRepairOrder(fleet),
                isAssemble = NexBridge.isAssembleTask(fleet),
            )
            if (meta != null) meta.inNexRebuild = nextSawRebuild
            if (stayPausedForRebuild) {
                pauseForRebuild(fleet.id)
                continue
            }
            if (wasInRebuild) {
                if (!FleetDutyPolicy.canModifyAssignments(fleet)) {
                    if (meta != null) meta.inNexRebuild = true
                    continue
                }
                restoreTokensAfterRebuild(fleet, info)
                resumeFromRebuild(fleet.id)
            } else {
                resumeFromRebuild(fleet.id)
            }
            // Re-issue deferred retreat/repair navigation once fleeing or battle ends (M11).
            val pendingPortId = meta?.pendingRetreatPortId
            if (pendingPortId != null && isPausedForRetreat(fleet.id) && FleetDutyPolicy.canModifyAssignments(fleet)) {
                val port = Markets.byId(pendingPortId)?.takeIf { it.primaryEntity != null }
                if (port != null) {
                    Fleets.goTo(fleet, port.primaryEntity, Text.format("combat.activity.retreating", port.name))
                }
                meta.pendingRetreatPortId = null
            }
            // Keep duty flags reconciled and leases renewed independently of Economy.busy() (never touch stopped lots-only fleets).
            if (!info.lotsOnly && !isPausedForRetreat(fleet.id)) {
                val mode = if (info.unshielded) DutyMode.UNSHIELDED else DutyMode.SHIELDED
                FleetDutyPolicy.reconcile(fleet, mode, holdsOurTask = true)
            }
        }
    }

    private fun restoreTokensAfterRebuild(fleet: CampaignFleetAPI, info: ActiveFleetInfo) {
        when (info.ownerKind) {
            OwnerKind.AUTO_TRADE -> {
                val agent = AutoTradeManager.get().agent(fleet.id) ?: return
                val holds = NexBridge.holdsAutoTradeTask(fleet, agent.orderId, agent.assignmentEpoch.takeIf { it > 0 })
                if (!holds) AutoTradeManager.get().resume(fleet)
            }
            OwnerKind.DISPATCH -> {
                val rec = LootDispatchManager.get().recordOfFleet(fleet.id) ?: return
                if (rec.carrier == theinvisiblehand.core.dispatch.CarrierKind.TASK_GROUP &&
                    !NexBridge.holdsHaulTask(fleet, rec.id, rec.assignmentEpoch.takeIf { it > 0 })
                ) {
                    val epoch = AutoTradeManager.get().nextEpoch()
                    if (NexBridge.assignHaulTask(fleet, ModSettings.current.behavior.taskTimeLimitDays, Text.get("dispatch.activity.toSiteShort"), rec.id, epoch)) {
                        rec.assignmentEpoch = epoch
                        rec.carrierEpoch = NexBridge.carrierEpoch(fleet, epoch)
                    }
                }
            }
            OwnerKind.PROCUREMENT -> {
                val order = ProcurementManager.get().orderOf(fleet.id) ?: return
                if (!NexBridge.holdsProcurementTask(fleet, order.id, order.assignmentEpoch.takeIf { it > 0 })) {
                    val epoch = AutoTradeManager.get().nextEpoch()
                    if (NexBridge.assignProcurementTask(fleet, ModSettings.current.behavior.taskTimeLimitDays, Text.get("proc.activity.starting"), order.id, epoch)) {
                        order.assignmentEpoch = epoch
                        order.carrierEpoch = NexBridge.carrierEpoch(fleet, epoch)
                    }
                }
            }
            OwnerKind.TRANSFER -> {
                val order = TransferManager.get().orderOf(fleet.id) ?: return
                if (!NexBridge.holdsTransferTask(fleet, order.id, order.assignmentEpoch.takeIf { it > 0 })) {
                    val epoch = AutoTradeManager.get().nextEpoch()
                    if (NexBridge.assignTransferTask(fleet, ModSettings.current.behavior.taskTimeLimitDays, Text.get("xfer.activity.starting"), order.id, epoch)) {
                        order.assignmentEpoch = epoch
                        order.carrierEpoch = NexBridge.carrierEpoch(fleet, epoch)
                    }
                }
            }
            OwnerKind.LOTS_ONLY -> Unit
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
            (inc.despawnKind == DespawnKind.REACHED_DESTINATION || !entityAlive)
        val isNexDisbandInProgress = entityAlive && NexBridge.isDisbandingTask(rawEntity)
        val meta = tracked[inc.fleetId]
        val isNexRebuild = entityAlive && (
            NexBridge.isRebuildOrRepairOrder(rawEntity) ||
                (meta?.inNexRebuild == true && NexBridge.isAssembleTask(rawEntity))
            )
        val replacement = NexBridge.findActiveFleetByGroupId(inc.groupId)?.takeIf { it.id != inc.fleetId }
        val groupIdMatchesNewEntity = replacement != null && !entityAlive
        if (!entityAlive && !isNexDisband && inc.missingSince == NEVER) {
            inc.missingSince = now
        }
        val missingDays = if (inc.missingSince != NEVER) CampaignClock.daysSince(inc.missingSince) else 0f
        // Q01: wait one stable campaign tick before treating an alive zero-member entity as destroyed.
        val emptyMembersConfirmed = if (entityAlive && !hasMembers) {
            if (inc.emptyMembersObservedAt == NEVER) {
                inc.emptyMembersObservedAt = now
                inc.emptyMembersTicks = 0
                false
            } else {
                if (inc.emptyMembersObservedAt != now) inc.emptyMembersTicks += 1
                inc.emptyMembersTicks > 0
            }
        } else {
            inc.emptyMembersObservedAt = NEVER
            inc.emptyMembersTicks = 0
            true
        }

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
                isNexDisbandInProgress = isNexDisbandInProgress,
                emptyMembersConfirmed = emptyMembersConfirmed,
            ),
        )
        if (inc.observe(outcome)) {
            log.info("Reconciling ${inc.incidentId} fleet=${inc.fleetId} outcome=$outcome despawn=${inc.despawnKind} missingDays=$missingDays")
        }
        when (outcome) {
            CombatOutcome.NONE -> ledger.resolve(inc, outcome)
            CombatOutcome.IN_BATTLE -> Unit
            CombatOutcome.EMPTY_MEMBERS_OBSERVING -> Unit
            CombatOutcome.NEX_DISBAND_IN_PROGRESS -> {
                pauseForDisband(inc.fleetId)
            }
            CombatOutcome.NEX_DISBANDED -> {
                AutoTradeManager.get().settleNexDisbanded(inc.fleetId)
                LootDispatchManager.get().settleNexDisbanded(inc.fleetId)
                ProcurementManager.get().settleNexDisbanded(inc.fleetId)
                TransferManager.get().settleNexDisbanded(inc.fleetId)
                clearQuarantineFor(inc.fleetId, inc.carrierEpoch)
                ledger.resolve(inc, outcome)
                tracked.remove(inc.fleetId)
            }
            CombatOutcome.NEX_REBUILD_TAKEN_OVER -> {
                if (meta != null) meta.inNexRebuild = true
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
                clearQuarantineFor(inc.fleetId, inc.carrierEpoch)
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
                clearQuarantineFor(inc.fleetId, inc.carrierEpoch)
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
                clearQuarantineFor(inc.fleetId, inc.carrierEpoch)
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
        // M10: isolate newly gained non-order loot for BOTH loaded and empty fleets, without double-counting
        // pre-battle owned cargo or repeating prior quarantine balances across consecutive fights.
        val expectedNow = collectExpectedGoods(fleet.id)
        val postCargo = TIHCombatListener.snapshotCargo(fleet)
        val qKey = quarantineKey(fleet.id, inc.carrierEpoch)
        val existingKeys = ledger.quarantinedByFleet[qKey]?.keys.orEmpty() +
            (if (qKey != fleet.id) ledger.quarantinedByFleet[fleet.id]?.keys.orEmpty() else emptySet())
        val allKeys = LinkedHashSet<String>()
        allKeys += postCargo.keys
        allKeys += existingKeys
        for (encoded in allKeys) {
            val postQty = postCargo[encoded] ?: 0f
            val preTotal = inc.preBattleCargo[encoded] ?: 0f
            val preExpected = inc.expectedGoods[encoded] ?: 0f
            val prevQ = if (ledger.quarantinedByFleet.containsKey(qKey)) {
                ledger.quarantinedQuantity(qKey, encoded)
            } else {
                ledger.quarantinedQuantity(fleet.id, encoded)
            }
            val orderRem = expectedNow[encoded] ?: 0f
            val nextQ = CombatResolutionRules.updatedQuarantine(
                preBattleTotalQty = preTotal,
                preBattleExpectedQty = preExpected,
                alreadyQuarantinedQty = prevQ,
                orderRemainingQty = orderRem,
                postBattleQty = postQty,
            )
            ledger.setQuarantined(qKey, encoded, nextQ)
            if (qKey != fleet.id) ledger.setQuarantined(fleet.id, encoded, 0f)
        }
        tracked[fleet.id]?.let { meta ->
            meta.lastSeenCargo.clear()
            meta.lastSeenCargo.putAll(postCargo)
            meta.lastExpectedGoods.clear()
            meta.lastExpectedGoods.putAll(expectedNow)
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
            tracked[fleet.id]?.pendingRetreatPortId = null
        } else {
            // Defer retreat navigation until fleeing/battle ends instead of dropping it silently (M11).
            tracked[fleet.id]?.pendingRetreatPortId = safePort.id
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

    private fun pauseForDisband(fleetId: String) {
        AutoTradeManager.get().pauseForDisband(fleetId)
        LootDispatchManager.get().pauseForDisband(fleetId)
        ProcurementManager.get().pauseForDisband(fleetId)
        TransferManager.get().pauseForDisband(fleetId)
    }

    private fun resumeFromDisband(fleetId: String) {
        AutoTradeManager.get().resumeFromDisband(fleetId)
        LootDispatchManager.get().resumeFromDisband(fleetId)
        ProcurementManager.get().resumeFromDisband(fleetId)
        TransferManager.get().resumeFromDisband(fleetId)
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

    private fun isUnshieldedContract(fleetId: String): Boolean {
        val activeInfo = collectActiveFleets().firstOrNull { it.fleetId == fleetId }
        if (activeInfo != null && !activeInfo.lotsOnly) return activeInfo.unshielded
        return AutoTradeManager.get().agent(fleetId)?.unshieldedContract ?: false
    }

    internal enum class OwnerKind { LOTS_ONLY, AUTO_TRADE, DISPATCH, PROCUREMENT, TRANSFER }

    internal data class ActiveFleetInfo(
        val fleetId: String,
        val groupId: String?,
        val carrierEpoch: String?,
        val unshielded: Boolean,
        val lotsOnly: Boolean = false,
        val ownerKind: OwnerKind = OwnerKind.LOTS_ONLY,
        val assignmentEpoch: Int = 0,
        val holdsCurrentNexTask: Boolean = false,
        val isWaiting: Boolean = false,
    )

    private fun collectActiveFleets(): List<ActiveFleetInfo> {
        val candidates = HashMap<String, MutableList<ActiveFleetInfo>>()
        fun add(info: ActiveFleetInfo) {
            if (info.isWaiting) return
            candidates.getOrPut(info.fleetId) { ArrayList() } += info
        }
        // Include stopped fleets still holding open lots so destruction settles I* even without an agent (M02).
        for (lot in AutoTradeManager.get().lotLedger().allOpen()) {
            if (lot.fleetId.isBlank()) continue
            add(
                ActiveFleetInfo(
                    fleetId = lot.fleetId,
                    groupId = lot.groupId ?: lot.carrierEpoch?.substringBefore('|'),
                    carrierEpoch = lot.carrierEpoch,
                    unshielded = false,
                    lotsOnly = true,
                    ownerKind = OwnerKind.LOTS_ONLY,
                ),
            )
        }
        for (a in AutoTradeManager.get().allAgents()) {
            val fleet = Fleets.byId(a.fleetId)
            val holds = fleet != null && NexBridge.holdsAutoTradeTask(fleet, a.orderId, a.assignmentEpoch.takeIf { it > 0 })
            add(
                ActiveFleetInfo(
                    fleetId = a.fleetId,
                    groupId = a.carrierEpoch?.substringBefore('|'),
                    carrierEpoch = a.carrierEpoch,
                    unshielded = a.unshieldedContract,
                    ownerKind = OwnerKind.AUTO_TRADE,
                    assignmentEpoch = a.assignmentEpoch,
                    holdsCurrentNexTask = holds,
                ),
            )
        }
        for (r in LootDispatchManager.get().activeCarrierRecords()) {
            val fid = r.fleetId ?: continue
            val fleet = Fleets.byId(fid)
            val holds = r.carrier == theinvisiblehand.core.dispatch.CarrierKind.COURIER ||
                (fleet != null && NexBridge.holdsHaulTask(fleet, r.id, r.assignmentEpoch.takeIf { it > 0 }))
            add(
                ActiveFleetInfo(
                    fleetId = fid,
                    groupId = r.carrierEpoch?.substringBefore('|'),
                    carrierEpoch = r.carrierEpoch,
                    unshielded = r.unshieldedContract,
                    ownerKind = OwnerKind.DISPATCH,
                    assignmentEpoch = r.assignmentEpoch,
                    holdsCurrentNexTask = holds,
                ),
            )
        }
        // Exclude WAITING_FOR_GROUP orders: they do not own the carrier or its combat-avoidance flags (M08).
        for (o in ProcurementManager.get().allOrders()) {
            if (o.stage == theinvisiblehand.core.procurement.OrderStage.WAITING_FOR_GROUP) continue
            val fleet = Fleets.byId(o.fleetId)
            val holds = fleet != null && NexBridge.holdsProcurementTask(fleet, o.id, o.assignmentEpoch.takeIf { it > 0 })
            add(
                ActiveFleetInfo(
                    fleetId = o.fleetId,
                    groupId = o.carrierEpoch?.substringBefore('|'),
                    carrierEpoch = o.carrierEpoch,
                    unshielded = o.unshieldedContract,
                    ownerKind = OwnerKind.PROCUREMENT,
                    assignmentEpoch = o.assignmentEpoch,
                    holdsCurrentNexTask = holds,
                ),
            )
        }
        for (o in TransferManager.get().allOrders()) {
            if (o.stage == theinvisiblehand.core.transfer.TransferStage.WAITING_FOR_GROUP) continue
            val fleet = Fleets.byId(o.fleetId)
            val holds = fleet != null && NexBridge.holdsTransferTask(fleet, o.id, o.assignmentEpoch.takeIf { it > 0 })
            add(
                ActiveFleetInfo(
                    fleetId = o.fleetId,
                    groupId = o.carrierEpoch?.substringBefore('|'),
                    carrierEpoch = o.carrierEpoch,
                    unshielded = o.unshieldedContract,
                    ownerKind = OwnerKind.TRANSFER,
                    assignmentEpoch = o.assignmentEpoch,
                    holdsCurrentNexTask = holds,
                ),
            )
        }
        return candidates.values.mapNotNull { selectActiveOwner(it) }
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
        ProcurementManager.get().orderOf(fleetId)
            ?.takeIf { it.stage != theinvisiblehand.core.procurement.OrderStage.WAITING_FOR_GROUP }
            ?.let { o ->
                for (line in o.manifest) {
                    out.merge(TIHCombatListener.encodeKey(line.kind.name, line.id, line.data), line.quantity) { a, b -> a + b }
                }
            }
        TransferManager.get().orderOf(fleetId)
            ?.takeIf { it.stage != theinvisiblehand.core.transfer.TransferStage.WAITING_FOR_GROUP }
            ?.let { o ->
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

        /**
         * Selects the single active owner for one fleet, strictly ignoring WAITING_FOR_GROUP entries (M08).
         * Prefers the record matching the live Nex task token, then highest assignment epoch among active
         * carriers, then lots-only open holdings.
         */
        internal fun selectActiveOwner(candidates: List<ActiveFleetInfo>): ActiveFleetInfo? {
            val active = candidates.filterNot { it.isWaiting }
            if (active.isEmpty()) return null
            return active.maxWithOrNull(
                compareBy<ActiveFleetInfo>(
                    { !it.lotsOnly },
                    { it.holdsCurrentNexTask },
                    { it.ownerKind != OwnerKind.AUTO_TRADE && it.ownerKind != OwnerKind.LOTS_ONLY },
                    { it.assignmentEpoch },
                ),
            )
        }

        /** Keeps pause active across REBUILD/RESUPPLY and the follow-up ASSEMBLE task (M09). */
        internal fun shouldStayPausedForRebuild(
            sawRebuild: Boolean,
            isRebuildOrResupply: Boolean,
            isAssemble: Boolean,
        ): Pair<Boolean, Boolean> = when {
            isRebuildOrResupply -> true to true
            sawRebuild && isAssemble -> true to true
            else -> false to false
        }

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
