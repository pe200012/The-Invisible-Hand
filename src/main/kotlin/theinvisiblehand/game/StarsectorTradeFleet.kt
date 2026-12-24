package theinvisiblehand.game

import com.fs.starfarer.api.campaign.CampaignFleetAPI
import com.fs.starfarer.api.campaign.FleetAssignment
import com.fs.starfarer.api.campaign.SectorEntityToken
import com.fs.starfarer.api.util.Misc
import theinvisiblehand.autotrade.ActivityText
import theinvisiblehand.autotrade.AutoTradeManager
import theinvisiblehand.config.ModSettings
import theinvisiblehand.core.autotrade.Activity
import theinvisiblehand.core.autotrade.TradeFleet
import theinvisiblehand.core.trade.FleetLogistics

/** [TradeFleet] backed by a Nexerelin special task group fleet. */
class StarsectorTradeFleet(val fleet: CampaignFleetAPI) : TradeFleet {
    override val id: String get() = fleet.id
    override val name: String get() = fleet.name

    override fun logistics(): FleetLogistics {
        val cargo = Fleets.cargo(fleet)
        return FleetLogistics(
            cargoSpaceLeft = cargo.spaceLeft,
            fuelSpaceLeft = (cargo.maxFuel - cargo.fuel).coerceAtLeast(0f),
            fuelPerLy = fleet.logistics.fuelCostPerLightYear,
        )
    }

    override fun quantityOf(commodityId: String): Float = fleet.cargo.getCommodityQuantity(commodityId)

    override fun quarantinedQuantityOf(commodityId: String): Float =
        CombatReconciler.get().quarantinedQuantity(
            fleet.id,
            commodityId,
            AutoTradeManager.get().agent(fleet.id)?.carrierEpoch,
        )

    override fun addCargo(commodityId: String, quantity: Float) = Fleets.cargo(fleet).addCommodity(commodityId, quantity)

    override fun removeCargo(commodityId: String, quantity: Float) {
        fleet.cargo.removeCommodity(commodityId, quantity)
        fleet.cargo.removeEmptyStacks()
    }

    override fun hasCargoToOffload(): Boolean = CargoRules.hasLooseCargo(fleet.cargo)

    override fun cargoFull(): Boolean = Fleets.cargo(fleet).spaceLeft <= 0f

    /** The hold's size, what the ships hold together and what is aboard, for the log. */
    fun holdReport(): String {
        val cargo = fleet.cargo
        val ships = fleet.fleetData.membersListCopy.sumOf { it.cargoCapacity.toDouble() }.toInt()
        val aboard = cargo.stacksCopy.joinToString { "${it.commodityId ?: it.displayName} ${it.size.toInt()}" }
        return "hold ${cargo.maxCapacity.toInt()} (ships $ships), used ${cargo.spaceUsed.toInt()}: $aboard"
    }

    /** Requires the same non-null containing location, a live target, no hyperspace transition and no active battle. */
    override fun isAt(marketId: String): Boolean {
        val target = StarsectorTradeMarkets.entity(marketId) ?: return false
        val fleetLoc = fleet.containingLocation
        val targetLoc = target.containingLocation
        return isSameLocationArrival(
            hasContainer = fleetLoc != null && targetLoc != null,
            sameContainer = fleetLoc === targetLoc,
            fleetActive = fleet.isAlive && !fleet.isExpired,
            targetExpired = target.isExpired,
            inTransition = fleet.isInHyperspaceTransition,
            inBattle = fleet.battle != null,
            distance = Misc.getDistance(fleet.location, target.location),
            arrival = ModSettings.current.behavior.arrivalDistance,
        )
    }

    override fun systemId(): String? = fleet.starSystem?.id

    override fun idleMarketId(): String? = fleet.memoryWithoutUpdate.getString(AutoTradeManager.MEM_IDLE_MARKET)

    override fun effectiveCombatDp(): Float = FleetEscort.effectiveCombatDP(fleet)

    override fun isFleeingOrInBattle(): Boolean = !FleetDutyPolicy.canModifyAssignments(fleet)

    override fun hyperspacePositionLy(): Pair<Float, Float> {
        val loc = fleet.locationInHyperspace
        val perLy = Misc.getUnitsPerLightYear()
        return loc.x / perLy to loc.y / perLy
    }

    override fun travelTo(marketId: String, activity: Activity) {
        val target = StarsectorTradeMarkets.entity(marketId) ?: return
        if (!FleetDutyPolicy.canModifyAssignments(fleet)) return
        Fleets.goTo(fleet, target, ActivityText.of(activity))
        val from = ActivityText.origin(activity)
        NexBridge.showActivity(fleet, ActivityText.status(activity), from, target, ModSettings.current.behavior.taskTimeLimitDays)
    }

    override fun hold(marketId: String?, activity: Activity) {
        val target = marketId?.let { StarsectorTradeMarkets.entity(it) } ?: fleet
        if (!FleetDutyPolicy.canModifyAssignments(fleet)) return
        val text = ActivityText.of(activity)
        val current = fleet.currentAssignment
        if (current != null && current.assignment == FleetAssignment.ORBIT_PASSIVE && current.target === target && current.onCompletion == null) {
            current.actionText = text
        } else {
            fleet.clearAssignments()
            fleet.addAssignment(FleetAssignment.ORBIT_PASSIVE, target, ORDER_DAYS, text)
        }
        val from = ActivityText.origin(activity)
        NexBridge.showActivity(fleet, ActivityText.status(activity), from, target, ModSettings.current.behavior.taskTimeLimitDays)
    }

    companion object {
        private const val ORDER_DAYS = 999f

        internal fun isSameLocationArrival(
            hasContainer: Boolean,
            sameContainer: Boolean,
            fleetActive: Boolean,
            targetExpired: Boolean,
            inTransition: Boolean,
            inBattle: Boolean,
            distance: Float,
            arrival: Float,
        ): Boolean =
            hasContainer &&
                sameContainer &&
                fleetActive &&
                !targetExpired &&
                !inTransition &&
                !inBattle &&
                distance < arrival * 3f
    }
}
