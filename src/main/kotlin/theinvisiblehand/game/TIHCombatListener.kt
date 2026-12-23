package theinvisiblehand.game

import com.fs.starfarer.api.campaign.BattleAPI
import com.fs.starfarer.api.campaign.CampaignEventListener.FleetDespawnReason
import com.fs.starfarer.api.campaign.CampaignFleetAPI
import com.fs.starfarer.api.campaign.listeners.FleetEventListener
import com.fs.starfarer.api.util.Misc
import theinvisiblehand.core.combat.DespawnKind
import java.io.Serializable

/**
 * Lightweight persisted [FleetEventListener] holding only stable ids and generation token.
 * Never holds strong references to fleets, managers, battles or closures.
 * Callbacks only record candidate events and dirty flags; they never mutate listener lists,
 * write off assets, or move cargo directly.
 */
class TIHCombatListener(
    val fleetId: String,
    val carrierEpoch: String?,
    var retired: Boolean = false,
) : FleetEventListener, Serializable {

    override fun reportBattleOccurred(fleet: CampaignFleetAPI?, primaryWinner: CampaignFleetAPI?, battle: BattleAPI?) {
        if (retired || fleet == null || fleet.id != fleetId) return
        val shipLoss = runCatching {
            Misc.getSnapshotMembersLost(fleet).mapNotNull { it?.id }
        }.getOrDefault(emptyList())
        val currentCargo = snapshotCargo(fleet)
        val groupId = NexBridge.groupId(fleet)
        CombatReconciler.get().onBattleOccurred(
            fleetId = fleetId,
            groupId = groupId,
            carrierEpoch = carrierEpoch,
            shipLossObserved = shipLoss.isNotEmpty() || fleet.fleetData?.membersListCopy.isNullOrEmpty(),
            lostMemberIds = shipLoss,
            currentCargo = currentCargo,
            systemId = fleet.starSystem?.id,
        )
    }

    override fun reportFleetDespawnedToListener(fleet: CampaignFleetAPI?, reason: FleetDespawnReason?, param: Any?) {
        if (retired || fleet == null || fleet.id != fleetId) return
        val kind = mapDespawnReason(reason)
        val currentCargo = snapshotCargo(fleet)
        val groupId = NexBridge.groupId(fleet)
        CombatReconciler.get().onFleetDespawned(
            fleetId = fleetId,
            groupId = groupId,
            carrierEpoch = carrierEpoch,
            despawnKind = kind,
            currentCargo = currentCargo,
            systemId = fleet.starSystem?.id,
        )
    }

    companion object {
        private const val serialVersionUID = 1L

        internal fun mapDespawnReason(reason: FleetDespawnReason?): DespawnKind = when (reason) {
            FleetDespawnReason.DESTROYED_BY_BATTLE -> DespawnKind.DESTROYED_BY_BATTLE
            FleetDespawnReason.NO_MEMBERS -> DespawnKind.NO_MEMBERS
            FleetDespawnReason.REACHED_DESTINATION -> DespawnKind.REACHED_DESTINATION
            null -> DespawnKind.NONE
            else -> DespawnKind.OTHER
        }

        /** Captures pure string->quantity cargo summary without holding any game object reference. */
        internal fun snapshotCargo(fleet: CampaignFleetAPI): Map<String, Float> {
            val out = LinkedHashMap<String, Float>()
            val cargo = runCatching { fleet.cargo }.getOrNull() ?: return out
            for (stack in cargo.stacksCopy) {
                val key = CargoRules.keyOf(stack) ?: continue
                val id = encodeKey(key.kind.name, key.id, key.data)
                out.merge(id, stack.size) { a, b -> a + b }
            }
            return out
        }

        internal fun encodeKey(kind: String, id: String, data: String?): String =
            if (data.isNullOrEmpty()) "$kind:$id" else "$kind:$id|$data"

        /**
         * Pure registration planner: ensures exactly one active listener for `(fleetId, carrierEpoch)`.
         * Marks stale generations `retired = true` and returns them for deferred removal outside callbacks.
         */
        internal fun planRegistration(
            existing: List<TIHCombatListener>,
            fleetId: String,
            carrierEpoch: String?,
        ): Pair<Boolean, List<TIHCombatListener>> {
            var hasCurrent = false
            val stale = ArrayList<TIHCombatListener>()
            for (listener in existing) {
                if (listener.fleetId == fleetId && listener.carrierEpoch == carrierEpoch && !listener.retired && !hasCurrent) {
                    hasCurrent = true
                } else {
                    listener.retired = true
                    stale += listener
                }
            }
            return (!hasCurrent) to stale
        }

        /**
         * Registers (or deduplicates) a listener for `(fleet.id, carrierEpoch)`.
         * Safe to call on load and takeover; marks obsolete generations retired and queues deferred removal.
         */
        fun ensureRegistered(fleet: CampaignFleetAPI, carrierEpoch: String?) {
            val existing = fleet.eventListeners.filterIsInstance<TIHCombatListener>()
            val (shouldAdd, stale) = planRegistration(existing, fleet.id, carrierEpoch)
            if (shouldAdd) {
                fleet.addEventListener(TIHCombatListener(fleet.id, carrierEpoch))
            }
            if (stale.isNotEmpty()) {
                CombatReconciler.get().scheduleRetiredCleanup(fleet.id)
            }
        }

        /** Removes only retired [TIHCombatListener] instances; call strictly outside battle/despawn callbacks. */
        fun removeRetired(fleet: CampaignFleetAPI) {
            val toRemove = fleet.eventListeners.filterIsInstance<TIHCombatListener>().filter { it.retired }
            for (listener in toRemove) fleet.removeEventListener(listener)
        }

        /** Marks all our listeners on [fleet] retired and queues deferred cleanup. */
        fun retireAll(fleet: CampaignFleetAPI) {
            val existing = fleet.eventListeners.filterIsInstance<TIHCombatListener>()
            if (existing.isEmpty()) return
            for (listener in existing) listener.retired = true
            CombatReconciler.get().scheduleRetiredCleanup(fleet.id)
        }
    }
}
