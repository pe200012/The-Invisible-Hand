package theinvisiblehand.core.combat

import theinvisiblehand.core.time.NEVER
import java.io.Serializable

// Classes in this file are written into saves via CombatReconciler; PersistenceContractTest guards them.

/** Ordered terminal outcome decided by [CombatResolutionRules]. */
enum class CombatOutcome {
    NONE,
    IN_BATTLE,
    NEX_DISBANDED,
    NEX_REBUILD_TAKEN_OVER,
    ENTITY_REPLACED,
    SURVIVED_WITH_LOSS,
    CONFIRMED_DESTROYED,
    MISSING_GRACE,
    MISSING_EXPIRED,
    NEX_DISBAND_IN_PROGRESS,
    EMPTY_MEMBERS_OBSERVING,
}

/** Normalized subset of Starsector's FleetDespawnReason relevant to终态 confirmation. */
enum class DespawnKind {
    NONE,
    DESTROYED_BY_BATTLE,
    NO_MEMBERS,
    REACHED_DESTINATION,
    OTHER,
}

/** Candidate battle or despawn record awaiting campaign-thread terminal confirmation. */
class PendingCombatIncident(
    val incidentId: String,
    val fleetId: String,
    val groupId: String?,
    val carrierEpoch: String?,
    val createdAt: Long,
) : Serializable {
    var dirty: Boolean = true
    var battleReported: Boolean = false
    var despawnReported: Boolean = false
    var despawnKind: DespawnKind = DespawnKind.NONE
    var shipLossObserved: Boolean = false
    var lostMemberIds: MutableList<String> = ArrayList()
    var expectedGoods: MutableMap<String, Float> = LinkedHashMap()
    var preBattleCargo: MutableMap<String, Float> = LinkedHashMap()
    var systemId: String? = null
    var missingSince: Long = NEVER
    var resolved: Boolean = false
    var outcome: CombatOutcome = CombatOutcome.NONE
    var emptyMembersObservedAt: Long = NEVER
    var emptyMembersTicks: Int = 0

    /** Repeated observations of a live battle keep the incident pending without spamming the log. */
    fun observe(next: CombatOutcome): Boolean {
        val changed = outcome != next
        outcome = next
        return changed
    }

    @Suppress("SENSELESS_COMPARISON")
    private fun readResolve(): Any {
        if (despawnKind == null) despawnKind = DespawnKind.NONE
        if (lostMemberIds == null) lostMemberIds = ArrayList()
        if (expectedGoods == null) expectedGoods = LinkedHashMap()
        if (preBattleCargo == null) preBattleCargo = LinkedHashMap()
        if (outcome == null) outcome = CombatOutcome.NONE
        if (missingSince == 0L) missingSince = NEVER
        if (emptyMembersObservedAt == 0L) emptyMembersObservedAt = NEVER
        if (emptyMembersTicks < 0) emptyMembersTicks = 0
        return this
    }

    companion object {
        private const val serialVersionUID = 1L
    }
}

/** Entity-free loss voucher proving an idempotent write-off (`incidentId + lotOrLineId`). */
class CombatLossReceipt(
    val incidentId: String,
    val lotOrLineId: String,
    val orderId: String?,
    val commodityOrShipId: String,
    val quantity: Float,
    val cost: Long,
    val timestamp: Long,
    val isShip: Boolean = false,
    val groupId: String? = null,
    val carrierEpoch: String? = null,
) : Serializable {
    companion object {
        private const val serialVersionUID = 1L
    }
}

/** Seven-day warning recorded after a fleet suffers a real defeat in [systemId]. */
class RecentDefeatWarning(
    val systemId: String,
    val fleetId: String,
    val recordedAt: Long,
) : Serializable {
    companion object {
        private const val serialVersionUID = 1L
    }
}

