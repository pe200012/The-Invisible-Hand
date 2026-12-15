package theinvisiblehand.dispatch

import com.fs.starfarer.api.EveryFrameScript
import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.CampaignEventListener.FleetDespawnReason
import com.fs.starfarer.api.campaign.CampaignFleetAPI
import com.fs.starfarer.api.campaign.FleetAssignment
import com.fs.starfarer.api.campaign.SectorEntityToken
import com.fs.starfarer.api.campaign.econ.MarketAPI
import com.fs.starfarer.api.impl.campaign.intel.MessageIntel
import com.fs.starfarer.api.util.IntervalUtil
import com.fs.starfarer.api.util.Misc
import theinvisiblehand.autotrade.AutoTradeManager
import theinvisiblehand.config.ModSettings
import theinvisiblehand.core.dispatch.CargoKey
import theinvisiblehand.core.dispatch.CarrierKind
import theinvisiblehand.core.dispatch.DispatchEstimates
import theinvisiblehand.core.dispatch.DispatchMode
import theinvisiblehand.core.dispatch.DispatchRecord
import theinvisiblehand.core.dispatch.DispatchStage
import theinvisiblehand.core.dispatch.ManifestLine
import theinvisiblehand.core.dispatch.Reroute
import theinvisiblehand.core.dispatch.singleGoodsName
import theinvisiblehand.core.time.NEVER
import theinvisiblehand.core.time.daysSinceOrInfinity
import theinvisiblehand.game.CampaignClock
import theinvisiblehand.game.CargoRules
import theinvisiblehand.game.Fleets
import theinvisiblehand.game.Markets
import theinvisiblehand.game.NexBridge
import theinvisiblehand.game.PlayerTreasury
import theinvisiblehand.text.Text
import java.io.Serializable

/**
 * Drives loot dispatches: the player packs cargo into a site, a carrier collects it and sells or
 * stores it. One instance lives in the sector's persistent data and runs as a sector script.
 * Saved: never rename or move this class.
 */
class LootDispatchManager private constructor() : EveryFrameScript, Serializable {

    private var records: LinkedHashMap<String, DispatchRecord> = LinkedHashMap()

    /** When the last dispatch was booked; the ability's cooldown runs from here. */
    private var lastBookedAt: Long = NEVER

    @Transient
    private var interval: IntervalUtil? = null

    fun activeCount(): Int = records.size

    fun record(id: String?): DispatchRecord? = id?.let { records[it] }

    fun daysSinceLastBooking(): Float = CampaignClock.daysSinceOrInfinity(lastBookedAt)

    /** True while [fleetId] is a task group on its way to a site or with cargo aboard. */
    fun isCarrying(fleetId: String): Boolean = records.values.any {
        it.carrier == CarrierKind.TASK_GROUP && it.fleetId == fleetId &&
            (it.stage == DispatchStage.TO_SITE || it.stage == DispatchStage.TRAVELING || it.stage == DispatchStage.DROPPING)
    }

    /** The player can still change where the cargo goes, or call the carrier off. */
    fun hasOrders(record: DispatchRecord) = record.stage == DispatchStage.TO_SITE || record.stage == DispatchStage.TRAVELING

    fun hasCargoAboard(record: DispatchRecord) = record.stage == DispatchStage.TRAVELING || record.stage == DispatchStage.DROPPING

    /** The dispatch [fleet] is on its way to collect or has the cargo of. */
    fun carriedBy(fleet: CampaignFleetAPI): DispatchRecord? =
        records.values.firstOrNull { it.fleetId == fleet.id && (hasOrders(it) || hasCargoAboard(it)) }

    /** The player gave the task group carrying [record] other orders, which it now follows. */
    fun isReassigned(record: DispatchRecord): Boolean =
        record.carrier == CarrierKind.TASK_GROUP && Fleets.byId(record.fleetId)?.let { !NexBridge.holdsHaulTask(it) } == true

    /** Where the cargo of [record] is now: its site, or the carrier that has it aboard. */
    fun cargoLocation(record: DispatchRecord): SectorEntityToken? = CargoSites.byId(record.siteId) ?: Fleets.byId(record.fleetId)

