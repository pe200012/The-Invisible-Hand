package theinvisiblehand.logistics

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.CampaignFleetAPI
import com.fs.starfarer.api.campaign.econ.MarketAPI
import com.fs.starfarer.api.fleet.FleetMemberAPI
import com.fs.starfarer.api.util.Misc
import theinvisiblehand.core.dispatch.CargoKey
import theinvisiblehand.core.logistics.Haul
import theinvisiblehand.core.logistics.TowDisposition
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

    /** Charges the towing fuel used so far at the player's fuel price using whole-credit remainder accounting; returns the charge. */
    fun chargeTow(haul: Haul): Float {
        val fee = Math.round(haul.towFuel * StarsectorTradeMarkets.forFaction(Global.getSector().playerFaction).unitCosts().fuel).toLong()
        haul.towFuel = 0f
        if (fee <= 0L) return 0f
        PlayerTreasury.chargeCredits(fee)
        haul.towFeePaid += fee.toFloat()
        return fee.toFloat()
    }

    /** Goods that left the group's holds some other way are no longer the order's to deliver. */
    fun reconcile(haul: Haul, fleet: CampaignFleetAPI) {
        for (line in haul.manifest) line.quantity = minOf(line.quantity, CargoRules.quantity(fleet.cargo, line.key))
        haul.manifest.removeAll { it.quantity <= 0f }
    }

    class Unloaded(val units: Int, val ships: List<FleetMemberAPI>)

    /** True when [fleet] is alive, out of battle and still has ships, so it should fly back instead of teleporting cargo. */
    fun canFly(fleet: CampaignFleetAPI?): Boolean =
        fleet != null && fleet.isAlive && !fleet.isExpired && fleet.battle == null && fleet.fleetData.membersListCopy.isNotEmpty()

    /** Checks capacity and duplicate-id guards before moving a towed ship into a player fleet. */
    internal fun canAddShipToFleet(currentCount: Int, maxShips: Int, existingIds: Set<String>, memberId: String): Boolean =
        currentCount < maxShips && memberId !in existingIds

    /** Checks duplicate-id guard before moving a towed ship into storage. */
    internal fun canAddShipToStorage(existingIds: Set<String>, memberId: String): Boolean = memberId !in existingIds

    /** Puts everything [fleet] carries for [haul] into the storage of [market]; [onShip] runs for each ship stored. */
    fun unload(
        haul: Haul,
        fleet: CampaignFleetAPI,
        market: MarketAPI,
        readyShips: Boolean,
        disposition: TowDisposition = TowDisposition.STORED,
        onShip: (FleetMemberAPI) -> Unit = {},
    ): Unloaded {
        val storage = Misc.getStorageCargo(market)
        val before = haul.manifestUnits()
        CargoRules.moveManifest(haul.manifest, fleet.cargo, storage)
        val units = before - haul.manifestUnits()
        haul.manifest.removeAll { it.quantity <= 0.01f }
        val ships = ships(haul)
        val storedList = ArrayList<FleetMemberAPI>()
        if (ships.isNotEmpty() && storage.mothballedShips == null) storage.initMothballedShips(Global.getSector().playerFaction.id)
        val existingIds = storage.mothballedShips?.membersListCopy?.map { it.id }?.toMutableSet() ?: HashSet()
        for (member in ships) {
            if (!canAddShipToStorage(existingIds, member.id)) {
                log.warn("Skipped duplicate ship ${member.id} when unloading ${haul.id} to ${market.id}")
                continue
            }
            if (!TowedShips.get().remove(haul.id, member, disposition)) continue
            if (readyShips) member.repairTracker.isMothballed = false
            storage.mothballedShips.addFleetMember(member)
            existingIds += member.id
            haul.towedShipIds.remove(member.id)
            storedList += member
            onShip(member)
        }
        haul.storedUnits += units
        haul.storedShips += storedList.size
        if (units > 0 || storedList.isNotEmpty()) haul.storedAtName = market.name
        return Unloaded(units, storedList)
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

    /** Moves towed ships into the player's fleet while it has room and no duplicate id; [onShip] runs for each. */
    fun handOverShips(haul: Haul, members: List<FleetMemberAPI>, readyShips: Boolean, onShip: (FleetMemberAPI) -> Unit = {}): Int {
        val player = Global.getSector().playerFleet
        val towed = TowedShips.get()
        val maxShips = Global.getSettings().maxShipsInFleet
        val existingIds = player.fleetData.membersListCopy.map { it.id }.toMutableSet()
        var joined = 0
        for (member in members) {
            if (!canAddShipToFleet(existingIds.size, maxShips, existingIds, member.id)) continue
            if (!towed.remove(haul.id, member, TowDisposition.HANDED_OVER)) continue
            if (readyShips) member.repairTracker.isMothballed = false
            player.fleetData.addFleetMember(member)
            existingIds += member.id
            haul.towedShipIds.remove(member.id)
            onShip(member)
            joined++
        }
        player.fleetData.syncIfNeeded()
        haul.handedShips += joined
        return joined
    }

    /** Where the cargo of an order that ended early went ([storage] null: the player's fleet or retained custody). */
    class PutAway(val storage: String?, val fee: Float, val units: Int, val ships: Int, val retainedShips: Int = 0)

    /**
     * Emergency recovery path only (unflyable/gone fleet or unrecoverable error).
     * Never forces ships beyond `maxShipsInFleet` into the player's fleet: excess ships stay in
     * [TowedShips] custody until the player frees room or gains storage access.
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
        if (freight > 0f) PlayerTreasury.chargeCredits(Math.round(freight.toDouble()))
        if (market != null) {
            val stored = if (fleet != null) {
                unload(haul, fleet, market, readyShips, TowDisposition.STORED, onShip)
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
            haul.manifest.removeAll { it.quantity <= 0.01f }
            haul.handedUnits += units
        }
        // Strictly respect maxShipsInFleet; retain overflow ships in TowedShips custody instead of force-adding.
        val maxShips = Global.getSettings().maxShipsInFleet
        val existingIds = player.fleetData.membersListCopy.map { it.id }.toMutableSet()
        var joined = 0
        var retained = 0
        for (member in ships) {
            if (!canAddShipToFleet(existingIds.size, maxShips, existingIds, member.id)) {
                retained++
                continue
            }
            if (!TowedShips.get().remove(haul.id, member, TowDisposition.HANDED_OVER)) continue
            if (readyShips) member.repairTracker.isMothballed = false
            player.fleetData.addFleetMember(member)
            existingIds += member.id
            haul.towedShipIds.remove(member.id)
            onShip(member)
            joined++
        }
        player.fleetData.syncIfNeeded()
        haul.handedShips += joined
        if (retained > 0) log.warn("Retained $retained towed ship(s) in custody for ${haul.id}: player fleet at maxShipsInFleet=$maxShips.")
        return PutAway(null, fee, units, joined, retained)
    }

    private const val HANDOVER_DISTANCE = 600f
    private const val MARK_REASON = "tih_handover"
    private const val MARK_DAYS = 1f
    private val log = Global.getLogger(Hauls::class.java)

    /** The towed ships of a group that is gone, into the storage of [market]; its goods went with it. */
    private fun storeShips(haul: Haul, market: MarketAPI, readyShips: Boolean, onShip: (FleetMemberAPI) -> Unit): Unloaded {
        val storage = Misc.getStorageCargo(market)
        val ships = ships(haul)
        val storedList = ArrayList<FleetMemberAPI>()
        if (ships.isNotEmpty() && storage.mothballedShips == null) storage.initMothballedShips(Global.getSector().playerFaction.id)
        val existingIds = storage.mothballedShips?.membersListCopy?.map { it.id }?.toMutableSet() ?: HashSet()
        for (member in ships) {
            if (!canAddShipToStorage(existingIds, member.id)) continue
            if (!TowedShips.get().remove(haul.id, member, TowDisposition.STORED)) continue
            if (readyShips) member.repairTracker.isMothballed = false
            storage.mothballedShips.addFleetMember(member)
            existingIds += member.id
            haul.towedShipIds.remove(member.id)
            storedList += member
            onShip(member)
        }
        haul.storedShips += storedList.size
        if (storedList.isNotEmpty()) haul.storedAtName = market.name
        return Unloaded(0, storedList)
    }
}