/** Minimal fact vector fed into [CombatResolutionRules.decide]. */
data class CombatResolutionInput(
    val inBattle: Boolean,
    val isNexDisband: Boolean,
    val entityAlive: Boolean,
    val isDespawning: Boolean,
    val hasMembers: Boolean,
    val isNexRebuildOrRepair: Boolean,
    val groupIdMatchesNewEntity: Boolean,
    val battleReported: Boolean,
    val despawnReported: Boolean,
    val despawnKind: DespawnKind,
    val shipLossObserved: Boolean,
    val missingDays: Float,
    val isNexDisbandInProgress: Boolean = false,
    val emptyMembersConfirmed: Boolean = true,
)

/**
 * Pure terminal confirmation protocol (C1 / C2 / M09 / Q01).
 * Callbacks only record candidate events; actual write-offs run here strictly after battle settlement.
 */
object CombatResolutionRules {
    const val UNKNOWN_MISSING_GRACE_DAYS = 2f
    const val DEFEAT_WARNING_DAYS = 7f

    fun decide(input: CombatResolutionInput): CombatOutcome {
        // 1. Active battle freezes trading, redirecting, cancelling, pickup and auto-recovery.
        if (input.inBattle) return CombatOutcome.IN_BATTLE
        // 2. Confirmed Nexerelin disband delivery (intel ending/ended after REACHED_DESTINATION cargo handoff).
        if (input.isNexDisband) return CombatOutcome.NEX_DISBANDED
        // 2.5. DISBAND order in flight on a surviving fleet only freezes; never settle handover early.
        if (input.entityAlive && input.isNexDisbandInProgress) return CombatOutcome.NEX_DISBAND_IN_PROGRESS
        // 3. Nexerelin independent-mode rebuild/resupply/post-rebuild ASSEMBLE on the surviving entity pauses orders.
        if (input.entityAlive && input.isNexRebuildOrRepair) return CombatOutcome.NEX_REBUILD_TAKEN_OVER
        // 4. Entity survived (including abortDespawn resetting fadeout with surviving members).
        if (input.entityAlive && input.hasMembers && !input.isDespawning) {
            return if (input.battleReported || input.despawnReported || input.shipLossObserved) {
                CombatOutcome.SURVIVED_WITH_LOSS
            } else {
                CombatOutcome.NONE
            }
        }
        // 5. Confirmed destruction takes precedence over a newer replacement entity sharing groupId (M09).
        val confirmedDeadKind = input.despawnKind == DespawnKind.DESTROYED_BY_BATTLE || input.despawnKind == DespawnKind.NO_MEMBERS
        val deadNoMembers = !input.entityAlive || !input.hasMembers
        if (deadNoMembers && confirmedDeadKind) {
            if (input.entityAlive && !input.hasMembers && !input.emptyMembersConfirmed) {
                return CombatOutcome.EMPTY_MEMBERS_OBSERVING
            }
            return CombatOutcome.CONFIRMED_DESTROYED
        }
        if (input.entityAlive && !input.hasMembers && !input.isDespawning) {
            return if (input.emptyMembersConfirmed) CombatOutcome.CONFIRMED_DESTROYED else CombatOutcome.EMPTY_MEMBERS_OBSERVING
        }
        // 6. Same groupId spawned a different fleet entity without confirmed death evidence on the old entity.
        if (input.groupIdMatchesNewEntity) return CombatOutcome.ENTITY_REPLACED
        // 7. Unknown disappearance: hold for up to 2 days before giving up; never kill on one null lookup.
        return if (input.missingDays < UNKNOWN_MISSING_GRACE_DAYS) CombatOutcome.MISSING_GRACE else CombatOutcome.MISSING_EXPIRED
    }