    /**
     * Moves [items] out of the player's cargo into a cache in orbit of [anchor], or a drop where the player
     * is when there is no anchor, and sends [carrier] for it. [tripCost] was already charged and is only
     * reported. Returns null when none of the items are in the player's cargo any more.
     */
    fun book(
        items: Map<CargoKey, Float>,
        anchor: SectorEntityToken?,
        carrier: Carrier,
        targetMarketId: String,
        mode: DispatchMode,
        tripCost: Float,
    ): DispatchRecord? {
        val player = Global.getSector().playerFleet
        val manifest = CargoRules.take(player.cargo, items)
        if (manifest.isEmpty()) return null
        val record = DispatchRecord("tih_dispatch_${Misc.genUID()}", CampaignClock.now())
        record.manifest = manifest
        record.bookedManifest = manifest.mapTo(ArrayList()) { ManifestLine(it.kind, it.id, it.data, it.quantity) }
        val at = player.location
        val site = if (anchor != null) {
            CargoSites.buildCache(anchor, at, record.id)
        } else {
            CargoSites.drop(player.containingLocation, at.x + SITE_OFFSET, at.y + SITE_OFFSET, record.id)
        }
        placeAt(record, site)
        records[record.id] = record
        lastBookedAt = CampaignClock.now()
        send(record, carrier, targetMarketId, mode, tripCost)
        LootDispatchIntel.add(record.id)
        return record
    }

    /** Sends [carrier] to the site of an orphaned dispatch; [tripCost] was already charged. */
    fun reassign(recordId: String, carrier: Carrier, targetMarketId: String, mode: DispatchMode, tripCost: Float): Boolean {
        val record = records[recordId]?.takeIf { it.stage == DispatchStage.ORPHANED } ?: return false
        if (CargoSites.byId(record.siteId) == null) return false
        send(record, carrier, targetMarketId, mode, tripCost)
        return true
    }

    /** Hands the site's cargo to the player and ends the dispatch; a carrier on its way turns back. */
    fun retrieve(recordId: String): Int {
        val record = records[recordId] ?: return 0
        val site = CargoSites.byId(record.siteId) ?: return 0
        val units = record.manifestUnits()
        CargoRules.put(record.manifest, Global.getSector().playerFleet.cargo)
        record.manifest.clear()
        record.returnedUnits += units
        CargoSites.remove(site)
        record.siteId = null
        Fleets.byId(record.fleetId)?.let { release(record, it) }
        end(record, "dispatch.intel.end.retrieved")
        return units
    }

    /** The cargo of [record] can still be sent elsewhere: not by a task group following other orders. */
    fun canRedirect(record: DispatchRecord): Boolean = hasOrders(record) && !isReassigned(record)

    /**
     * What a courier charges to take the cargo of [record] to [market] in [mode] instead: how much more
     * that trip costs, from where the cargo is now, than the rest of the current one. Nothing is refunded
     * for a cheaper trip, and task groups carry for free.
     */
    fun redirectCost(record: DispatchRecord, mode: DispatchMode, market: MarketAPI): Float {
        if (record.carrier != CarrierKind.COURIER) return 0f
        val fleet = Fleets.byId(record.fleetId) ?: return 0f
        val from = cargoLocation(record) ?: return 0f
        val current = Markets.byId(record.targetMarketId)?.primaryEntity?.let { remainingCost(record, fleet, from, it, record.mode) } ?: 0f
        return maxOf(0f, remainingCost(record, fleet, from, market.primaryEntity, mode) - current)
    }

    /** Sends the dispatch's cargo to [market] in [mode] and charges [redirectCost]. Returns the charge, or null. */
    fun redirect(recordId: String, mode: DispatchMode, market: MarketAPI): Float? {
        val record = records[recordId]?.takeIf { canRedirect(it) } ?: return null
        val cost = redirectCost(record, mode, market)
        if (!PlayerTreasury.withdraw(cost)) return null
        record.prepaid += cost
        record.mode = mode
        record.targetMarketId = market.id
        return cost
    }

    /**
     * Calls the carrier off. On its way to the site, it turns back and the cargo stays in the site.
     * With the cargo aboard, it leaves the cargo in a site where it is, or, in hyperspace, once it is
     * in a star system. Either way the dispatch then waits for the player like an orphaned one.
     */
    fun cancel(recordId: String): Boolean {
        val record = records[recordId]?.takeIf { hasOrders(it) } ?: return false
        if (record.stage == DispatchStage.TO_SITE) {
            val site = CargoSites.byId(record.siteId) ?: return false
            orphan(record, site, announce = false)
            return true
        }
        val fleet = Fleets.byId(record.fleetId) ?: return false
        dropOrDefer(record, fleet, announce = false)
        return true
    }

