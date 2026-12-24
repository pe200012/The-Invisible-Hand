package theinvisiblehand.logistics

import com.fs.starfarer.api.campaign.CampaignFleetAPI
import theinvisiblehand.autotrade.AutoTradeManager
import theinvisiblehand.core.autotrade.AgentPhase
import theinvisiblehand.core.dispatch.CargoKey
import theinvisiblehand.core.dispatch.CargoKind
import theinvisiblehand.core.dispatch.CargoRoom
import theinvisiblehand.dispatch.LootDispatchManager
import theinvisiblehand.game.CargoRules
import theinvisiblehand.game.Fleets
import theinvisiblehand.game.NexBridge
import theinvisiblehand.procurement.ProcurementManager
import theinvisiblehand.transfer.TransferManager

/**
 * A task group takes one logistics order at a time: a loot dispatch, a procurement order or a storage
 * transfer. An auto-trading group finishes selling its trade cargo first, then the order holds it and
 * hands it back to auto-trade afterwards.
 */
object Logistics {
    /** Unified carrier ownership state for a special task group. */
    enum class FleetClaim {
        FREE,
        AUTO_TRADE_IDLE,
        AUTO_TRADE_CARGO,
        LOOT_DISPATCH,
        PROCUREMENT,
        TRANSFER,
        UNINTERRUPTIBLE,
    }

    /** True while [fleetId] carries or is reserved for a loot dispatch (including TO_SITE). */
    fun isDispatched(fleetId: String, excludeOrderId: String? = null): Boolean =
        LootDispatchManager.get().isCarrying(fleetId, excludeOrderId)

    /** True while [fleetId] carries a loot dispatch or has a procurement or transfer order. */
    fun busy(fleetId: String, excludeOrderId: String? = null): Boolean =
        isDispatched(fleetId, excludeOrderId) ||
            ProcurementManager.get().orderOf(fleetId)?.takeIf { it.id != excludeOrderId } != null ||
            TransferManager.get().orderOf(fleetId)?.takeIf { it.id != excludeOrderId } != null

    /** True when [fleetId] is blocked from starting auto-trade by an active or pending logistics assignment. */
    fun blocksAutoTrade(fleetId: String): Boolean =
        isDispatched(fleetId) || holds(fleetId) || waitsFor(fleetId)

    /**
     * Pure ownership-handoff check (M01): excludes only the single order currently releasing [fleetId]
     * while strictly rejecting any third-party dispatch, procurement or transfer holder.
     */
    internal fun canResumeAutoTrade(
        dispatchedOrderIds: Collection<String>,
        procurementHeldOrderIds: Collection<String>,
        transferHeldOrderIds: Collection<String>,
        releasingOrderId: String?,
    ): Boolean =
        dispatchedOrderIds.none { it != releasingOrderId } &&
            procurementHeldOrderIds.none { it != releasingOrderId } &&
            transferHeldOrderIds.none { it != releasingOrderId }

    fun blocksAutoTradeResume(fleetId: String, releasingOrderId: String? = null): Boolean =
        isDispatched(fleetId, releasingOrderId) || holds(fleetId, releasingOrderId)

    /** Task groups that may take a new procurement or transfer order now. */
    fun isFree(fleet: CampaignFleetAPI): Boolean =
        !busy(fleet.id) &&
            NexBridge.intel(fleet) != null &&
            NexBridge.mayInterrupt(fleet) &&
            theinvisiblehand.game.FleetDutyPolicy.canModifyAssignments(fleet) &&
            !theinvisiblehand.game.CombatReconciler.get().isFrozen(fleet.id)

    /**
     * Task groups that may take a loot dispatch immediately. Groups carrying auto-trade cargo,
     * fleeing, engaged in battle, or frozen pending reconciliation are rejected.
     */
    fun canAcceptDispatch(fleet: CampaignFleetAPI): Boolean =
        canAcceptDispatch(
            busy = busy(fleet.id),
            isTaskGroup = NexBridge.intel(fleet) != null,
            mayInterrupt = NexBridge.mayInterrupt(fleet) &&
                theinvisiblehand.game.FleetDutyPolicy.canModifyAssignments(fleet) &&
                !theinvisiblehand.game.CombatReconciler.get().isFrozen(fleet.id),
            carryingTradeCargo = sellingTradeCargo(fleet),
        )

