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
    /** True while [fleetId] carries a loot dispatch or has a procurement or transfer order. */
    fun busy(fleetId: String): Boolean =
        LootDispatchManager.get().isCarrying(fleetId) ||
            ProcurementManager.get().orderOf(fleetId) != null ||
            TransferManager.get().orderOf(fleetId) != null

    /** Task groups that may take a new order. */
    fun isFree(fleet: CampaignFleetAPI): Boolean = !busy(fleet.id) && NexBridge.intel(fleet) != null

    /** True while an order holds [fleetId] instead of auto-trade; an order still waiting for the trade cargo to sell does not. */
    fun holds(fleetId: String): Boolean = ProcurementManager.get().holds(fleetId) || TransferManager.get().holds(fleetId)

    /** True while an order waits for auto-trading [fleetId] to sell what it carries. */
    fun waitsFor(fleetId: String): Boolean = ProcurementManager.get().waitsFor(fleetId) || TransferManager.get().waitsFor(fleetId)

    /** The player stopped auto-trading [fleet]: an order that waited for it sets off now. Returns false when none waited. */
    fun takeOverWaiting(fleet: CampaignFleetAPI): Boolean =
        ProcurementManager.get().takeOverWaiting(fleet) || TransferManager.get().takeOverWaiting(fleet)

    /** An auto-trading group with cargo of a trade aboard, or leftover cargo to sell first. */
    fun sellingTradeCargo(fleet: CampaignFleetAPI): Boolean {
        val agent = AutoTradeManager.get().agent(fleet.id) ?: return false
        return agent.phase == AgentPhase.TO_DEST || agent.phase == AgentPhase.OFFLOADING
    }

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