    /**
     * Moves up to the given quantities of the manifest from the carrier into the player's cargo. Once
     * nothing is left aboard, the dispatch ends and the carrier leaves. Returns the units moved.
     */
    fun takeBack(recordId: String, items: Map<CargoKey, Float>): Int {
        val record = records[recordId]?.takeIf { hasCargoAboard(it) } ?: return 0
        val fleet = Fleets.byId(record.fleetId) ?: return 0
        val cargo = Global.getSector().playerFleet.cargo
        var moved = 0f
        for (line in record.manifest) {
            val wanted = items[line.key] ?: continue
            val amount = CargoRules.move(fleet.cargo, cargo, line.key, minOf(wanted, line.quantity))
            line.quantity -= amount
            moved += amount
        }
        record.manifest.removeAll { it.quantity <= 0f }
        record.returnedUnits += moved.toInt()
        fleet.cargo.removeEmptyStacks()
        if (record.manifest.isEmpty()) {
            release(record, fleet)
            end(record, "dispatch.intel.end.retrieved")
        }
        return moved.toInt()
    }

    private fun send(record: DispatchRecord, carrier: Carrier, targetMarketId: String, mode: DispatchMode, tripCost: Float) {
        record.carrier = carrier.kind
        record.feeRate = carrier.feeRate
        record.prepaid += tripCost
        record.targetMarketId = targetMarketId
        record.mode = mode
        val fleet = carrier.fleet
        record.fleetId = fleet.id
        record.stage = DispatchStage.TO_SITE
        when (carrier) {
            is Carrier.Courier -> carrier.spawn()
            // If this fails, the next update finds the group without our task and leaves the cargo in the site.
            is Carrier.TaskGroup -> NexBridge.assignHaulTask(fleet, taskTimeLimit(), Text.get("dispatch.activity.toSiteShort"))
        }
        Fleets.applySafetyFlags(fleet)
        fleet.clearAssignments()
        notify("dispatch.notify.launchedTitle") {
            Text.line(this, "dispatch.notify.carrier", listOf(carrier.name to hl()))
            Text.line(this, "dispatch.notify.destination", listOf(nameOf(targetMarketId) to hl()))
            if (tripCost > 0f) Text.line(this, "dispatch.notify.tripCost", listOf(Text.credits(tripCost) to hl()))
        }
    }

    override fun advance(amount: Float) {
        val tick = interval ?: IntervalUtil(TICK_MIN_DAYS, TICK_MAX_DAYS).also { interval = it }
        tick.advance(Misc.getDays(amount))
        if (!tick.intervalElapsed()) return

        for (record in records.values.toList()) {
            try {
                if (expire(record)) continue
                step(record)
            } catch (e: RuntimeException) {
                log.error("Loot dispatch ${record.id} failed in ${record.stage}", e)
                recover(record)
            }
        }
    }

    override fun isDone(): Boolean = false

    override fun runWhilePaused(): Boolean = false

    private fun step(record: DispatchRecord) {
        when (record.stage) {
            // v2.0.0 freighters that had not taken any cargo yet, or had delivered it.
            DispatchStage.PENDING_SPAWN, DispatchStage.INTERCEPTING, DispatchStage.AWAITING_ORDERS, DispatchStage.STANDING_DOWN -> {
                Fleets.byId(record.fleetId)?.let { dismissCourier(it) }
                end(record, null)
            }
            // v2.0.0 freighters bringing unsold cargo back to the player.
            DispatchStage.RETURNING -> carrier(record)?.let { reroute(record, it, afterSale = true) } ?: lose(record)
            DispatchStage.TO_SITE -> toSite(record)
            DispatchStage.TRAVELING -> travel(record)
            DispatchStage.ORPHANED -> if (CargoSites.byId(record.siteId) == null) lose(record)
            DispatchStage.DROPPING -> dropping(record)
        }
    }

    // --- stages --------------------------------------------------------------------------------

