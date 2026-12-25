package theinvisiblehand.dispatch

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.CampaignFleetAPI
import com.fs.starfarer.api.campaign.SectorEntityToken
import com.fs.starfarer.api.campaign.econ.MarketAPI
import com.fs.starfarer.api.impl.campaign.fleets.FleetFactoryV3
import com.fs.starfarer.api.impl.campaign.fleets.FleetParamsV3
import com.fs.starfarer.api.impl.campaign.fleets.RouteLocationCalculator
import com.fs.starfarer.api.impl.campaign.ids.Factions
import com.fs.starfarer.api.impl.campaign.ids.FleetTypes
import com.fs.starfarer.api.util.Misc
import theinvisiblehand.autotrade.AutoTradeManager
import theinvisiblehand.config.ModSettings
import theinvisiblehand.core.dispatch.CargoRoom
import theinvisiblehand.core.dispatch.CarrierKind
import theinvisiblehand.core.dispatch.DispatchEstimates
import theinvisiblehand.core.dispatch.DispatchMode
import theinvisiblehand.game.CargoRules
import theinvisiblehand.game.Fleets
import theinvisiblehand.game.GameMode
import theinvisiblehand.game.BalancePolicy
import theinvisiblehand.game.Markets
import theinvisiblehand.game.NexBridge
import theinvisiblehand.game.StarsectorTradeMarkets
import theinvisiblehand.game.TravelTime
import theinvisiblehand.logistics.Logistics
import theinvisiblehand.text.Text

/** Who can collect a dispatch from its site and deliver it. */
sealed class Carrier {
    abstract val kind: CarrierKind
    abstract val fleet: CampaignFleetAPI
    abstract val name: String

    /** Share of the sale proceeds the carrier keeps. */
    abstract val feeRate: Float

    fun room(): CargoRoom = CargoRules.room(Fleets.cargo(fleet))

    /** Whether the carrier can still take the job when the player books it. */
    abstract fun isAvailable(): Boolean

    /** Days from where the carrier is now to [pickup]. */
    abstract fun daysTo(pickup: SectorEntityToken): Float

    /** What the player pays when booking a trip from [pickup] to [target] with [units] of cargo. */
    abstract fun tripCost(pickup: SectorEntityToken, target: SectorEntityToken, mode: DispatchMode, units: Float): Float

    /**
     * Freighters hired at [origin], the market nearest the pickup. [fleet] is assembled when the dialog
     * opens, so its holds are known, and joins the sector only when the trip is booked.
     * In Extended Mode, [escortFP] combat points are attached and charged a non-refundable escort fee.
     */
    class Courier(
        val origin: MarketAPI,
        override val fleet: CampaignFleetAPI,
        val escortFP: Int = 0,
    ) : Carrier() {
        override val kind = CarrierKind.COURIER
        override val name: String get() = fleet.name
        override val feeRate: Float = ModSettings.current.dispatch.courierFeeRate

        /** Its fleet is not in the sector before booking, so only its market is checked. */
        override fun isAvailable(): Boolean = Markets.isTradeable(origin, Global.getSector().playerFaction)

        override fun daysTo(pickup: SectorEntityToken): Float = TravelTime.days(fleet, origin.primaryEntity, pickup)

        /** Supplies and fuel burned across origin -> pickup -> target. */
        fun burnCost(pickup: SectorEntityToken, target: SectorEntityToken): Float {
            val start = origin.primaryEntity
            val scale = TravelTime.scale(fleet)
            val days = (RouteLocationCalculator.getTravelDays(start, pickup) + RouteLocationCalculator.getTravelDays(pickup, target)) * scale
            val ly = Misc.getDistanceLY(start, pickup) + Misc.getDistanceLY(pickup, target)
            val costs = StarsectorTradeMarkets.forFaction(Global.getSector().playerFaction).unitCosts()
            return DispatchEstimates.tripCost(
                days, ly, fleet.logistics.totalSuppliesPerDay, fleet.logistics.fuelCostPerLightYear, costs.supplies, costs.fuel,
            )
        }

        /** Non-refundable escort hiring fee when fleets fly unshielded (`max(5000, burnCost * 0.25)`). */
        fun escortFee(pickup: SectorEntityToken, target: SectorEntityToken): Float =
            DispatchEstimates.courierEscortCost(BalancePolicy.unshieldedFleets(), escortFP, burnCost(pickup, target))

        /** Fuel and supplies for both legs, storage freight when storing, plus unshielded escort hire fee. */
        override fun tripCost(pickup: SectorEntityToken, target: SectorEntityToken, mode: DispatchMode, units: Float): Float {
            val deliveryLy = Misc.getDistanceLY(pickup, target)
            val burn = burnCost(pickup, target)
            val freight = if (mode == DispatchMode.STORE) {
                DispatchEstimates.storeFee(units, deliveryLy, ModSettings.current.dispatch.courierStoreFeePerUnitLy)
            } else {
                0f
            }
            return burn + freight + DispatchEstimates.courierEscortCost(BalancePolicy.unshieldedFleets(), escortFP, burn)
        }

        /** Puts the freighters into the sector next to [origin]. */
        fun spawn() {
            val entity = origin.primaryEntity
            entity.containingLocation.addEntity(fleet)
            fleet.setLocation(entity.location.x, entity.location.y)
        }
    }