    /**
     * Computes updated quarantine balance for one item key after battle without double-counting
     * pre-battle owned non-order cargo or repeating prior quarantine balances across consecutive fights.
     */
    fun updatedQuarantine(
        preBattleTotalQty: Float,
        preBattleExpectedQty: Float,
        alreadyQuarantinedQty: Float,
        orderRemainingQty: Float,
        postBattleQty: Float,
    ): Float {
        val safePost = postBattleQty.coerceAtLeast(0f)
        val safeRem = orderRemainingQty.coerceAtLeast(0f)
        val maxExcess = (safePost - safeRem).coerceAtLeast(0f)
        if (maxExcess <= 0.01f) return 0f
        val preOwn = (preBattleTotalQty.coerceAtLeast(0f) - preBattleExpectedQty.coerceAtLeast(0f)).coerceAtLeast(0f)
        val prevQ = alreadyQuarantinedQty.coerceAtLeast(0f)
        val baseline = maxOf(preOwn, prevQ)
        val newLoot = (maxExcess - baseline).coerceAtLeast(0f)
        return minOf(maxExcess, prevQ + newLoot).coerceAtLeast(0f)
    }

    /** Only the provable net shortfall below expected order cargo is written off. */
    fun netShortfall(expectedQty: Float, currentQty: Float): Float =
        (expectedQty.coerceAtLeast(0f) - currentQty.coerceAtLeast(0f)).coerceAtLeast(0f)

    /** Order cargo remaining after battle; enemy loot beyond [expectedQty] is isolated as non-order assets. */
    fun orderRemaining(expectedQty: Float, currentQty: Float): Float =
        minOf(expectedQty.coerceAtLeast(0f), currentQty.coerceAtLeast(0f))

    /** Excess post-battle cargo above [expectedQty] that must be quarantined away from auto-offload. */
    fun excessLoot(expectedQty: Float, currentQty: Float): Float =
        (currentQty.coerceAtLeast(0f) - expectedQty.coerceAtLeast(0f)).coerceAtLeast(0f)

    fun idempotencyKey(incidentId: String, lotOrLineId: String): String = "$incidentId|$lotOrLineId"
}

/**
 * Pure persistent combat ledger holding pending candidate incidents, idempotency keys, loss receipts,
 * 7-day defeat warnings and quarantined enemy loot quantities.
 */
class CombatIncidentLedger : Serializable {
    var pending: LinkedHashMap<String, PendingCombatIncident> = LinkedHashMap()
    var appliedKeys: LinkedHashSet<String> = LinkedHashSet()
    var lossReceipts: MutableList<CombatLossReceipt> = ArrayList()
    var defeatWarnings: MutableList<RecentDefeatWarning> = ArrayList()
    var quarantinedByFleet: HashMap<String, HashMap<String, Float>> = HashMap()
    private var nextSeq: Long = 0L

    fun nextIncidentId(): String {
        nextSeq += 1L
        return "tih_inc_$nextSeq"
    }

    fun hasDirtyIncidents(): Boolean = pending.values.any { !it.resolved && it.dirty }

    /** Finds an unresolved incident for the same `(fleetId, carrierEpoch)`, merging late callbacks cleanly. */
    fun activeFor(fleetId: String, carrierEpoch: String?): PendingCombatIncident? =
        pending.values.firstOrNull { !it.resolved && it.fleetId == fleetId && it.carrierEpoch == carrierEpoch }

    fun getOrCreateActive(
        fleetId: String,
        groupId: String?,
        carrierEpoch: String?,
        now: Long,
        expectedGoods: Map<String, Float> = emptyMap(),
        preBattleCargo: Map<String, Float> = emptyMap(),
        systemId: String? = null,
    ): PendingCombatIncident {
        val existing = activeFor(fleetId, carrierEpoch)
        if (existing != null) {
            if (existing.systemId == null && systemId != null) existing.systemId = systemId
            if (existing.expectedGoods.isEmpty() && expectedGoods.isNotEmpty()) existing.expectedGoods.putAll(expectedGoods)
            if (existing.preBattleCargo.isEmpty() && preBattleCargo.isNotEmpty()) existing.preBattleCargo.putAll(preBattleCargo)
            return existing
        }
        val inc = PendingCombatIncident(nextIncidentId(), fleetId, groupId, carrierEpoch, now).apply {
            this.expectedGoods.putAll(expectedGoods)
            this.preBattleCargo.putAll(preBattleCargo)
            this.systemId = systemId
        }
        pending[inc.incidentId] = inc
        return inc
    }