    private fun toSite(record: DispatchRecord) {
        val site = CargoSites.byId(record.siteId) ?: return lose(record)
        val fleet = carrier(record) ?: return orphan(record, site)
        Fleets.applySafetyFlags(fleet)
        go(record, fleet, site, Text.format("dispatch.activity.toSite", CargoSites.where(site)))
        if (!arrived(fleet, site)) return
        CargoRules.put(record.manifest, fleet.cargo)
        CargoSites.remove(site)
        record.siteId = null
        record.stage = DispatchStage.TRAVELING
    }

    private fun travel(record: DispatchRecord) {
        val fleet = carrier(record)
        if (fleet == null) {
            // A task group the player gave other orders still has the cargo aboard.
            Fleets.byId(record.fleetId)?.let { dropOrDefer(record, it) } ?: lose(record)
            return
        }
        Fleets.applySafetyFlags(fleet)
        if (record.mode == DispatchMode.STORE) store(record, fleet) else sell(record, fleet)
    }

    /**
     * The carrier is to leave the cargo in a site but is in hyperspace: it keeps heading for the star system
     * it was flying to, or the nearest market's when that target is gone, and drops the cargo there.
     */
    private fun dropping(record: DispatchRecord) {
        val fleet = Fleets.byId(record.fleetId) ?: return lose(record)
        if (!fleet.isInHyperspace) return dropFrom(record, fleet)
        // A task group the player gave other orders follows those, able to fight again; it drops the cargo when
        // they lead out of hyperspace.
        if (carrier(record) == null) return Fleets.clearSafetyFlags(fleet)
        Fleets.applySafetyFlags(fleet)
        val target = fleet.currentAssignment?.target?.takeIf { !it.isExpired && it.containingLocation?.isHyperspace == false }
            ?: Markets.nearest(fleet)?.primaryEntity
            ?: return
        go(record, fleet, target, Text.get("dispatch.activity.dropping"))
    }

    private fun sell(record: DispatchRecord, fleet: CampaignFleetAPI) {
        val market = Markets.byId(record.targetMarketId)?.takeIf { Markets.isTradeable(it, Global.getSector().playerFaction) }
            ?: return reroute(record, fleet, afterSale = false)
        val entity = market.primaryEntity
        go(record, fleet, entity, Text.format("dispatch.activity.traveling", market.name))
        if (!arrived(fleet, entity)) return

        val sale = DispatchPricing.sell(fleet, market, record.manifest, record.feeRate)
        if (sale.units > 0) {
            record.recordSale(sale.revenue, sale.units, singleGoodsName(sale.goodsNames))
            record.feePaid += sale.fee
            notify("dispatch.notify.soldTitle") {
                Text.line(this, "dispatch.notify.market", listOf(market.name to (market.textColorForFactionOrPlanet ?: hl())))
                Text.line(this, "dispatch.notify.sold", listOf(sale.units to hl(), (singleGoodsName(sale.goodsNames) ?: Text.get("dispatch.mixedGoods")) to hl()))
                if (sale.fee > 0f) Text.line(this, "dispatch.notify.fee", listOf(Text.credits(sale.fee) to hl()))
                Text.line(this, "dispatch.notify.credited", listOf(Text.credits(sale.revenue) to Misc.getPositiveHighlightColor()))
            }
        }
        record.manifest.removeAll { it.quantity <= 0f }
        if (record.manifest.isEmpty()) complete(record, fleet) else reroute(record, fleet, afterSale = true)
    }

    private fun store(record: DispatchRecord, fleet: CampaignFleetAPI) {
        val market = Markets.byId(record.targetMarketId)?.takeIf { it.primaryEntity != null && Misc.playerHasStorageAccess(it) }
            ?: return reroute(record, fleet, afterSale = false)
        val entity = market.primaryEntity
        go(record, fleet, entity, Text.format("dispatch.activity.storing", market.name))
        if (!arrived(fleet, entity)) return

        val before = record.manifestUnits()
        CargoRules.moveManifest(record.manifest, fleet.cargo, Misc.getStorageCargo(market))
        val stored = before - record.manifestUnits()
        if (stored > 0) {
            record.storedUnits += stored
            record.storedAtName = market.name
            notify("dispatch.notify.storedTitle") {
                Text.line(this, "dispatch.notify.stored", listOf(stored to hl(), market.name to (market.textColorForFactionOrPlanet ?: hl())))
            }
        }
        // Whatever is left was no longer aboard.
        record.manifest.clear()
        complete(record, fleet)
    }