    /** One of the player's task groups; it carries for free. */
    class TaskGroup(override val fleet: CampaignFleetAPI) : Carrier() {
        override val kind = CarrierKind.TASK_GROUP
        override val name: String get() = fleet.name
        override val feeRate: Float = 0f
        val trading: Boolean get() = AutoTradeManager.get().isTrading(fleet.id)
        val carryingTradeCargo: Boolean get() = Logistics.sellingTradeCargo(fleet)

        override fun isAvailable(): Boolean =
            fleet.isAlive && Logistics.canAcceptDispatch(fleet)

        override fun daysTo(pickup: SectorEntityToken): Float = TravelTime.days(fleet, fleet, pickup)

        override fun tripCost(pickup: SectorEntityToken, target: SectorEntityToken, mode: DispatchMode, units: Float): Float = 0f
    }

    companion object {
        /**
         * Carriers that could collect at [pickup]: a courier from the nearest market (reusing [cachedCourier]
         * within one dialog session so players cannot re-roll freighter hulls), then player task groups.
         * Trading groups carrying auto-trade cargo are listed as unavailable with a clear explanation rather
         * than hijacked.
         */
        fun available(pickup: SectorEntityToken, cachedCourier: Courier? = null): List<Carrier> {
            val out = ArrayList<Carrier>()
            (cachedCourier ?: courier(pickup))?.let { out += it }
            val useTrading = ModSettings.current.dispatch.useTradingTaskGroups
            for (fleet in NexBridge.playerTaskGroups()) {
                if (Logistics.busy(fleet.id) || !NexBridge.mayInterrupt(fleet)) continue
                if (!useTrading && AutoTradeManager.get().isTrading(fleet.id)) continue
                out += TaskGroup(fleet)
            }
            return out
        }

        /** Assembles a fresh courier from [originMarketId] (used when an offline dispatch intent arrives). */
        fun courierAt(originMarketId: String, escortFP: Int): Courier? {
            val origin = Markets.byId(originMarketId)?.takeIf { Markets.isTradeable(it, Global.getSector().playerFaction) } ?: return null
            val fleet = assembleCourier(origin, escortFP.coerceAtLeast(0)) ?: return null
            return Courier(origin, fleet, escortFP.coerceAtLeast(0))
        }

        /** Delayed launches revalidate the escort and the final price together. */
        internal fun escortForLaunch(booked: Int): Int =
            if (BalancePolicy.unshieldedFleets()) {
                booked.takeIf { it > 0 } ?: ModSettings.current.dispatch.courierEscortFP.coerceAtLeast(0)
            } else 0

        private fun courier(pickup: SectorEntityToken): Courier? {
            val origin = Markets.tradeable(Global.getSector().playerFaction)
                .minByOrNull { RouteLocationCalculator.getTravelDays(it.primaryEntity, pickup) } ?: return null
            val escortFP = escortForLaunch(0)
            val fleet = assembleCourier(origin, escortFP) ?: return null
            return Courier(origin, fleet, escortFP)
        }

        /** An empty-holds freighter group flying for the player, not yet in the sector. */
        private fun assembleCourier(origin: MarketAPI, escortFP: Int): CampaignFleetAPI? {
            val points = ModSettings.current.dispatch.courierFreighterPoints.toFloat()
            val params = FleetParamsV3(
                origin.locationInHyperspace, Factions.INDEPENDENT, null, FleetTypes.TRADE_SMALL,
                escortFP.toFloat(), points, points / 4f, 0f, 0f, 0f, 0f,
            )
            val fleet = FleetFactoryV3.createFleet(params) ?: return null
            if (fleet.fleetData.membersListCopy.isEmpty()) return null
            fleet.setFaction(Factions.PLAYER, true)
            fleet.name = Text.format("dispatch.courier.fleetName", origin.name)
            fleet.isNoFactionInName = true
            fleet.setNoAutoDespawn(true)
            // Only the manifest belongs to the player; generated trade goods would otherwise be sold for free.
            fleet.cargo.clear()
            return fleet
        }
    }
}