    internal fun canAcceptDispatch(
        busy: Boolean,
        isTaskGroup: Boolean,
        mayInterrupt: Boolean,
        carryingTradeCargo: Boolean,
    ): Boolean = !busy && isTaskGroup && mayInterrupt && !carryingTradeCargo

    fun claimOf(fleet: CampaignFleetAPI): FleetClaim = when {
        isDispatched(fleet.id) -> FleetClaim.LOOT_DISPATCH
        ProcurementManager.get().holds(fleet.id) -> FleetClaim.PROCUREMENT
        TransferManager.get().holds(fleet.id) -> FleetClaim.TRANSFER
        sellingTradeCargo(fleet) -> FleetClaim.AUTO_TRADE_CARGO
        !NexBridge.mayInterrupt(fleet) -> FleetClaim.UNINTERRUPTIBLE
        AutoTradeManager.get().isTrading(fleet.id) -> FleetClaim.AUTO_TRADE_IDLE
        else -> FleetClaim.FREE
    }

    /** True while an order holds [fleetId] instead of auto-trade; an order still waiting for the trade cargo to sell does not. */
    fun holds(fleetId: String, excludeOrderId: String? = null): Boolean =
        ProcurementManager.get().holds(fleetId, excludeOrderId) || TransferManager.get().holds(fleetId, excludeOrderId)

    /** True while an order waits for auto-trading [fleetId] to sell what it carries. */
    fun waitsFor(fleetId: String): Boolean = ProcurementManager.get().waitsFor(fleetId) || TransferManager.get().waitsFor(fleetId)

    /** The player stopped auto-trading [fleet]: an order that waited for it sets off now. Returns false when none waited. */
    fun takeOverWaiting(fleet: CampaignFleetAPI): Boolean =
        ProcurementManager.get().takeOverWaiting(fleet) || TransferManager.get().takeOverWaiting(fleet)

    /** A group with trade cargo aboard, leftover cargo to sell, or any open lot still tracked in [LotLedger] (M02). */
    fun sellingTradeCargo(fleet: CampaignFleetAPI): Boolean {
        val hasOpenLots = AutoTradeManager.get().lotLedger().hasOpenFor(fleet.id)
        val agent = AutoTradeManager.get().agent(fleet.id)
        return if (agent == null) {
            hasOpenLots
        } else {
            hasTradeCargo(agent.phase, agent.cargoCost, hasOpenLots)
        }
    }

    internal fun hasTradeCargo(phase: AgentPhase, cargoCost: Float, hasOpenLots: Boolean = false): Boolean =
        hasOpenLots || phase == AgentPhase.TO_DEST || phase == AgentPhase.OFFLOADING || (phase == AgentPhase.TO_SOURCE && cargoCost > 0f)

    /**
     * The group's free room. A group still selling trade cargo counts the room that cargo frees: the goods
     * of the leg it carries, or the leftover commodities it is selling off.
     */
    fun roomFor(fleet: CampaignFleetAPI): CargoRoom {
        val cargo = Fleets.cargo(fleet)
        val room = CargoRules.room(cargo)
        val agent = AutoTradeManager.get().agent(fleet.id) ?: return room
        val freed: Map<CargoKey, Float> = when (agent.phase) {
            AgentPhase.TO_DEST -> agent.leg?.goods().orEmpty().map { (id, n) -> CargoKey(CargoKind.COMMODITY, id) to n.toFloat() }.toMap()
            AgentPhase.OFFLOADING -> cargo.stacksCopy.filter { CargoRules.isLooseCommodity(it) }
                .mapNotNull { stack -> CargoRules.keyOf(stack)?.let { it to stack.size } }.toMap()
            else -> emptyMap()
        }
        if (freed.isEmpty()) return room
        val load = CargoRules.load(freed)
        return CargoRoom(
            minOf(room.cargo + load.cargo, cargo.maxCapacity),
            minOf(room.fuel + load.fuel, cargo.maxFuel),
            minOf(room.personnel + load.personnel, cargo.maxPersonnel),
        )
    }
}