    /**
     * The destination no longer takes the cargo ([afterSale]: the market bought only part of it). A sale
     * tries another buyer first, then the nearest storage; without either, the cargo goes into a site.
     */
    private fun reroute(record: DispatchRecord, fleet: CampaignFleetAPI, afterSale: Boolean) {
        val mode = if (afterSale) DispatchMode.STORE else record.mode
        val buyer = if (mode == DispatchMode.SELL) DispatchPricing.bestBuyer(fleet, DispatchPricing.sellable(record.manifest)) else null
        val storage = DispatchPricing.nearestStorage(fleet)
        when (val next = Reroute.choose(mode, buyer?.id, storage?.id)) {
            is Reroute.Sell -> {
                record.targetMarketId = next.marketId
                notify("dispatch.notify.reroutedTitle") {
                    Text.line(this, "dispatch.notify.reroutedSell", listOf(nameOf(next.marketId) to hl()))
                }
            }
            is Reroute.Store -> {
                record.mode = DispatchMode.STORE
                record.targetMarketId = next.marketId
                record.stage = DispatchStage.TRAVELING
                notify("dispatch.notify.reroutedTitle") {
                    Text.line(this, "dispatch.notify.reroutedStore", listOf(nameOf(next.marketId) to hl()))
                }
            }
            Reroute.Drop -> dropOrDefer(record, fleet)
        }
    }

    // --- endings -------------------------------------------------------------------------------

    private fun complete(record: DispatchRecord, fleet: CampaignFleetAPI) {
        release(record, fleet)
        end(record, "dispatch.intel.end.delivered")
    }

    /** No carrier is coming any more; the cargo waits in [site] for the player. [announce]: tell the player where. */
    private fun orphan(record: DispatchRecord, site: SectorEntityToken, announce: Boolean = true) {
        Fleets.byId(record.fleetId)?.let { abandon(record, it) }
        record.fleetId = null
        record.stage = DispatchStage.ORPHANED
        if (!announce) return
        notify("dispatch.notify.orphanedTitle") {
            Text.line(this, "dispatch.notify.orphaned", listOf(CargoSites.where(site) to hl()))
        }
    }

    /** Leaves the cargo in a site where [fleet] is or, in hyperspace, once the fleet is in a star system. */
    private fun dropOrDefer(record: DispatchRecord, fleet: CampaignFleetAPI, announce: Boolean = true) {
        if (!fleet.isInHyperspace) return dropFrom(record, fleet, announce)
        record.stage = DispatchStage.DROPPING
        dropping(record)
    }

    /** Takes the cargo off [fleet] and leaves it in a site where the fleet is. */
    private fun dropFrom(record: DispatchRecord, fleet: CampaignFleetAPI, announce: Boolean = true) {
        CargoRules.takeManifest(record.manifest, fleet.cargo)
        if (record.manifest.isEmpty()) return lose(record)
        val site = CargoSites.drop(fleet.containingLocation, fleet.location.x, fleet.location.y, record.id)
        placeAt(record, site)
        orphan(record, site, announce)
    }

    /** The manifest now waits in [site]; salvagers find it once the cache lifetime has passed. */
    private fun placeAt(record: DispatchRecord, site: SectorEntityToken) {
        record.siteId = site.id
        record.siteSince = CampaignClock.now()
        record.expiryWarned = false
    }

    /** Days until salvagers find the cache or drop of [record]; null while no cache or drop holds its cargo, or caches last for good. */
    fun daysUntilLooted(record: DispatchRecord): Float? {
        val lifetime = ModSettings.current.dispatch.cacheLifetimeDays
        if (lifetime <= 0f || record.siteId == null) return null
        return (lifetime - CampaignClock.daysSince(record.siteSince)).coerceAtLeast(0f)
    }

