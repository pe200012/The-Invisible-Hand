package theinvisiblehand.logistics

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.CampaignFleetAPI
import com.fs.starfarer.api.campaign.econ.MarketAPI
import com.fs.starfarer.api.fleet.FleetMemberAPI
import com.fs.starfarer.api.util.Misc
import theinvisiblehand.core.dispatch.CargoKey
import theinvisiblehand.core.logistics.Haul
import theinvisiblehand.dispatch.DispatchPricing
import theinvisiblehand.game.CargoRules
import theinvisiblehand.game.Fleets
import theinvisiblehand.game.PlayerTreasury
import theinvisiblehand.game.StarsectorTradeMarkets
import theinvisiblehand.procurement.TowedShips

/**
 * What procurement and transfer orders do alike with what their task group carries: towing fees, unloading
 * into a storage, handing over to the player, and clearing out an order that ends early.
 *
 * [readyShips] is true for ships bought at a market: markets keep their ships mothballed, and the game's
 * custom production readies its ships the same way. Ships from the player's own storage keep their state.
 */
object Hauls {
    fun ships(haul: Haul): List<FleetMemberAPI> = TowedShips.get().ships(haul.id)

    /** Within reach of the player for a handover: as close as a group following the player keeps. */
    fun nextToPlayer(fleet: CampaignFleetAPI?): Boolean {
        val player = Global.getSector().playerFleet ?: return false
        return fleet != null && Fleets.arrived(fleet, player, HANDOVER_DISTANCE)
    }

    /**
     * Has the group of [handover] hail the player with the handover dialog, as a fleet that intercepts the
     * player does. Waits, returning false, while the player is in a dialog, a menu or a battle, or the group
     * is not next to the player.
     */
    fun hail(handover: Handover): Boolean {
        val sector = Global.getSector()
        val ui = sector.campaignUI
        val player = sector.playerFleet ?: return false
        if (ui.isShowingDialog || ui.isShowingMenu || ui.currentInteractionDialog != null) return false
        if (player.battle != null || player.isInHyperspaceTransition) return false
        val fleet = handover.fleet() ?: return false
        if (handover.haul() == null) return false
        return ui.showInteractionDialog(HandoverDialog(handover, back = {}, arrival = true), fleet)
    }

    /**
     * Puts the game's "!" marker over [fleet] while [on], as over a fleet a mission needs; call it every update
     * while the group heads for the player with a handover or waits for it to be taken. The marker lapses a
     * day after the last call, so a group whose order ended without clearing it does not keep it.
     */
    fun markForPlayer(fleet: CampaignFleetAPI?, on: Boolean) {
        if (fleet == null) return
        if (on) {
            Misc.makeImportant(fleet, MARK_REASON, MARK_DAYS)
        } else if (Misc.isImportantForReason(fleet.memoryWithoutUpdate, MARK_REASON)) {
            Misc.makeUnimportant(fleet, MARK_REASON)
        }
    }

    /** Adds the towing fuel for the hyperspace distance [fleet] flew since the last call. */
    fun trackTow(haul: Haul, fleet: CampaignFleetAPI) {
        val unitsPerLy = Misc.getUnitsPerLightYear()
        haul.trackTow(fleet.isInHyperspace, fleet.location.x / unitsPerLy, fleet.location.y / unitsPerLy)
    }

    /** Charges the towing fuel used so far at the player's fuel price; returns the charge. */
    fun chargeTow(haul: Haul): Float {
        val fee = haul.towFuel * StarsectorTradeMarkets.forFaction(Global.getSector().playerFaction).unitCosts().fuel
        haul.towFuel = 0f
        if (fee <= 0f) return 0f
        PlayerTreasury.charge(fee)
        haul.towFeePaid += fee
        return fee
    }

    /** Goods that left the group's holds some other way are no longer the order's to deliver. */
    fun reconcile(haul: Haul, fleet: CampaignFleetAPI) {
        for (line in haul.manifest) line.quantity = minOf(line.quantity, CargoRules.quantity(fleet.cargo, line.key))
        haul.manifest.removeAll { it.quantity <= 0f }
    }

    class Unloaded(val units: Int, val ships: List<FleetMemberAPI>)

    /** Puts everything [fleet] carries for [haul] into the storage of [market]; [onShip] runs for each ship stored. */
    fun unload(haul: Haul, fleet: CampaignFleetAPI, market: MarketAPI, readyShips: Boolean, onShip: (FleetMemberAPI) -> Unit = {}): Unloaded {
        val storage = Misc.getStorageCargo(market)
        val before = haul.manifestUnits()
        CargoRules.moveManifest(haul.manifest, fleet.cargo, storage)
        val units = before - haul.manifestUnits()
        haul.manifest.clear()
        val ships = ships(haul)
        if (ships.isNotEmpty() && storage.mothballedShips == null) storage.initMothballedShips(Global.getSector().playerFaction.id)
        for (member in ships) {
            TowedShips.get().remove(haul.id, member)
            if (readyShips) member.repairTracker.isMothballed = false
            storage.mothballedShips.addFleetMember(member)
            haul.towedShipIds.remove(member.id)
            onShip(member)
        }
        haul.storedUnits += units
        haul.storedShips += ships.size
        if (units > 0 || ships.isNotEmpty()) haul.storedAtName = market.name
        return Unloaded(units, ships)
    }