    fun recordBattle(
        fleetId: String,
        groupId: String?,
        carrierEpoch: String?,
        now: Long,
        shipLossObserved: Boolean,
        lostMemberIds: Collection<String> = emptyList(),
        expectedGoods: Map<String, Float> = emptyMap(),
        preBattleCargo: Map<String, Float> = emptyMap(),
        systemId: String? = null,
    ): PendingCombatIncident {
        val inc = getOrCreateActive(fleetId, groupId, carrierEpoch, now, expectedGoods, preBattleCargo, systemId)
        inc.battleReported = true
        if (shipLossObserved) inc.shipLossObserved = true
        for (id in lostMemberIds) if (id !in inc.lostMemberIds) inc.lostMemberIds.add(id)
        inc.dirty = true
        return inc
    }

    fun recordDespawn(
        fleetId: String,
        groupId: String?,
        carrierEpoch: String?,
        now: Long,
        despawnKind: DespawnKind,
        expectedGoods: Map<String, Float> = emptyMap(),
        preBattleCargo: Map<String, Float> = emptyMap(),
        systemId: String? = null,
    ): PendingCombatIncident {
        val inc = getOrCreateActive(fleetId, groupId, carrierEpoch, now, expectedGoods, preBattleCargo, systemId)
        inc.despawnReported = true
        // Preserve stronger terminal reasons if callbacks arrive out of order.
        if (despawnKind == DespawnKind.DESTROYED_BY_BATTLE || inc.despawnKind == DespawnKind.NONE) {
            inc.despawnKind = despawnKind
        } else if (despawnKind == DespawnKind.NO_MEMBERS && inc.despawnKind != DespawnKind.DESTROYED_BY_BATTLE) {
            inc.despawnKind = despawnKind
        }
        inc.dirty = true
        return inc
    }

    fun hasApplied(incidentId: String, lotOrLineId: String): Boolean =
        CombatResolutionRules.idempotencyKey(incidentId, lotOrLineId) in appliedKeys

    /** Returns true only the first time `(incidentId, lotOrLineId)` is claimed for write-off. */
    fun claimWriteOff(incidentId: String, lotOrLineId: String): Boolean {
        val key = CombatResolutionRules.idempotencyKey(incidentId, lotOrLineId)
        if (!appliedKeys.add(key)) return false
        while (appliedKeys.size > MAX_APPLIED_KEYS) {
            val first = appliedKeys.iterator()
            if (first.hasNext()) {
                first.next()
                first.remove()
            } else {
                break
            }
        }
        return true
    }

    fun recordReceipt(receipt: CombatLossReceipt) {
        if (lossReceipts.any { it.incidentId == receipt.incidentId && it.lotOrLineId == receipt.lotOrLineId }) return
        lossReceipts.add(receipt)
        while (lossReceipts.size > MAX_LOSS_RECEIPTS) lossReceipts.removeAt(0)
    }

    fun recordDefeatWarning(systemId: String?, fleetId: String, now: Long) {
        if (systemId.isNullOrBlank()) return
        defeatWarnings.removeAll { it.systemId == systemId && it.fleetId == fleetId }
        defeatWarnings.add(RecentDefeatWarning(systemId, fleetId, now))
        while (defeatWarnings.size > MAX_WARNINGS) defeatWarnings.removeAt(0)
    }

    fun defeatWarningFor(fleetId: String, systemId: String?, daysSince: (Long) -> Float): RecentDefeatWarning? {
        if (systemId.isNullOrBlank()) return null
        defeatWarnings.removeAll { daysSince(it.recordedAt) > CombatResolutionRules.DEFEAT_WARNING_DAYS }
        return defeatWarnings.firstOrNull { it.fleetId == fleetId && it.systemId == systemId }
    }