    /** Warns once before salvagers find the cargo's cache or drop, and ends the dispatch when they have. Returns true when it ended. */
    private fun expire(record: DispatchRecord): Boolean {
        // Caches from development builds carry no time.
        if (record.siteId != null && (record.siteSince == 0L || record.siteSince == NEVER)) record.siteSince = CampaignClock.now()
        val left = daysUntilLooted(record) ?: return false
        val site = CargoSites.byId(record.siteId) ?: return false
        if (left > 0f) {
            val warnAt = minOf(EXPIRY_WARNING_DAYS, ModSettings.current.dispatch.cacheLifetimeDays / 4f)
            if (!record.expiryWarned && left <= warnAt) {
                record.expiryWarned = true
                notify("dispatch.notify.expiringTitle") {
                    Text.line(this, "dispatch.notify.expiring", listOf(CargoSites.where(site) to hl(), Text.days(left) to hl()))
                }
            }
            return false
        }
        notify("dispatch.notify.lootedTitle") {
            Text.line(this, "dispatch.notify.looted", listOf(CargoSites.where(site) to hl()))
        }
        CargoSites.remove(site)
        record.siteId = null
        Fleets.byId(record.fleetId)?.let { release(record, it) }
        end(record, "dispatch.intel.end.looted")
        return true
    }

    private fun lose(record: DispatchRecord) {
        Fleets.byId(record.fleetId)?.let { abandon(record, it) }
        // Nexerelin hands a disbanded group's cargo to the player, so the loot may not be lost at all.
        val groupGone = record.carrier == CarrierKind.TASK_GROUP && hasCargoAboard(record)
        if (record.manifestUnits() > 0) notify(if (groupGone) "dispatch.notify.groupGone" else "dispatch.notify.lost") {}
        end(record, if (groupGone) "dispatch.intel.end.groupGone" else "dispatch.intel.end.lost")
    }

    /** After an error: keeps the cargo where it is, in its site or a new one, so the player can collect it. */
    private fun recover(record: DispatchRecord) {
        try {
            val site = CargoSites.byId(record.siteId)
            val fleet = Fleets.byId(record.fleetId)
            when {
                site != null -> orphan(record, site)
                // Even in hyperspace: the stage that failed may be the one waiting to leave it.
                fleet != null && hasCargoAboard(record) -> dropFrom(record, fleet)
                else -> lose(record)
            }
        } catch (e: RuntimeException) {
            log.error("Loot dispatch ${record.id} could not be recovered", e)
            records.remove(record.id)
            runCatching { Fleets.byId(record.fleetId)?.let { abandon(record, it) } }
            runCatching { LootDispatchIntel.end(record, "dispatch.intel.end.lost") }
            notify("dispatch.notify.failed") {}
        }
    }

    private fun end(record: DispatchRecord, intelEndKey: String?) {
        records.remove(record.id)
        LootDispatchIntel.end(record, intelEndKey)
    }

    // --- carriers ------------------------------------------------------------------------------

    /** The carrier while it still works for [record]: alive and, for a task group, still under our task. */
    private fun carrier(record: DispatchRecord): CampaignFleetAPI? {
        val fleet = Fleets.byId(record.fleetId) ?: return null
        if (record.carrier == CarrierKind.TASK_GROUP && !NexBridge.holdsHaulTask(fleet)) return null
        return fleet
    }

    /** The carrier's work is done: a courier leaves, a task group goes back to auto-trading or its previous order. */
    private fun release(record: DispatchRecord, fleet: CampaignFleetAPI) {
        when (record.carrier) {
            CarrierKind.COURIER -> dismissCourier(fleet)
            CarrierKind.TASK_GROUP -> {
                if (!NexBridge.holdsHaulTask(fleet)) return abandon(record, fleet)
                fleet.clearAssignments()
                if (AutoTradeManager.get().resume(fleet)) return
                Fleets.clearSafetyFlags(fleet)
                NexBridge.endHaul(fleet, Markets.nearest(fleet)?.primaryEntity)
            }
        }
    }

    /** A courier's fuel, supplies and, to a storage, freight for taking the cargo of [record] from [from] to [to]. */
    private fun remainingCost(record: DispatchRecord, fleet: CampaignFleetAPI, from: SectorEntityToken, to: SectorEntityToken, mode: DispatchMode): Float {
        val freight = if (mode == DispatchMode.STORE) {
            DispatchEstimates.storeFee(record.manifestUnits().toFloat(), Misc.getDistanceLY(from, to), ModSettings.current.dispatch.courierStoreFeePerUnitLy)
        } else {
            0f
        }
        return DispatchPricing.burnCost(fleet, from, to) + freight
    }