    /** Moves up to the given quantities of the goods aboard into the player's holds. Returns the units moved. */
    fun handOverGoods(haul: Haul, fleet: CampaignFleetAPI, items: Map<CargoKey, Float>): Int {
        val cargo = Global.getSector().playerFleet.cargo
        var moved = 0f
        for (line in haul.manifest) {
            val wanted = items[line.key] ?: continue
            val amount = CargoRules.move(fleet.cargo, cargo, line.key, minOf(wanted, line.quantity))
            line.quantity -= amount
            moved += amount
        }
        fleet.cargo.removeEmptyStacks()
        haul.handedUnits += moved.toInt()
        reconcile(haul, fleet)
        return moved.toInt()
    }

    /** Moves towed ships into the player's fleet while it has room; [onShip] runs for each. Returns how many joined. */
    fun handOverShips(haul: Haul, members: List<FleetMemberAPI>, readyShips: Boolean, onShip: (FleetMemberAPI) -> Unit = {}): Int {
        val player = Global.getSector().playerFleet
        val towed = TowedShips.get()
        var joined = 0
        for (member in members) {
            if (player.fleetData.membersListCopy.size >= Global.getSettings().maxShipsInFleet) break
            if (!towed.remove(haul.id, member)) continue
            if (readyShips) member.repairTracker.isMothballed = false
            player.fleetData.addFleetMember(member)
            haul.towedShipIds.remove(member.id)
            onShip(member)
            joined++
        }
        player.fleetData.syncIfNeeded()
        haul.handedShips += joined
        return joined
    }

    /** Where the cargo of an order that ended early went ([storage] null: the player's fleet), and what getting it there cost. */
    class PutAway(val storage: String?, val fee: Float, val units: Int, val ships: Int)

    /**
     * For an order that ends early: what [fleet] carries goes into the storage nearest to it, charged the
     * towing fuel so far, the towing fuel for the way there and, when goods go too, what the group would
     * burn flying there. With the group gone ([fleet] null), its goods are lost with it and the towed
     * ships go to the storage nearest the player. Without any storage, goods and ships go to the player's
     * fleet, charged the same way: left aboard, an auto-trading group would sell the goods as its own.
     * Returns null when nothing was aboard.
     */
    fun putAway(haul: Haul, fleet: CampaignFleetAPI?, readyShips: Boolean, onShip: (FleetMemberAPI) -> Unit = {}): PutAway? {
        if (fleet != null) reconcile(haul, fleet)
        val ships = ships(haul)
        val goods = fleet != null && haul.manifest.isNotEmpty()
        if (ships.isEmpty() && !goods) return null
        val player = Global.getSector().playerFleet
        val market = DispatchPricing.nearestStorage(fleet ?: player)
        var freight = 0f
        if (fleet != null) {
            val there = market?.primaryEntity ?: player
            haul.towFuel += Misc.getDistanceLY(fleet, there) * haul.towedFuelPerLy()
            if (goods) freight = DispatchPricing.burnCost(fleet, fleet, there)
        }
        val fee = chargeTow(haul) + freight
        if (freight > 0f) PlayerTreasury.charge(freight)
        if (market != null) {
            val stored = if (fleet != null) {
                unload(haul, fleet, market, readyShips, onShip)
            } else {
                storeShips(haul, market, readyShips, onShip)
            }
            return PutAway(market.name, fee, stored.units, stored.ships.size)
        }
        var units = 0
        if (fleet != null && goods) {
            val before = haul.manifestUnits()
            CargoRules.moveManifest(haul.manifest, fleet.cargo, player.cargo)
            units = before - haul.manifestUnits()
            haul.manifest.clear()
            haul.handedUnits += units
        }
        // Past the fleet's size limit too: with no storage anywhere, the ships have nowhere else to go.
        val joined = ships.count { member ->
            TowedShips.get().remove(haul.id, member).also { removed ->
                if (!removed) return@also
                if (readyShips) member.repairTracker.isMothballed = false
                player.fleetData.addFleetMember(member)
                haul.towedShipIds.remove(member.id)
                onShip(member)
            }
        }
        player.fleetData.syncIfNeeded()
        haul.handedShips += joined
        return PutAway(null, fee, units, joined)
    }

    private const val HANDOVER_DISTANCE = 600f
    private const val MARK_REASON = "tih_handover"
    private const val MARK_DAYS = 1f

    /** The towed ships of a group that is gone, into the storage of [market]; its goods went with it. */
    private fun storeShips(haul: Haul, market: MarketAPI, readyShips: Boolean, onShip: (FleetMemberAPI) -> Unit): Unloaded {
        val storage = Misc.getStorageCargo(market)
        val ships = ships(haul)
        if (ships.isNotEmpty() && storage.mothballedShips == null) storage.initMothballedShips(Global.getSector().playerFaction.id)
        for (member in ships) {
            TowedShips.get().remove(haul.id, member)
            if (readyShips) member.repairTracker.isMothballed = false
            storage.mothballedShips.addFleetMember(member)
            haul.towedShipIds.remove(member.id)
            onShip(member)
        }
        haul.storedShips += ships.size
        if (ships.isNotEmpty()) haul.storedAtName = market.name
        return Unloaded(0, ships)
    }
}