    fun quarantineLoot(fleetOrCarrierKey: String, commodityId: String, quantity: Float) {
        if (quantity <= 0.01f) return
        val map = quarantinedByFleet.getOrPut(fleetOrCarrierKey) { HashMap() }
        map.merge(commodityId, quantity) { a, b -> a + b }
    }

    /** Sets exact quarantined balance (capped by post-battle non-order excess), clearing the entry when <= 0.01. */
    fun setQuarantined(fleetOrCarrierKey: String, commodityId: String, quantity: Float) {
        if (quantity <= 0.01f) {
            val map = quarantinedByFleet[fleetOrCarrierKey] ?: return
            map.remove(commodityId)
            if (map.isEmpty()) quarantinedByFleet.remove(fleetOrCarrierKey)
            return
        }
        quarantinedByFleet.getOrPut(fleetOrCarrierKey) { HashMap() }[commodityId] = quantity
    }

    /** Clamps quarantined balance for [commodityId] to [currentCargoQty] (e.g. after pickup/transfer/loss). */
    fun syncQuarantineToCargo(fleetOrCarrierKey: String, commodityId: String, currentCargoQty: Float) {
        val map = quarantinedByFleet[fleetOrCarrierKey] ?: return
        val existing = map[commodityId] ?: return
        val clamped = minOf(existing, currentCargoQty.coerceAtLeast(0f))
        if (clamped <= 0.01f) {
            map.remove(commodityId)
            if (map.isEmpty()) quarantinedByFleet.remove(fleetOrCarrierKey)
        } else {
            map[commodityId] = clamped
        }
    }

    /** Reduces quarantined balance after cargo leaves the fleet explicitly. */
    fun consumeQuarantine(fleetOrCarrierKey: String, commodityId: String, removedQty: Float) {
        if (removedQty <= 0f) return
        val map = quarantinedByFleet[fleetOrCarrierKey] ?: return
        val existing = map[commodityId] ?: return
        val left = (existing - removedQty).coerceAtLeast(0f)
        if (left <= 0.01f) {
            map.remove(commodityId)
            if (map.isEmpty()) quarantinedByFleet.remove(fleetOrCarrierKey)
        } else {
            map[commodityId] = left
        }
    }

    fun quarantinedQuantity(fleetOrCarrierKey: String, commodityId: String): Float =
        quarantinedByFleet[fleetOrCarrierKey]?.get(commodityId) ?: 0f

    fun clearQuarantine(fleetOrCarrierKey: String) {
        quarantinedByFleet.remove(fleetOrCarrierKey)
    }

    fun resolve(incident: PendingCombatIncident, outcome: CombatOutcome) {
        incident.outcome = outcome
        incident.resolved = true
        incident.dirty = false
        while (pending.size > MAX_PENDING_HISTORY) {
            val oldestResolved = pending.entries.firstOrNull { it.value.resolved } ?: break
            pending.remove(oldestResolved.key)
        }
    }

    fun pruneExpiredWarnings(daysSince: (Long) -> Float) {
        defeatWarnings.removeAll { daysSince(it.recordedAt) > CombatResolutionRules.DEFEAT_WARNING_DAYS }
    }

    @Suppress("SENSELESS_COMPARISON")
    private fun readResolve(): Any {
        if (pending == null) pending = LinkedHashMap()
        if (appliedKeys == null) appliedKeys = LinkedHashSet()
        if (lossReceipts == null) lossReceipts = ArrayList()
        if (defeatWarnings == null) defeatWarnings = ArrayList()
        if (quarantinedByFleet == null) quarantinedByFleet = HashMap()
        return this
    }

    companion object {
        private const val serialVersionUID = 1L
        private const val MAX_APPLIED_KEYS = 512
        private const val MAX_LOSS_RECEIPTS = 200
        private const val MAX_WARNINGS = 64
        private const val MAX_PENDING_HISTORY = 128
    }
}