    /** Lets go of a carrier that no longer works for [record]: a task group keeps the player's newer orders. */
    private fun abandon(record: DispatchRecord, fleet: CampaignFleetAPI) {
        when (record.carrier) {
            CarrierKind.COURIER -> dismissCourier(fleet)
            CarrierKind.TASK_GROUP -> if (NexBridge.holdsHaulTask(fleet)) release(record, fleet) else Fleets.clearSafetyFlags(fleet)
        }
    }

    /** Sends a courier home; out of the player's sight it simply vanishes. */
    private fun dismissCourier(fleet: CampaignFleetAPI) {
        val player = Global.getSector().playerFleet
        val home = Markets.nearest(fleet)?.primaryEntity
        if (home == null || fleet.containingLocation !== player?.containingLocation) {
            fleet.despawn(FleetDespawnReason.REACHED_DESTINATION, null)
            return
        }
        fleet.clearAssignments()
        fleet.addAssignment(FleetAssignment.GO_TO_LOCATION_AND_DESPAWN, home, ORDER_DAYS, Text.format("dispatch.activity.returningHome", home.name))
    }

    private fun go(record: DispatchRecord, fleet: CampaignFleetAPI, target: SectorEntityToken, text: String) {
        val current = fleet.currentAssignment
        if (current != null && current.assignment == FleetAssignment.GO_TO_LOCATION && current.target === target) {
            current.actionText = text
        } else {
            fleet.clearAssignments()
            fleet.addAssignment(FleetAssignment.GO_TO_LOCATION, target, ORDER_DAYS, text)
        }
        if (record.carrier == CarrierKind.TASK_GROUP) NexBridge.showActivity(fleet, text, null, target, taskTimeLimit())
    }

    /** Measured from the target's edge: a fleet sent to a gas giant stops farther from its centre than [ARRIVAL_DISTANCE]. */
    private fun arrived(fleet: CampaignFleetAPI, target: SectorEntityToken): Boolean =
        fleet.containingLocation === target.containingLocation &&
            Misc.getDistance(fleet.location, target.location) <= target.radius + ARRIVAL_DISTANCE

    // --- helpers -------------------------------------------------------------------------------

    private fun taskTimeLimit() = ModSettings.current.behavior.taskTimeLimitDays

    private fun nameOf(marketId: String): String = Markets.byId(marketId)?.name ?: marketId

    private fun notify(titleKey: String, lines: MessageIntel.() -> Unit) {
        if (!ModSettings.current.notifications.dispatch) return
        val message = MessageIntel(Text.get(titleKey), Misc.getBasePlayerColor())
        message.lines()
        message.icon = ICON
        message.sound = "ui_intel_log_update"
        Text.notify(message, null)
    }

    private fun hl() = Misc.getHighlightColor()

    @Suppress("SENSELESS_COMPARISON")
    private fun readResolve(): Any {
        if (records == null) records = LinkedHashMap()
        if (lastBookedAt == 0L) lastBookedAt = NEVER // absent from saves made before the field existed
        return this
    }

    companion object {
        private const val serialVersionUID = 1L
        private const val PERSIST_KEY = "tih_loot_dispatch_manager"
        const val ICON = "graphics/icons/loot-dispatch.png"

        /** Memory key naming the dispatch, on sites. */
        const val MEM_DISPATCH_ID = "\$tih_loot_dispatch_id"

        private const val TICK_MIN_DAYS = 0.05f
        private const val TICK_MAX_DAYS = 0.1f
        private const val ARRIVAL_DISTANCE = 300f
        private const val SITE_OFFSET = 60f
        private const val EXPIRY_WARNING_DAYS = 30f
        private const val ORDER_DAYS = 999f
        private val log = Global.getLogger(LootDispatchManager::class.java)

        /** The sector's manager, created on first use. */
        fun get(): LootDispatchManager {
            val data = Global.getSector().persistentData
            return data[PERSIST_KEY] as? LootDispatchManager ?: LootDispatchManager().also { data[PERSIST_KEY] = it }
        }

        /** Makes sure the manager runs; call once per game load. */
        fun install() {
            val sector = Global.getSector()
            if (!sector.hasScript(LootDispatchManager::class.java)) sector.addScript(get())
        }
    }
}
