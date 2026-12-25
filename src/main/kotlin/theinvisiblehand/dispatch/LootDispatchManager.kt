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
import theinvisiblehand.core.combat.CombatIncidentLedger
import theinvisiblehand.core.combat.CombatLossReceipt
import theinvisiblehand.core.combat.CombatResolutionRules
import theinvisiblehand.core.dispatch.CargoKey
import theinvisiblehand.core.dispatch.CarrierKind
import theinvisiblehand.core.dispatch.DispatchEstimates
import theinvisiblehand.core.dispatch.DispatchMode
import theinvisiblehand.core.dispatch.DispatchRecord
import theinvisiblehand.core.dispatch.DispatchRules
import theinvisiblehand.core.dispatch.DispatchStage
import theinvisiblehand.core.dispatch.ManifestLine
import theinvisiblehand.core.dispatch.Reroute
import theinvisiblehand.core.dispatch.singleGoodsName
import theinvisiblehand.core.logistics.CarrierIdentity
import theinvisiblehand.core.logistics.CommDelayRules
import theinvisiblehand.core.logistics.DutyMode
import theinvisiblehand.core.logistics.PendingIntentKind
import theinvisiblehand.core.time.NEVER
import theinvisiblehand.core.time.daysSinceOrInfinity
import theinvisiblehand.game.BalancePolicy
import theinvisiblehand.game.CampaignClock
import theinvisiblehand.game.CargoRules
import theinvisiblehand.game.CombatReconciler
import theinvisiblehand.game.CommLinks
import theinvisiblehand.game.Economy
import theinvisiblehand.game.FleetDutyPolicy
import theinvisiblehand.game.FleetEscort
import theinvisiblehand.game.Fleets
import theinvisiblehand.game.GameMode
import theinvisiblehand.game.Markets
import theinvisiblehand.game.NexBridge
import theinvisiblehand.game.PlayerTreasury
import theinvisiblehand.game.TIHCombatListener
import theinvisiblehand.logistics.Hauls
import theinvisiblehand.logistics.Logistics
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

    @Transient
    private var inTransitSites: MutableSet<String>? = null

    private fun activeTransfers(): MutableSet<String> = inTransitSites ?: HashSet<String>().also { inTransitSites = it }

    fun activeCount(): Int = records.size

    fun record(id: String?): DispatchRecord? = id?.let { records[it] }

    fun daysSinceLastBooking(): Float = CampaignClock.daysSinceOrInfinity(lastBookedAt)

    /** True while [fleetId] is a task group on its way to a site or with cargo aboard. */
    fun isCarrying(fleetId: String, excludeOrderId: String? = null): Boolean = records.values.any {
        it.id != excludeOrderId &&
            it.carrier == CarrierKind.TASK_GROUP && it.fleetId == fleetId &&
            (it.stage == DispatchStage.TO_SITE || it.stage == DispatchStage.TRAVELING || it.stage == DispatchStage.DROPPING)
    }

    /** The player can still change where the cargo goes, or call the carrier off. */
    fun hasOrders(record: DispatchRecord) =
        record.stage == DispatchStage.TO_SITE || record.stage == DispatchStage.TRAVELING || record.stage == DispatchStage.AWAITING_DISPATCH

    fun hasCargoAboard(record: DispatchRecord) = record.stage == DispatchStage.TRAVELING || record.stage == DispatchStage.DROPPING

    /** The dispatch [fleet] is on its way to collect or has the cargo of. */
    fun carriedBy(fleet: CampaignFleetAPI): DispatchRecord? =
        records.values.firstOrNull { it.fleetId == fleet.id && (it.stage == DispatchStage.TO_SITE || hasCargoAboard(it)) }

    fun recordOfFleet(fleetId: String): DispatchRecord? =
        records.values.firstOrNull { it.fleetId == fleetId && (it.stage == DispatchStage.TO_SITE || hasCargoAboard(it)) }

    fun activeCarrierRecords(): Collection<DispatchRecord> =
        records.values.filter { it.fleetId != null && (it.stage == DispatchStage.TO_SITE || hasCargoAboard(it)) }

    private fun dutyModeOf(record: DispatchRecord): DutyMode =
        if (record.unshieldedContract && record.insurancePaid == 0L) DutyMode.UNSHIELDED else DutyMode.SHIELDED

    /** The player gave the task group carrying [record] other orders, which it now follows. */
    fun isReassigned(record: DispatchRecord): Boolean =
        record.carrier == CarrierKind.TASK_GROUP && Fleets.byId(record.fleetId)?.let {
            !CarrierIdentity.matchesFleet(record.carrierEpoch, it.id) ||
                !NexBridge.holdsHaulTask(it, record.id, record.assignmentEpoch.takeIf { e -> e > 0 })
        } == true

    /** Where the cargo of [record] is now: its site, or the carrier that has it aboard. */
    fun cargoLocation(record: DispatchRecord): SectorEntityToken? = CargoSites.byId(record.siteId) ?: Fleets.byId(record.fleetId)

    /**
     * Atomically validates carrier, cache materials and balance, **withdraws [tripCost] first**, then
     * takes cargo and materials, creates the site and launches [carrier]. Any failure rolls back cash,
     * cargo, materials and the site so no partial charge or lost cargo remains.
     */
    fun book(
        items: Map<CargoKey, Float>,
        anchor: SectorEntityToken?,
        carrier: Carrier,
        targetMarketId: String,
        mode: DispatchMode,
        tripCost: Float,
    ): DispatchRecord? {
        if (!tripCost.isFinite() || tripCost < 0f) return null
        if (!carrier.isAvailable()) return null
        val targetMarket = Markets.byId(targetMarketId)?.takeIf { it.primaryEntity != null } ?: return null
        val player = Global.getSector().playerFleet ?: return null
        if (items.isEmpty()) return null
        val cacheCost = CacheRules.cost(items)
        if (CacheRules.unaffordable(cacheCost, player.cargo, items) != null) return null
        if (!PlayerTreasury.withdraw(tripCost)) return null

        val manifest = CargoRules.take(player.cargo, items)
        if (manifest.isEmpty()) {
            PlayerTreasury.deposit(tripCost)
            return null
        }
        val actualCacheCost = CacheRules.cost(manifest)
        val removedMaterials = CacheRules.consume(actualCacheCost, player.cargo)
        if (!CacheRules.covers(actualCacheCost, removedMaterials)) {
            CargoRules.put(removedMaterials, player.cargo)
            CargoRules.put(manifest, player.cargo)
            PlayerTreasury.deposit(tripCost)
            return null
        }

        val record = DispatchRecord("tih_dispatch_${Misc.genUID()}", CampaignClock.now())
        record.manifest = manifest
        record.bookedManifest = manifest.mapTo(ArrayList()) { ManifestLine(it.kind, it.id, it.data, it.quantity) }
        val at = player.location
        val site = try {
            if (anchor != null) {
                CargoSites.buildCache(anchor, at, record.id)
            } else {
                CargoSites.drop(player.containingLocation, at.x + SITE_OFFSET, at.y + SITE_OFFSET, record.id)
            }
        } catch (e: RuntimeException) {
            log.error("Failed to create cache/drop for ${record.id}; rolling back booking.", e)
            CargoRules.put(removedMaterials, player.cargo)
            CargoRules.put(manifest, player.cargo)
            PlayerTreasury.deposit(tripCost)
            return null
        }
        placeAt(record, site)
        val launched = try {
            launchCarrier(record, carrier, targetMarket, mode, tripCost, site)
        } catch (e: RuntimeException) {
            log.error("Failed to launch carrier for ${record.id}; rolling back booking.", e)
            false
        }
        if (!launched) {
            runCatching { CargoSites.remove(site) }
            record.siteId = null
            CargoRules.put(removedMaterials, player.cargo)
            CargoRules.put(manifest, player.cargo)
            PlayerTreasury.deposit(tripCost)
            return null
        }
        records[record.id] = record
        lastBookedAt = CampaignClock.now()
        runCatching { LootDispatchIntel.add(record.id) }
        runCatching { notifyLaunched(carrier, targetMarketId, tripCost) }
        return record
    }

    /**
     * Direct face-to-face cargo handover to a nearby player task group without building a cache or drop.
     * Enforces [DispatchSettings.maxActive], proximity, carrier eligibility, and hold capacity; atomically
     * transfers cargo straight from the player's fleet into [fleet], assigns the haul task, charges
     * normal-mode route insurance if applicable, and starts [DispatchStage.TRAVELING] immediately.
     * Does not trigger the cache-ability cooldown ([lastBookedAt]).
     */
    fun bookDirect(
        items: Map<CargoKey, Float>,
        fleet: CampaignFleetAPI,
        targetMarketId: String,
        mode: DispatchMode,
    ): DispatchRecord? {
        val dispatchSettings = ModSettings.current.dispatch
        val eligible = canAcceptDirectHandover(
            activeDispatches = activeCount(),
            maxActive = dispatchSettings.maxActive,
            nextToPlayer = Hauls.nextToPlayer(fleet),
            canAcceptDispatch = Logistics.canAcceptDispatch(fleet),
            isTrading = AutoTradeManager.get().isTrading(fleet.id),
            useTradingGroups = dispatchSettings.useTradingTaskGroups,
            hasItems = items.isNotEmpty(),
        )
        if (!eligible || !fleet.isAlive) return null
        val targetMarket = Markets.byId(targetMarketId)?.takeIf { it.primaryEntity != null } ?: return null
        val player = Global.getSector().playerFleet ?: return null
        if (!validDestination(targetMarket, mode)) return null
        val rules = DispatchRules(dispatchSettings.protectedCommodities)
        for ((key, qty) in items) {
            if (!qty.isFinite() || qty <= 0f || !rules.allows(key, mode)) return null
            if (CargoRules.quantity(player.cargo, key) < qty) return null
        }
        val carrier = Carrier.TaskGroup(fleet)
        if (!carrier.room().holds(CargoRules.load(items))) return null
        val unshielded = BalancePolicy.unshieldedFleets()
        val premium = directPremium(fleet, targetMarket, items, unshielded)
        val record = DispatchRecord("tih_dispatch_${Misc.genUID()}", CampaignClock.now())
        record.manifest = items.mapTo(ArrayList()) { (key, qty) -> ManifestLine(key.kind, key.id, key.data, qty) }
        record.bookedManifest = record.manifest.mapTo(ArrayList()) { ManifestLine(it.kind, it.id, it.data, it.quantity) }
        val epoch = AutoTradeManager.get().nextEpoch()
        val activityText = Text.format(
            if (mode == DispatchMode.STORE) "dispatch.activity.storing" else "dispatch.activity.traveling",
            targetMarket.name,
        )
        var taskAssigned = false
        val carrierCargo = Fleets.cargo(fleet)
        val committed = withDirectPremium(premium, PlayerTreasury::withdrawCredits, PlayerTreasury::depositCredits) {
            executeSiteHandoff(
                lines = record.manifest,
                addLine = { line -> CargoRules.move(player.cargo, carrierCargo, line.key, line.quantity) },
                removeAdded = { line, qty -> CargoRules.move(carrierCargo, player.cargo, line.key, qty) },
                commit = {
                    if (!NexBridge.assignHaulTask(fleet, taskTimeLimit(), activityText, record.id, epoch)) {
                        throw IllegalStateException("Failed to assign direct haul task for ${fleet.id}")
                    }
                    taskAssigned = true
                    record.carrier = CarrierKind.TASK_GROUP
                    record.feeRate = 0f
                    record.targetMarketId = targetMarket.id
                    record.mode = mode
                    record.fleetId = fleet.id
                    record.siteId = null
                    record.originMarketId = null
                    record.siteLy = Misc.getDistanceLY(fleet, targetMarket.primaryEntity)
                    record.storeFreightPaid = 0f
                    record.assignmentEpoch = epoch
                    record.carrierEpoch = NexBridge.carrierEpoch(fleet, epoch)
                    record.insurancePaid = premium
                    record.unshieldedContract = unshielded
                    record.escortFP = 0
                    record.escortFeePaid = 0f
                    record.stage = DispatchStage.TRAVELING
                    record.pausedReason = null
                    FleetDutyPolicy.reconcile(fleet, dutyModeOf(record), holdsOurTask = true)
                    CombatReconciler.get().trackFleet(
                        fleet = fleet,
                        groupId = NexBridge.groupId(fleet),
                        carrierEpoch = record.carrierEpoch,
                        unshieldedContract = record.unshieldedContract,
                    )
                    records[record.id] = record
                },
                onAfterCommit = {
                    player.cargo.removeEmptyStacks()
                    go(record, fleet, targetMarket.primaryEntity, activityText)
                    runCatching { LootDispatchIntel.add(record.id) }
                    runCatching { notifyLaunched(carrier, targetMarketId, 0f) }
                },
                onRollbackError = { e ->
                    log.error("Direct handover failed for ${record.id}; rolling back cargo to player.", e)
                    if (taskAssigned) {
                        rollbackLaunchedCarrier(
                            spawnedCourier = false,
                            assignedTaskGroup = true,
                            retireListener = { runCatching { TIHCombatListener.retireAll(fleet) } },
                            releaseFlags = { runCatching { FleetDutyPolicy.release(fleet, hasOurTaskOrLegacyOwnership = true) } },
                            despawnCourier = {},
                            restoreTaskGroup = {
                                runCatching { release(record, fleet) }
                            },
                        )
                    }
                },
                onAfterCommitError = { e ->
                    log.error("Direct handover ${record.id} committed but launch update failed.", e)
                },
            )
        }
        return if (committed) record else null
    }

    /**
     * Offline two-step booking: atomically seals cargo into a local cache/drop, deducts cache materials,
     * starts cooldown and ground lifetime clock, and queues a [PendingIntentKind.DISPATCH_LAUNCH] intent
     * WITHOUT charging [tripCost] or spawning/locking the carrier yet. When comm relay reconnects or the
     * delay elapses, [processPendingIntent] re-validates price/carrier and launches or orphans the site.
     */
    fun bookOffline(
        items: Map<CargoKey, Float>,
        anchor: SectorEntityToken?,
        carrierKind: CarrierKind,
        originMarketId: String?,
        carrierFleetId: String?,
        delayTarget: SectorEntityToken?,
        targetMarketId: String,
        mode: DispatchMode,
        tripCost: Float,
        escortFP: Int = 0,
        escortFee: Float = 0f,
    ): DispatchRecord? {
        if (!tripCost.isFinite() || tripCost < 0f) return null
        if (Markets.byId(targetMarketId)?.primaryEntity == null) return null
        val player = Global.getSector().playerFleet ?: return null
        if (items.isEmpty()) return null
        val cacheCost = CacheRules.cost(items)
        if (CacheRules.unaffordable(cacheCost, player.cargo, items) != null) return null

        val manifest = CargoRules.take(player.cargo, items)
        if (manifest.isEmpty()) return null
        val actualCacheCost = CacheRules.cost(manifest)
        val removedMaterials = CacheRules.consume(actualCacheCost, player.cargo)
        if (!CacheRules.covers(actualCacheCost, removedMaterials)) {
            CargoRules.put(removedMaterials, player.cargo)
            CargoRules.put(manifest, player.cargo)
            return null
        }

        val record = DispatchRecord("tih_dispatch_${Misc.genUID()}", CampaignClock.now())
        record.manifest = manifest
        record.bookedManifest = manifest.mapTo(ArrayList()) { ManifestLine(it.kind, it.id, it.data, it.quantity) }
        val at = player.location
        val site = try {
            if (anchor != null) {
                CargoSites.buildCache(anchor, at, record.id)
            } else {
                CargoSites.drop(player.containingLocation, at.x + SITE_OFFSET, at.y + SITE_OFFSET, record.id)
            }
        } catch (e: RuntimeException) {
            log.error("Failed to create offline cache/drop for ${record.id}; rolling back.", e)
            CargoRules.put(removedMaterials, player.cargo)
            CargoRules.put(manifest, player.cargo)
            return null
        }
        placeAt(record, site)
        record.carrier = carrierKind
        record.targetMarketId = targetMarketId
        record.mode = mode
        record.originMarketId = originMarketId
        record.siteLy = Misc.getDistanceLY(site, Markets.byId(targetMarketId)!!.primaryEntity)
        record.escortFP = escortFP.coerceAtLeast(0)
        record.stage = DispatchStage.AWAITING_DISPATCH
        val (ver, intent) = CommLinks.buildIntent(
            currentVersion = record.intentVersion,
            kind = PendingIntentKind.DISPATCH_LAUNCH,
            delayTarget = delayTarget,
            targetMarketId = targetMarketId,
            modeName = mode.name,
            carrierKindName = carrierKind.name,
            carrierFleetId = carrierFleetId,
            carrierOriginMarketId = originMarketId,
            priceLimit = tripCost,
            escortFP = escortFP,
            escortFee = escortFee,
            expectedTripCost = tripCost,
        )
        record.intentVersion = ver
        record.pendingIntent = intent
        records[record.id] = record
        lastBookedAt = CampaignClock.now()
        runCatching { LootDispatchIntel.add(record.id) }
        val delay = CommLinks.delayDays(delayTarget)
        notify("dispatch.notify.queuedTitle") {
            Text.line(this, "dispatch.notify.queued", listOf(nameOf(targetMarketId) to hl(), Text.days(delay) to hl()))
        }
        return record
    }

    /** Sends [carrier] to the site of an orphaned dispatch, withdrawing [tripCost] strictly before launch. */
    fun reassign(recordId: String, carrier: Carrier, targetMarketId: String, mode: DispatchMode, tripCost: Float): Boolean {
        if (!tripCost.isFinite() || tripCost < 0f) return false
        val record = records[recordId] ?: return false
        if (expire(record)) return false
        if (record.stage != DispatchStage.ORPHANED) return false
        if (CombatReconciler.get().isFrozen(record.fleetId)) return false
        val site = CargoSites.byId(record.siteId) ?: return false
        val targetMarket = Markets.byId(targetMarketId)?.takeIf { it.primaryEntity != null } ?: return false
        if (!carrier.isAvailable()) return false
        if (!PlayerTreasury.withdraw(tripCost)) return false

        val prevCarrier = record.carrier
        val prevFeeRate = record.feeRate
        val prevPrepaid = record.prepaid
        val prevTarget = record.targetMarketId
        val prevMode = record.mode
        val prevFleetId = record.fleetId
        val prevStage = record.stage
        val prevEpoch = record.assignmentEpoch
        val prevCarrierEpoch = record.carrierEpoch
        val prevOrigin = record.originMarketId
        val prevSiteLy = record.siteLy
        val prevStoreFreightPaid = record.storeFreightPaid
        val launched = try {
            launchCarrier(record, carrier, targetMarket, mode, tripCost, site)
        } catch (e: RuntimeException) {
            log.error("Failed to launch reassigned carrier for $recordId; rolling back.", e)
            false
        }
        if (!launched) {
            record.carrier = prevCarrier
            record.feeRate = prevFeeRate
            record.prepaid = prevPrepaid
            record.targetMarketId = prevTarget
            record.mode = prevMode
            record.fleetId = prevFleetId
            record.stage = prevStage
            record.assignmentEpoch = prevEpoch
            record.carrierEpoch = prevCarrierEpoch
            record.originMarketId = prevOrigin
            record.siteLy = prevSiteLy
            record.storeFreightPaid = prevStoreFreightPaid
            PlayerTreasury.deposit(tripCost)
            return false
        }
        record.intentVersion = CommDelayRules.revokeVersion(record.intentVersion)
        record.pendingIntent = null
        runCatching { notifyLaunched(carrier, targetMarketId, tripCost) }
        return true
    }

    /** Queues a carrier launch for an existing ORPHANED site while offline, keeping its remaining ground lifetime intact. */
    fun reassignOffline(
        recordId: String,
        carrierKind: CarrierKind,
        originMarketId: String?,
        carrierFleetId: String?,
        delayTarget: SectorEntityToken?,
        targetMarketId: String,
        mode: DispatchMode,
        tripCost: Float,
        escortFP: Int = 0,
        escortFee: Float = 0f,
    ): Boolean {
        if (!tripCost.isFinite() || tripCost < 0f) return false
        val record = records[recordId] ?: return false
        if (expire(record)) return false
        if (record.stage != DispatchStage.ORPHANED) return false
        if (CombatReconciler.get().isFrozen(record.fleetId)) return false
        val site = CargoSites.byId(record.siteId) ?: return false
        val targetMarket = Markets.byId(targetMarketId)?.takeIf { it.primaryEntity != null } ?: return false
        record.carrier = carrierKind
        record.targetMarketId = targetMarketId
        record.mode = mode
        record.originMarketId = originMarketId
        record.siteLy = Misc.getDistanceLY(site, targetMarket.primaryEntity)
        record.escortFP = escortFP.coerceAtLeast(0)
        record.stage = DispatchStage.AWAITING_DISPATCH
        val (ver, intent) = CommLinks.buildIntent(
            currentVersion = record.intentVersion,
            kind = PendingIntentKind.DISPATCH_LAUNCH,
            delayTarget = delayTarget,
            targetMarketId = targetMarketId,
            modeName = mode.name,
            carrierKindName = carrierKind.name,
            carrierFleetId = carrierFleetId,
            carrierOriginMarketId = originMarketId,
            priceLimit = tripCost,
            escortFP = escortFP,
            escortFee = escortFee,
            expectedTripCost = tripCost,
        )
        record.intentVersion = ver
        record.pendingIntent = intent
        val delay = CommLinks.delayDays(delayTarget)
        notify("dispatch.notify.queuedTitle") {
            Text.line(this, "dispatch.notify.queued", listOf(nameOf(targetMarketId) to hl(), Text.days(delay) to hl()))
        }
        return true
    }

    /** Hands the site's cargo to the player (only within reach and in the same container) and ends the dispatch. */
    fun retrieve(recordId: String): Int {
        val record = records[recordId] ?: return 0
        if (expire(record)) return 0
        if (recordId in activeTransfers()) return 0
        if (CombatReconciler.get().isFrozen(record.fleetId)) return 0
        val site = CargoSites.byId(record.siteId) ?: return 0
        val player = Global.getSector().playerFleet ?: return 0
        if (!isWithinReach(
                playerLoc = player.containingLocation,
                targetLoc = site.containingLocation,
                playerAlive = player.isAlive && !player.isInHyperspaceTransition && player.battle == null,
                targetExpired = site.isExpired,
                distance = Misc.getDistance(player.location, site.location),
                maxDistance = site.radius + RETRIEVE_DISTANCE,
            )
        ) {
            log.warn("Rejected out-of-range retrieve for $recordId")
            return 0
        }
        val carrierFleet = Fleets.byId(record.fleetId)
        if (carrierFleet != null && record.carrier == CarrierKind.TASK_GROUP && !FleetDutyPolicy.canModifyAssignments(carrierFleet)) {
            return 0
        }
        // Bump intent version so any stale queued launch/redirect can never resurrect after local retrieval.
        record.intentVersion = CommDelayRules.revokeVersion(record.intentVersion)
        record.pendingIntent = null
        val units = record.manifestUnits()
        CargoRules.put(record.manifest, player.cargo)
        record.manifest.clear()
        record.returnedUnits += units
        CargoSites.remove(site)
        record.siteId = null
        carrierFleet?.let { release(record, it) }
        end(record, "dispatch.intel.end.retrieved")
        return units
    }

    /** The cargo of [record] can still be sent elsewhere: not by a task group following other orders or frozen in combat. */
    fun canRedirect(record: DispatchRecord): Boolean =
        hasOrders(record) && !isReassigned(record) && record.pausedReason == null && !CombatReconciler.get().isFrozen(record.fleetId)

    /**
     * What a courier charges to take the cargo of [record] to [market] in [mode] instead.
     * Switching SELL -> STORE charges full storage freight over the entire trip from pickup to destination
     * (offsetting only already-paid storage freight), preventing near-port mode switches from dodging fees.
     */
    /**
     * What it costs to redirect [record] to [market] in [mode].
     * - Couriers charge burn/storage freight differential (never normal-mode insurance — M05).
     * - Task groups charge normal-mode route-insurance positive delta when redirecting loaded cargo farther.
     */
    fun redirectCost(record: DispatchRecord, mode: DispatchMode, market: MarketAPI): Float {
        if (record.carrier == CarrierKind.TASK_GROUP) {
            if (!hasCargoAboard(record) || record.unshieldedContract || record.manifest.isEmpty()) return 0f
            val fleet = Fleets.byId(record.fleetId) ?: return 0f
            val load = CargoRules.load(record.manifest)
            val space = load.cargo + load.fuel + load.personnel
            val insuredValue = FleetEscort.estimateManifestValue(record.manifest)
            return FleetEscort.quoteIncremental(
                fleet = fleet,
                destEntity = market.primaryEntity,
                disrupted = FleetEscort.isDisrupted(market),
                knownHostileThreat = FleetEscort.hasKnownHostileThreat(market, fleet.faction),
                insuredValue = insuredValue,
                cargoSpace = space,
                alreadyPaid = record.insurancePaid,
                unshielded = record.unshieldedContract,
            ).toFloat()
        }
        val fleet = Fleets.byId(record.fleetId) ?: return 0f
        val from = cargoLocation(record) ?: return 0f
        val currentTarget = Markets.byId(record.targetMarketId)?.primaryEntity
        val currentBurn = currentTarget?.let { DispatchPricing.burnCost(fleet, from, it) } ?: 0f
        val newBurn = DispatchPricing.burnCost(fleet, from, market.primaryEntity)
        val newStoreLy = siteToMarketLy(record, from, market.primaryEntity)
        val paidStoreLy = if (record.mode == DispatchMode.STORE) {
            maxOf(record.siteLy, currentTarget?.let { Misc.getDistanceLY(from, it) } ?: 0f)
        } else {
            0f
        }
        return DispatchEstimates.redirectCost(
            currentMode = record.mode,
            newMode = mode,
            units = record.manifestUnits().toFloat(),
            currentBurn = currentBurn,
            newBurn = newBurn,
            paidStoreLy = paidStoreLy,
            newStoreLy = newStoreLy,
            ratePerUnitLy = ModSettings.current.dispatch.courierStoreFeePerUnitLy,
            storeFreightPaid = record.storeFreightPaid,
        )
    }

    /** Distance (ly) from the original site to [target], falling back to max(siteLy, remaining) on legacy saves (M17). */
    private fun siteToMarketLy(record: DispatchRecord, fallbackFrom: SectorEntityToken, target: SectorEntityToken): Float {
        if (record.hasSiteHyper) {
            val unitsPerLy = Misc.getUnitsPerLightYear()
            val tx = target.locationInHyperspace.x / unitsPerLy
            val ty = target.locationInHyperspace.y / unitsPerLy
            val dx = tx - record.siteHyperX
            val dy = ty - record.siteHyperY
            val dist = kotlin.math.sqrt((dx * dx + dy * dy).toDouble()).toFloat()
            if (dist.isFinite()) return maxOf(0f, dist)
        }
        val remainingLy = Misc.getDistanceLY(fallbackFrom, target)
        val baseSiteLy = if (record.siteLy > 0f) {
            record.siteLy
        } else {
            Markets.byId(record.originMarketId)?.primaryEntity?.let { Misc.getDistanceLY(it, target) } ?: remainingLy
        }
        return maxOf(baseSiteLy, remainingLy)
    }

    sealed interface RedirectResult {
        data class Applied(val cost: Float) : RedirectResult
        data class Queued(val delayDays: Float) : RedirectResult
        data object Failed : RedirectResult
    }

    sealed interface CancelResult {
        data object Applied : CancelResult
        data class Queued(val delayDays: Float) : CancelResult
        data object Failed : CancelResult
    }

    /** Sends the dispatch's cargo to [market] in [mode] and charges [redirectCost]. Returns the charge, or null. */
    fun redirect(recordId: String, mode: DispatchMode, market: MarketAPI): Float? {
        val record = records[recordId] ?: return null
        if (expire(record)) return null
        if (!canRedirect(record) || !validDestination(market, mode)) return null
        if (record.stage == DispatchStage.AWAITING_DISPATCH) {
            val prev = record.pendingIntent
            val site = CargoSites.byId(record.siteId) ?: return null
            val carrierKindName = prev?.carrierKindName ?: record.carrier.name
            val originId = prev?.carrierOriginMarketId ?: record.originMarketId
            val fleetId = prev?.carrierFleetId ?: record.fleetId
            val escortFP = prev?.escortFP ?: record.escortFP
            // Compute delay from the actual command recipient (carrier fleet or courier origin port), never the local cache (M14).
            val delayTarget = awaitingCommandTarget(carrierKindName, originId, fleetId, site)
            // Re-quote trip cost for the new destination instead of carrying over the old destination's quote (M14).
            val carrier = when (carrierKindName) {
                CarrierKind.COURIER.name -> originId?.let { Carrier.courierAt(it, Carrier.escortForLaunch(escortFP)) }
                else -> Fleets.byId(fleetId)?.let { Carrier.TaskGroup(it) }
            }
            val requotedCost = carrier?.tripCost(site, market.primaryEntity, mode, record.manifestUnits().toFloat())
                ?: return null
            val requotedEscortFee = if (carrier is Carrier.Courier) carrier.escortFee(site, market.primaryEntity) else 0f
            val (ver, intent) = CommLinks.buildIntent(
                currentVersion = record.intentVersion,
                kind = PendingIntentKind.DISPATCH_LAUNCH,
                delayTarget = delayTarget,
                targetMarketId = market.id,
                modeName = mode.name,
                carrierKindName = carrierKindName,
                carrierFleetId = fleetId,
                carrierOriginMarketId = originId,
                priceLimit = requotedCost,
                escortFP = escortFP,
                escortFee = requotedEscortFee,
                expectedTripCost = requotedCost,
            )
            record.intentVersion = ver
            record.pendingIntent = intent
            record.mode = mode
            record.targetMarketId = market.id
            return 0f
        }
        val cost = redirectCost(record, mode, market)
        val costLong = Math.round(cost.toDouble())
        if (!PlayerTreasury.withdrawCredits(costLong)) return null
        // Every accepted immediate redirect supersedes any older queued intent (e.g. a stale cancel) (M14).
        record.intentVersion = CommDelayRules.revokeVersion(record.intentVersion)
        record.pendingIntent = null
        if (record.carrier == CarrierKind.TASK_GROUP) {
            record.insurancePaid += costLong
        } else {
            if (mode == DispatchMode.STORE) {
                val from = cargoLocation(record)
                val siteLy = from?.let { siteToMarketLy(record, it, market.primaryEntity) } ?: record.siteLy
                val freightDue = DispatchEstimates.storeFreightDue(
                    record.manifestUnits().toFloat(),
                    siteLy,
                    ModSettings.current.dispatch.courierStoreFeePerUnitLy,
                    record.storeFreightPaid,
                )
                record.storeFreightPaid += freightDue
                record.siteLy = maxOf(record.siteLy, siteLy)
            }
            // Note: switching STORE -> SELL intentionally preserves storeFreightPaid so round-trips never double-charge (M17).
            record.prepaid += cost
        }
        record.mode = mode
        record.targetMarketId = market.id
        return cost
    }

    /** Applies redirect immediately when online/local, otherwise queues the latest intent overwriting prior ones. */
    fun redirectOrQueue(recordId: String, mode: DispatchMode, market: MarketAPI): RedirectResult {
        val record = records[recordId] ?: return RedirectResult.Failed
        if (expire(record)) return RedirectResult.Failed
        if (!canRedirect(record)) return RedirectResult.Failed
        if (record.stage == DispatchStage.AWAITING_DISPATCH) {
            val cost = redirect(recordId, mode, market) ?: return RedirectResult.Failed
            val delayTarget = awaitingCommandTarget(
                record.pendingIntent?.carrierKindName ?: record.carrier.name,
                record.pendingIntent?.carrierOriginMarketId ?: record.originMarketId,
                record.pendingIntent?.carrierFleetId ?: record.fleetId,
                cargoLocation(record),
            )
            return if (CommLinks.isInstant(delayTarget)) RedirectResult.Applied(cost) else RedirectResult.Queued(CommLinks.delayDays(delayTarget))
        }
        val target = cargoLocation(record)
        if (CommLinks.isInstant(target)) {
            val cost = redirect(recordId, mode, market) ?: return RedirectResult.Failed
            return RedirectResult.Applied(cost)
        }
        val estCost = redirectCost(record, mode, market)
        val delay = CommLinks.delayDays(target)
        val (ver, intent) = CommLinks.buildIntent(
            currentVersion = record.intentVersion,
            kind = PendingIntentKind.DISPATCH_REDIRECT,
            delayTarget = target,
            targetMarketId = market.id,
            modeName = mode.name,
            priceLimit = estCost,
            expectedTripCost = estCost,
        )
        record.intentVersion = ver
        record.pendingIntent = intent
        return RedirectResult.Queued(delay)
    }

    /** Actual recipient entity used for remote-command delay calculation on AWAITING_DISPATCH records (M14). */
    private fun awaitingCommandTarget(
        carrierKindName: String,
        originMarketId: String?,
        carrierFleetId: String?,
        fallbackSite: SectorEntityToken?,
    ): SectorEntityToken? = when (carrierKindName) {
        CarrierKind.COURIER.name -> Markets.byId(originMarketId)?.primaryEntity ?: fallbackSite
        else -> Fleets.byId(carrierFleetId) ?: fallbackSite
    }

    /**
     * Calls the carrier off. On its way to the site, it turns back and the cargo stays in the site.
     * With the cargo aboard, it leaves the cargo in a site where it is, or, in hyperspace, once it is
     * in a star system. Either way the dispatch then waits for the player like an orphaned one.
     */
    fun cancel(recordId: String): Boolean {
        if (recordId in activeTransfers()) return false
        val record = records[recordId] ?: return false
        if (expire(record)) return false
        if (!hasOrders(record)) return false
        if (CombatReconciler.get().isFrozen(record.fleetId)) return false
        val carrierFleet = Fleets.byId(record.fleetId)
        if (carrierFleet != null && record.carrier == CarrierKind.TASK_GROUP && !FleetDutyPolicy.canModifyAssignments(carrierFleet)) {
            return false
        }
        record.intentVersion = CommDelayRules.revokeVersion(record.intentVersion)
        record.pendingIntent = null
        if (record.stage == DispatchStage.AWAITING_DISPATCH) {
            val site = CargoSites.byId(record.siteId) ?: return false
            record.fleetId = null
            record.stage = DispatchStage.ORPHANED
            return true
        }
        if (record.stage == DispatchStage.TO_SITE) {
            val site = CargoSites.byId(record.siteId) ?: return false
            orphan(record, site, announce = false)
            return true
        }
        val fleet = carrierFleet ?: return false
        dropOrDefer(record, fleet, announce = false)
        return true
    }

    /** Cancels immediately when online/local or awaiting dispatch; otherwise queues a cancel intent. */
    fun cancelOrQueue(recordId: String): CancelResult {
        if (recordId in activeTransfers()) return CancelResult.Failed
        val record = records[recordId] ?: return CancelResult.Failed
        if (expire(record)) return CancelResult.Failed
        if (!hasOrders(record)) return CancelResult.Failed
        if (CombatReconciler.get().isFrozen(record.fleetId)) return CancelResult.Failed
        if (record.stage == DispatchStage.AWAITING_DISPATCH) {
            return if (cancel(recordId)) CancelResult.Applied else CancelResult.Failed
        }
        val target = cargoLocation(record)
        if (CommLinks.isInstant(target)) {
            return if (cancel(recordId)) CancelResult.Applied else CancelResult.Failed
        }
        val delay = CommLinks.delayDays(target)
        val (ver, intent) = CommLinks.buildIntent(
            currentVersion = record.intentVersion,
            kind = PendingIntentKind.DISPATCH_CANCEL,
            delayTarget = target,
        )
        record.intentVersion = ver
        record.pendingIntent = intent
        return CancelResult.Queued(delay)
    }

    /**
     * Moves up to the given quantities of the manifest from the carrier into the player's cargo,
     * requiring the player to be in the same container and within handover range.
     */
    fun takeBack(recordId: String, items: Map<CargoKey, Float>): Int {
        val record = records[recordId] ?: return 0
        if (expire(record)) return 0
        if (!hasCargoAboard(record)) return 0
        if (CombatReconciler.get().isFrozen(record.fleetId)) return 0
        val fleet = Fleets.byId(record.fleetId) ?: return 0
        val player = Global.getSector().playerFleet ?: return 0
        if (!isWithinReach(
                playerLoc = player.containingLocation,
                targetLoc = fleet.containingLocation,
                playerAlive = player.isAlive && !player.isInHyperspaceTransition && player.battle == null,
                targetExpired = !fleet.isAlive || fleet.isExpired,
                distance = Misc.getDistance(player.location, fleet.location),
                maxDistance = TAKE_BACK_DISTANCE,
            )
        ) {
            log.warn("Rejected out-of-range takeBack for $recordId")
            return 0
        }
        val cargo = player.cargo
        var moved = 0f
        for (line in record.manifest) {
            val wanted = items[line.key] ?: continue
            val amount = CargoRules.move(fleet.cargo, cargo, line.key, minOf(wanted, line.quantity))
            line.quantity = (line.quantity - amount).coerceAtLeast(0f)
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

    private fun launchCarrier(
        record: DispatchRecord,
        carrier: Carrier,
        targetMarket: MarketAPI,
        mode: DispatchMode,
        tripCost: Float,
        site: SectorEntityToken,
    ): Boolean {
        val fleet = carrier.fleet
        val epoch = AutoTradeManager.get().nextEpoch()
        val unshielded = BalancePolicy.unshieldedFleets()
        val courierEscortFP = if (carrier is Carrier.Courier) carrier.escortFP else 0
        val courierEscortFee = if (carrier is Carrier.Courier) carrier.escortFee(site, targetMarket.primaryEntity) else 0f
        var spawnedCourier: CampaignFleetAPI? = null
        var assignedTaskGroup: CampaignFleetAPI? = null
        val prevSnapshot = SnapshotForRollback(record)
        try {
            when (carrier) {
                is Carrier.Courier -> {
                    carrier.spawn()
                    spawnedCourier = fleet
                    record.originMarketId = carrier.origin.id
                    record.siteLy = Misc.getDistanceLY(site, targetMarket.primaryEntity)
                    record.storeFreightPaid = if (mode == DispatchMode.STORE) {
                        DispatchEstimates.storeFee(
                            record.manifestUnits().toFloat(),
                            record.siteLy,
                            ModSettings.current.dispatch.courierStoreFeePerUnitLy,
                        )
                    } else {
                        0f
                    }
                }
                is Carrier.TaskGroup -> {
                    if (!Logistics.canAcceptDispatch(fleet)) return false
                    if (!NexBridge.assignHaulTask(fleet, taskTimeLimit(), Text.get("dispatch.activity.toSiteShort"), record.id, epoch)) {
                        return false
                    }
                    assignedTaskGroup = fleet
                    record.originMarketId = null
                    record.siteLy = Misc.getDistanceLY(site, targetMarket.primaryEntity)
                    record.storeFreightPaid = 0f
                }
            }
            record.carrier = carrier.kind
            record.feeRate = carrier.feeRate
            record.prepaid += tripCost
            record.targetMarketId = targetMarket.id
            record.mode = mode
            record.fleetId = fleet.id
            record.assignmentEpoch = epoch
            record.carrierEpoch = if (carrier is Carrier.TaskGroup) {
                NexBridge.carrierEpoch(fleet, epoch)
            } else {
                CarrierIdentity.format("courier", fleet.id, epoch)
            }
            record.unshieldedContract = unshielded && record.insurancePaid == 0L
            record.escortFP = courierEscortFP
            record.escortFeePaid = courierEscortFee
            record.stage = DispatchStage.TO_SITE
            record.pausedReason = null
            FleetDutyPolicy.reconcile(fleet, dutyModeOf(record), holdsOurTask = true)
            CombatReconciler.get().trackFleet(
                fleet = fleet,
                groupId = if (carrier is Carrier.TaskGroup) NexBridge.groupId(fleet) else null,
                carrierEpoch = record.carrierEpoch,
                unshieldedContract = record.unshieldedContract,
            )
            if (FleetDutyPolicy.canModifyAssignments(fleet)) fleet.clearAssignments()
            return true
        } catch (e: RuntimeException) {
            log.error("launchCarrier failed for ${record.id}; rolling back spawned courier or assigned Nex task.", e)
            prevSnapshot.restore(record)
            rollbackLaunchedCarrier(
                spawnedCourier = spawnedCourier != null,
                assignedTaskGroup = assignedTaskGroup != null,
                retireListener = { runCatching { TIHCombatListener.retireAll(fleet) } },
                releaseFlags = { runCatching { FleetDutyPolicy.release(fleet, hasOurTaskOrLegacyOwnership = true) } },
                despawnCourier = {
                    if (fleet.isAlive && !fleet.isExpired) {
                        runCatching { fleet.despawn(FleetDespawnReason.OTHER, null) }
                    }
                },
                restoreTaskGroup = {
                    runCatching { NexBridge.endHaul(fleet, Markets.nearest(fleet)?.primaryEntity, record.id, epoch) }
                },
            )
            throw e
        }
    }

    private class SnapshotForRollback(record: DispatchRecord) {
        private val carrier = record.carrier
        private val feeRate = record.feeRate
        private val prepaid = record.prepaid
        private val targetMarketId = record.targetMarketId
        private val mode = record.mode
        private val fleetId = record.fleetId
        private val assignmentEpoch = record.assignmentEpoch
        private val carrierEpoch = record.carrierEpoch
        private val originMarketId = record.originMarketId
        private val siteLy = record.siteLy
        private val storeFreightPaid = record.storeFreightPaid
        private val unshielded = record.unshieldedContract
        private val escortFP = record.escortFP
        private val escortFeePaid = record.escortFeePaid
        private val stage = record.stage
        private val pausedReason = record.pausedReason

        fun restore(record: DispatchRecord) {
            record.carrier = carrier
            record.feeRate = feeRate
            record.prepaid = prepaid
            record.targetMarketId = targetMarketId
            record.mode = mode
            record.fleetId = fleetId
            record.assignmentEpoch = assignmentEpoch
            record.carrierEpoch = carrierEpoch
            record.originMarketId = originMarketId
            record.siteLy = siteLy
            record.storeFreightPaid = storeFreightPaid
            record.unshieldedContract = unshielded
            record.escortFP = escortFP
            record.escortFeePaid = escortFeePaid
            record.stage = stage
            record.pausedReason = pausedReason
        }
    }

    private fun notifyLaunched(carrier: Carrier, targetMarketId: String, tripCost: Float) {
        notify("dispatch.notify.launchedTitle") {
            Text.line(this, "dispatch.notify.carrier", listOf(carrier.name to hl()))
            Text.line(this, "dispatch.notify.destination", listOf(nameOf(targetMarketId) to hl()))
            if (tripCost > 0f) Text.line(this, "dispatch.notify.tripCost", listOf(Text.credits(tripCost) to hl()))
        }
    }

    override fun advance(amount: Float) {
        CombatReconciler.get().reconcileIfDirty()
        if (Economy.busy()) return
        val tick = interval ?: IntervalUtil(TICK_MIN_DAYS, TICK_MAX_DAYS).also { interval = it }
        tick.advance(Misc.getDays(amount))
        if (!tick.intervalElapsed()) return

        for (record in records.values.toList()) {
            try {
                if (expire(record)) continue
                processPendingIntent(record)
                if (records.containsKey(record.id)) step(record)
            } catch (e: RuntimeException) {
                log.error("Loot dispatch ${record.id} failed in ${record.stage}", e)
                recover(record)
            }
        }
    }

    /** Delivers the latest queued remote intent once comm relay reconnects or the delay elapses. */
    private fun processPendingIntent(record: DispatchRecord) {
        val intent = record.pendingIntent ?: return
        if (!CommLinks.shouldDeliver(intent)) return
        if (!CommDelayRules.isFresh(intent, record.intentVersion)) {
            record.pendingIntent = null
            return
        }
        // Keep queued intent intact while fleet is frozen, engaged or fleeing (M07/M14).
        if (CombatReconciler.get().isFrozen(record.fleetId)) return
        val existingFleet = Fleets.byId(intent.carrierFleetId ?: record.fleetId)
        val isTaskGroup = (intent.carrierKindName ?: record.carrier.name) == CarrierKind.TASK_GROUP.name
        if (existingFleet != null && isTaskGroup && !FleetDutyPolicy.canModifyAssignments(existingFleet)) {
            return
        }
        when (intent.kind) {
            PendingIntentKind.DISPATCH_LAUNCH -> {
                record.pendingIntent = null
                executeQueuedLaunch(record, intent)
            }
            PendingIntentKind.DISPATCH_REDIRECT -> {
                val target = Markets.byId(intent.targetMarketId)
                val mode = runCatching { DispatchMode.valueOf(intent.modeName ?: "") }.getOrNull()
                if (target == null || mode == null) {
                    record.pendingIntent = null
                    notify("dispatch.notify.intentFailedTitle") {
                        Text.line(this, "dispatch.notify.intentTargetInvalid", listOf((intent.targetMarketId ?: "?") to hl()))
                    }
                    return
                }
                if (!canRedirect(record)) {
                    // Temporary freeze keeps intent intact; permanent loss consumes with explicit reason (M14).
                    if (CombatReconciler.get().isFrozen(record.fleetId) ||
                        (existingFleet != null && isTaskGroup && !FleetDutyPolicy.canModifyAssignments(existingFleet))
                    ) {
                        return
                    }
                    record.pendingIntent = null
                    notify("dispatch.notify.intentFailedTitle") {
                        Text.line(this, "dispatch.notify.intentCarrierGone", listOf(nameOf(target.id) to hl()))
                    }
                    return
                }
                val validTarget = when (mode) {
                    DispatchMode.STORE -> Misc.playerHasStorageAccess(target)
                    DispatchMode.SELL -> Markets.isTradeable(target, Global.getSector().playerFaction)
                }
                if (!validTarget) {
                    record.pendingIntent = null
                    notify("dispatch.notify.intentFailedTitle") {
                        Text.line(this, "dispatch.notify.intentTargetInvalid", listOf(target.name to hl()))
                    }
                    return
                }
                val actualCost = redirectCost(record, mode, target)
                record.pendingIntent = null
                if (intent.exceedsPriceLimit(actualCost, PRICE_TOLERANCE)) {
                    notify("dispatch.notify.intentFailedTitle") {
                        Text.line(this, "dispatch.notify.intentPriceExceeded", listOf(target.name to hl(), Text.credits(actualCost) to hl()))
                    }
                    return
                }
                if (redirect(record.id, mode, target) == null) {
                    notify("dispatch.notify.intentFailedTitle") {
                        Text.line(this, "dispatch.notify.intentCannotAfford", listOf(Text.credits(actualCost) to hl()))
                    }
                }
            }
            PendingIntentKind.DISPATCH_CANCEL -> {
                if (existingFleet != null && isTaskGroup && !FleetDutyPolicy.canModifyAssignments(existingFleet)) return
                record.pendingIntent = null
                cancel(record.id)
            }
            else -> record.pendingIntent = null
        }
    }

    private fun validDestination(market: MarketAPI, mode: DispatchMode): Boolean =
        market.primaryEntity != null && when (mode) {
            DispatchMode.STORE -> Misc.playerHasStorageAccess(market)
            DispatchMode.SELL -> Markets.isTradeable(market, Global.getSector().playerFaction)
        }

    private fun executeQueuedLaunch(record: DispatchRecord, intent: theinvisiblehand.core.logistics.PendingOrderIntent) {
        val site = CargoSites.byId(record.siteId) ?: return lose(record)
        val mode = runCatching { DispatchMode.valueOf(intent.modeName ?: record.mode.name) }.getOrDefault(record.mode)
        val targetMarket = Markets.byId(intent.targetMarketId ?: record.targetMarketId)
        if (targetMarket == null || !validDestination(targetMarket, mode)) {
            record.fleetId = null
            record.stage = DispatchStage.ORPHANED
            notify("dispatch.notify.intentFailedTitle") {
                Text.line(this, "dispatch.notify.intentTargetInvalid", listOf((targetMarket?.name ?: intent.targetMarketId ?: "?") to hl()))
            }
            return
        }
        val carrier: Carrier? = when (intent.carrierKindName ?: record.carrier.name) {
            CarrierKind.COURIER.name -> {
                val originId = intent.carrierOriginMarketId ?: record.originMarketId ?: return orphanNoCarrier(record, site, "no_origin")
                Carrier.courierAt(originId, Carrier.escortForLaunch(intent.escortFP))
            }
            else -> Fleets.byId(intent.carrierFleetId ?: record.fleetId)?.takeIf { Logistics.canAcceptDispatch(it) }?.let { Carrier.TaskGroup(it) }
        }
        if (carrier == null || !carrier.isAvailable()) {
            return orphanNoCarrier(record, site, "dispatch.notify.intentCarrierGone")
        }
        val room = carrier.room()
        val load = CargoRules.load(record.manifest)
        if (!canLoadWholeManifest(room, load)) {
            return orphanNoCarrier(record, site, "dispatch.notify.intentNoRoom")
        }
        val actualCost = carrier.tripCost(site, targetMarket.primaryEntity, mode, record.manifestUnits().toFloat())
        if (intent.exceedsPriceLimit(actualCost, PRICE_TOLERANCE)) {
            notify("dispatch.notify.intentFailedTitle") {
                Text.line(this, "dispatch.notify.intentPriceExceeded", listOf(targetMarket.name to hl(), Text.credits(actualCost) to hl()))
            }
            record.fleetId = null
            record.stage = DispatchStage.ORPHANED
            return
        }
        if (!PlayerTreasury.withdraw(actualCost)) {
            notify("dispatch.notify.intentFailedTitle") {
                Text.line(this, "dispatch.notify.intentCannotAfford", listOf(Text.credits(actualCost) to hl()))
            }
            record.fleetId = null
            record.stage = DispatchStage.ORPHANED
            return
        }
        val launched = try {
            launchCarrier(record, carrier, targetMarket, mode, actualCost, site)
        } catch (e: RuntimeException) {
            log.error("Failed to launch queued dispatch ${record.id}; refunding and orphaning site.", e)
            false
        }
        if (!launched) {
            PlayerTreasury.deposit(actualCost)
            record.fleetId = null
            record.stage = DispatchStage.ORPHANED
            notify("dispatch.notify.intentFailedTitle") {
                Text.line(this, "dispatch.notify.intentCarrierGone", listOf(CargoSites.where(site) to hl()))
            }
            return
        }
        runCatching { notifyLaunched(carrier, targetMarket.id, actualCost) }
    }

    private fun orphanNoCarrier(record: DispatchRecord, site: SectorEntityToken, msgKey: String) {
        record.fleetId = null
        record.stage = DispatchStage.ORPHANED
        notify("dispatch.notify.intentFailedTitle") {
            val safeKey = if (msgKey.startsWith("dispatch.")) msgKey else "dispatch.notify.intentCarrierGone"
            Text.line(this, safeKey, listOf(CargoSites.where(site) to hl()))
        }
    }

    override fun isDone(): Boolean = false

    override fun runWhilePaused(): Boolean = false

    private fun step(record: DispatchRecord) {
        if (record.pausedReason != null || CombatReconciler.get().isFrozen(record.fleetId)) return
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
            DispatchStage.AWAITING_DISPATCH -> if (CargoSites.byId(record.siteId) == null) lose(record)
        }
    }

    // --- stages --------------------------------------------------------------------------------

    private fun toSite(record: DispatchRecord) {
        val site = CargoSites.byId(record.siteId) ?: return lose(record)
        val fleet = carrier(record)
        if (fleet == null) {
            val raw = Fleets.byId(record.fleetId)
            if (raw == null) {
                CombatReconciler.get().handleMissingFleet(record.fleetId ?: return orphan(record, site), record.carrierEpoch?.substringBefore('|'), record.carrierEpoch)
                return
            }
            return orphan(record, site)
        }
        if (CombatReconciler.get().isFrozen(fleet.id) || !FleetDutyPolicy.canModifyAssignments(fleet)) return
        FleetDutyPolicy.reconcile(fleet, dutyModeOf(record), holdsOurTask = true)
        go(record, fleet, site, Text.format("dispatch.activity.toSite", CargoSites.where(site)))
        if (!arrived(fleet, site)) return
        // Refresh all three hold capacities before pickup; if the whole manifest does not fit, keep the site intact.
        val cargo = Fleets.cargo(fleet)
        val room = CargoRules.room(cargo)
        val load = CargoRules.load(record.manifest)
        if (!canLoadWholeManifest(room, load)) {
            log.warn("Dispatch ${record.id}: ${fleet.name} cannot hold manifest ($load vs $room); keeping site ${site.id} orphaned.")
            notify("dispatch.notify.noRoomOrphanedTitle") {
                Text.line(this, "dispatch.notify.noRoomOrphaned", listOf(fleet.name to hl(), CargoSites.where(site) to hl()))
            }
            orphan(record, site, announce = false)
            return
        }
        transferSiteToCarrier(record, site, fleet)
    }

    /**
     * Single atomic handoff commit point (C02): verifies every line added in full before removing [site]
     * and switching stage to [DispatchStage.TRAVELING]. Post-commit insurance or notification failures
     * NEVER roll back committed cargo or pass the already-removed site to [orphan].
     */
    private fun transferSiteToCarrier(record: DispatchRecord, site: SectorEntityToken, fleet: CampaignFleetAPI): Boolean {
        val transfers = activeTransfers()
        if (!transfers.add(record.id)) return false
        return try {
            val cargo = Fleets.cargo(fleet)
            val lines = record.manifest.filter { it.quantity.isFinite() && it.quantity > 0f }
            val ok = executeSiteHandoff(
                lines = lines,
                addLine = { line -> CargoRules.addActual(cargo, line.key, line.quantity) },
                removeAdded = { line, qty -> CargoRules.removeActual(cargo, line.key, qty) },
                commit = {
                    CargoSites.remove(site)
                    if (record.groundSince != NEVER && record.groundSince != 0L) {
                        record.pauseGroundClock(CampaignClock.daysSince(record.groundSince))
                    }
                    record.siteId = null
                    record.stage = DispatchStage.TRAVELING
                },
                onAfterCommit = {
                    chargeTaskGroupInsurance(record, fleet)
                },
                onRollbackError = { e ->
                    log.error("Site handoff failed for ${record.id}; rolled back carrier cargo and kept site.", e)
                    orphan(record, site, announce = true)
                },
                onAfterCommitError = { e ->
                    log.error("Post-commit insurance/notification failed for ${record.id}; handoff stays committed.", e)
                },
            )
            ok
        } finally {
            transfers.remove(record.id)
        }
    }

    private fun travel(record: DispatchRecord) {
        val fleet = carrier(record)
        if (fleet == null) {
            // A task group the player gave other orders still has the cargo aboard.
            val raw = Fleets.byId(record.fleetId)
            if (raw != null) {
                dropOrDefer(record, raw)
            } else {
                CombatReconciler.get().handleMissingFleet(record.fleetId ?: return lose(record), record.carrierEpoch?.substringBefore('|'), record.carrierEpoch)
            }
            return
        }
        if (CombatReconciler.get().isFrozen(fleet.id) || !FleetDutyPolicy.canModifyAssignments(fleet)) return
        FleetDutyPolicy.reconcile(fleet, dutyModeOf(record), holdsOurTask = true)
        if (record.mode == DispatchMode.STORE) store(record, fleet) else sell(record, fleet)
    }

    /**
     * The carrier is to leave the cargo in a site but is in hyperspace: it keeps heading for the star system
     * it was flying to, or the nearest market's when that target is gone, and drops the cargo there.
     */
    private fun dropping(record: DispatchRecord) {
        val fleet = Fleets.byId(record.fleetId) ?: run {
            CombatReconciler.get().handleMissingFleet(record.fleetId ?: return lose(record), record.carrierEpoch?.substringBefore('|'), record.carrierEpoch)
            return
        }
        if (CombatReconciler.get().isFrozen(fleet.id) || !FleetDutyPolicy.canModifyAssignments(fleet)) return
        if (!fleet.isInHyperspace) return dropFrom(record, fleet)
        // A task group the player gave other orders follows those, able to fight again; it drops the cargo when
        // they lead out of hyperspace.
        if (carrier(record) == null) return FleetDutyPolicy.release(fleet, hasOurTaskOrLegacyOwnership = true)
        FleetDutyPolicy.reconcile(fleet, dutyModeOf(record), holdsOurTask = true)
        val target = fleet.currentAssignment?.target?.takeIf { !it.isExpired && it.containingLocation?.isHyperspace == false }
            ?: Markets.nearest(fleet)?.primaryEntity
            ?: return
        go(record, fleet, target, Text.get("dispatch.activity.dropping"))
    }

    private fun sell(record: DispatchRecord, fleet: CampaignFleetAPI) {
        val candidate = Markets.byId(record.targetMarketId)
        val block = theinvisiblehand.core.logistics.FleetDutyRules.preFlightBlock(
            tradeable = candidate != null && Markets.isTradeable(candidate, Global.getSector().playerFaction),
            blockaded = candidate?.hasCondition(com.fs.starfarer.api.impl.campaign.ids.Conditions.BLOCKADED) == true,
            inBattle = fleet.battle != null,
            isFleeing = !FleetDutyPolicy.canModifyAssignments(fleet),
            canFit = true,
        )
        if (block == theinvisiblehand.core.logistics.PreFlightBlock.IN_BATTLE ||
            block == theinvisiblehand.core.logistics.PreFlightBlock.FLEEING
        ) return
        val market = if (block == null && candidate != null) candidate else return reroute(record, fleet, afterSale = false)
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
        if (sale.reportUnknown) {
            record.pausedReason = "external_unknown:sell:${market.id}"
            notify("dispatch.notify.pausedTitle") { Text.line(this, "dispatch.notify.paused", listOf(record.id to hl())) }
            return
        }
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
        // Only drop lines actually transferred; never discard unaccounted cargo silently.
        record.manifest.removeAll { it.quantity <= 0.01f }
        if (record.manifest.isEmpty()) {
            complete(record, fleet)
        } else {
            log.warn("Dispatch ${record.id}: ${record.manifestUnits()} unit(s) remained after storing at ${market.id}; pausing.")
            record.pausedReason = "store_incomplete:${market.id}"
            notify("dispatch.notify.pausedTitle") { Text.line(this, "dispatch.notify.paused", listOf(record.id to hl())) }
        }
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
                chargeTaskGroupInsurance(record, fleet)
                notify("dispatch.notify.reroutedTitle") {
                    Text.line(this, "dispatch.notify.reroutedSell", listOf(nameOf(next.marketId) to hl()))
                }
            }
            is Reroute.Store -> {
                val targetMarket = Markets.byId(next.marketId)
                if (record.carrier == CarrierKind.COURIER && targetMarket?.primaryEntity != null) {
                    val siteLy = siteToMarketLy(record, fleet, targetMarket.primaryEntity)
                    val freightDiff = DispatchEstimates.storeFreightDue(
                        record.manifestUnits().toFloat(),
                        siteLy,
                        ModSettings.current.dispatch.courierStoreFeePerUnitLy,
                        record.storeFreightPaid,
                    )
                    // Never let partial sale / lost buyer auto-reroute dodge unpaid courier storage freight,
                    // and never charge unauthorized credits silently (M17).
                    if (freightDiff > 0.5f) {
                        val dueLong = Math.round(freightDiff.toDouble())
                        record.pausedReason = "$STORE_FREIGHT_DUE_PREFIX${next.marketId}:$dueLong"
                        notify("dispatch.notify.storeFreightDueTitle") {
                            Text.line(this, "dispatch.notify.storeFreightDue", listOf(nameOf(next.marketId) to hl(), Text.credits(dueLong.toFloat()) to hl()))
                        }
                        return
                    }
                }
                record.mode = DispatchMode.STORE
                record.targetMarketId = next.marketId
                record.stage = DispatchStage.TRAVELING
                chargeTaskGroupInsurance(record, fleet)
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

    /**
     * Takes the cargo off [fleet] and leaves it in a site where the fleet is (C02).
     * Creates and verifies the site BEFORE removing cargo from the fleet so any failure keeps cargo aboard
     * and the stage unchanged.
     */
    private fun dropFrom(record: DispatchRecord, fleet: CampaignFleetAPI, announce: Boolean = true) {
        if (record.manifest.isEmpty()) return lose(record)
        val snapshot = record.manifest.map { ManifestLine(it.kind, it.id, it.data, it.quantity) }
        val result = executeDropFrom(
            createSite = { CargoSites.drop(fleet.containingLocation, fleet.location.x, fleet.location.y, record.id) },
            removeSite = { site -> runCatching { CargoSites.remove(site) } },
            takeFromFleet = {
                val taken = ArrayList<ManifestLine>()
                try {
                    for (line in snapshot) {
                        val removed = CargoRules.removeActual(fleet.cargo, line.key, line.quantity)
                        if (removed > 0f) taken += ManifestLine(line.kind, line.id, line.data, removed)
                    }
                    fleet.cargo.removeEmptyStacks()
                    taken
                } catch (e: RuntimeException) {
                    runCatching { CargoRules.put(taken, fleet.cargo) }
                    throw e
                }
            },
            restoreToFleet = { taken -> CargoRules.put(taken, fleet.cargo) },
            onSiteBound = { site, taken ->
                record.manifest = taken.toMutableList()
                placeAt(record, site)
                orphan(record, site, announce)
            },
        )
        when (result) {
            DropOutcome.DROPPED -> Unit
            DropOutcome.EMPTY_TAKEN -> lose(record)
            DropOutcome.FAILED -> {
                record.manifest = snapshot.toMutableList()
                log.error("dropFrom failed for ${record.id}; kept cargo aboard and preserved stage=${record.stage}.")
            }
        }
    }

    /** The manifest now waits in [site]; cumulative ground lifetime resumes without resetting. */
    private fun placeAt(record: DispatchRecord, site: SectorEntityToken) {
        val dispatch = ModSettings.current.dispatch
        record.freezeLifetimeLimit(GameMode.isExtended(), dispatch.cacheLifetimeDays, dispatch.extendedCacheLifetimeDays)
        val now = CampaignClock.now()
        record.siteId = site.id
        record.siteSince = now
        val unitsPerLy = Misc.getUnitsPerLightYear()
        record.siteHyperX = site.locationInHyperspace.x / unitsPerLy
        record.siteHyperY = site.locationInHyperspace.y / unitsPerLy
        record.hasSiteHyper = true
        record.startGroundClock(now)
        record.expiryWarned = false
    }

    /** Days until salvagers find the cache or drop of [record]; null while no cache or drop holds its cargo, or caches last for good. */
    fun daysUntilLooted(record: DispatchRecord): Float? {
        if (record.siteId == null) return null
        val groundOrigin = when {
            record.groundSince != NEVER && record.groundSince != 0L -> record.groundSince
            record.siteSince != NEVER && record.siteSince != 0L -> record.siteSince
            else -> NEVER
        }
        val elapsed = if (groundOrigin == NEVER) 0f else CampaignClock.daysSince(groundOrigin)
        return record.remainingGroundDays(elapsed, ModSettings.current.dispatch.cacheLifetimeDays, onGround = groundOrigin != NEVER)
    }

    /** One-time migration freeze for all existing un-frozen sites loaded from legacy saves (m04). */
    fun migrateLegacySites() {
        val legacyLimit = ModSettings.current.dispatch.cacheLifetimeDays
        for (record in records.values) {
            if (record.siteId != null && !record.cacheLifetimeFrozen) {
                if (record.groundSince == NEVER || record.groundSince == 0L) {
                    val legacyStart = if (record.siteSince != 0L && record.siteSince != NEVER) record.siteSince else CampaignClock.now()
                    record.siteSince = legacyStart
                    record.groundSince = legacyStart
                }
                record.migrateLegacyLifetime(legacyLimit)
            }
        }
    }

    /** Warns once before salvagers find the cargo's cache or drop, and ends the dispatch when they have. Returns true when it ended. */
    private fun expire(record: DispatchRecord): Boolean {
        if (record.siteId != null) {
            if (record.groundSince == NEVER || record.groundSince == 0L) {
                // Preserve existing siteSince for legacy saves instead of resetting their clock.
                val legacyStart = if (record.siteSince != 0L && record.siteSince != NEVER) record.siteSince else CampaignClock.now()
                record.siteSince = legacyStart
                record.groundSince = legacyStart
            }
            // Freeze legacy site lifetime once using compatible normal-mode config (m04).
            if (!record.cacheLifetimeFrozen) {
                record.migrateLegacyLifetime(ModSettings.current.dispatch.cacheLifetimeDays)
            }
        }
        val left = daysUntilLooted(record) ?: return false
        val site = CargoSites.byId(record.siteId) ?: return false
        val limit = record.effectiveLifetimeLimit(ModSettings.current.dispatch.cacheLifetimeDays)
        if (left > 0f) {
            val warnAt = minOf(EXPIRY_WARNING_DAYS, limit / 4f)
            if (!record.expiryWarned && left <= warnAt) {
                record.expiryWarned = true
                notify("dispatch.notify.expiringTitle") {
                    Text.line(this, "dispatch.notify.expiring", listOf(CargoSites.where(site) to hl(), Text.days(left) to hl()))
                }
            }
            return false
        }
        record.intentVersion = CommDelayRules.revokeVersion(record.intentVersion)
        record.pendingIntent = null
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

    /** After an error: never orphans a site for cargo that is already aboard the carrier (prevents duplication). */
    private fun recover(record: DispatchRecord) {
        try {
            val fleet = Fleets.byId(record.fleetId)
            if (hasCargoAboard(record)) {
                // Cargo already transitioned onto the carrier; clear any stray site pointer and drop once from the ship.
                if (fleet != null) {
                    record.siteId?.let { staleId -> CargoSites.byId(staleId)?.let { runCatching { CargoSites.remove(it) } } }
                    record.siteId = null
                    dropFrom(record, fleet)
                } else {
                    lose(record)
                }
                return
            }
            val site = CargoSites.byId(record.siteId)
            if (site != null) orphan(record, site) else lose(record)
        } catch (e: RuntimeException) {
            log.error("Loot dispatch ${record.id} could not be recovered; pausing record instead of dropping it.", e)
            record.pausedReason = "recovery_failed"
            runCatching { notify("dispatch.notify.pausedTitle") { Text.line(this, "dispatch.notify.paused", listOf(record.id to hl())) } }
        }
    }

    private fun end(record: DispatchRecord, intelEndKey: String?) {
        records.remove(record.id)
        LootDispatchIntel.end(record, intelEndKey)
    }

    // --- carriers ------------------------------------------------------------------------------

    /** The carrier while it still works for [record]: alive and, for a task group, still matching our token and entity generation. */
    private fun carrier(record: DispatchRecord): CampaignFleetAPI? {
        val fleet = Fleets.byId(record.fleetId) ?: return null
        if (record.carrier == CarrierKind.TASK_GROUP) {
            if (!CarrierIdentity.matchesFleet(record.carrierEpoch, fleet.id)) return null
            if (!NexBridge.holdsHaulTask(fleet, record.id, record.assignmentEpoch.takeIf { it > 0 })) return null
        }
        return fleet
    }

    /** The carrier's work is done: a courier leaves, a task group goes back to auto-trading or its previous order. */
    private fun release(record: DispatchRecord, fleet: CampaignFleetAPI) {
        when (record.carrier) {
            CarrierKind.COURIER -> {
                TIHCombatListener.retireAll(fleet)
                dismissCourier(fleet)
            }
            CarrierKind.TASK_GROUP -> {
                if (!NexBridge.holdsHaulTask(fleet, record.id, record.assignmentEpoch.takeIf { it > 0 })) return abandon(record, fleet)
                if (!FleetDutyPolicy.canModifyAssignments(fleet) || CombatReconciler.get().isFrozen(fleet.id)) return
                TIHCombatListener.retireAll(fleet)
                fleet.clearAssignments()
                if (AutoTradeManager.get().resume(fleet, releasingOrderId = record.id, releasingEpoch = record.carrierEpoch)) return
                FleetDutyPolicy.release(fleet, hasOurTaskOrLegacyOwnership = true)
                NexBridge.endHaul(fleet, Markets.nearest(fleet)?.primaryEntity, record.id, record.assignmentEpoch.takeIf { it > 0 })
            }
        }
    }

    /** Lets go of a carrier that no longer works for [record]: a task group keeps the player's newer orders. */
    private fun abandon(record: DispatchRecord, fleet: CampaignFleetAPI) {
        TIHCombatListener.retireAll(fleet)
        when (record.carrier) {
            CarrierKind.COURIER -> dismissCourier(fleet)
            CarrierKind.TASK_GROUP -> {
                if (NexBridge.holdsHaulTask(fleet, record.id, record.assignmentEpoch.takeIf { it > 0 })) release(record, fleet)
                else {
                    NexBridge.logTaskReplacement(fleet, "LootHaulTask", record.id, record.assignmentEpoch, record.carrierEpoch)
                    FleetDutyPolicy.release(fleet, hasOurTaskOrLegacyOwnership = true)
                }
            }
        }
    }

    // --- combat reconciliation hooks -----------------------------------------------------------

    fun pauseForDisband(fleetId: String) {
        records.values.filter { it.fleetId == fleetId && (hasOrders(it) || hasCargoAboard(it)) }.forEach {
            if (it.pausedReason == null) it.pausedReason = "nex_disband_pending"
        }
    }

    fun resumeFromDisband(fleetId: String) {
        records.values.filter { it.fleetId == fleetId && it.pausedReason == "nex_disband_pending" }.forEach {
            it.pausedReason = null
        }
    }

    fun pauseForRebuild(fleetId: String) {
        records.values.filter { it.fleetId == fleetId && (hasOrders(it) || hasCargoAboard(it)) }.forEach {
            if (it.pausedReason == null) it.pausedReason = "nex_rebuild_paused"
        }
    }

    fun resumeFromRebuild(fleetId: String) {
        records.values.filter { it.fleetId == fleetId && it.pausedReason == "nex_rebuild_paused" }.forEach {
            it.pausedReason = null
        }
    }

    fun pauseForMissingGrace(fleetId: String) {
        records.values.filter { it.fleetId == fleetId && (hasOrders(it) || hasCargoAboard(it)) }.forEach {
            if (it.pausedReason == null) it.pausedReason = "missing_grace"
        }
    }

    fun resumeFromMissingGrace(fleetId: String) {
        records.values.filter { it.fleetId == fleetId && it.pausedReason == "missing_grace" }.forEach {
            it.pausedReason = null
        }
    }

    fun pauseForRetreat(fleetId: String, reasonCode: String) {
        records.values.filter { it.fleetId == fleetId && (hasOrders(it) || hasCargoAboard(it)) }.forEach {
            it.pausedReason = reasonCode
        }
    }

    fun resumeFromPause(fleetId: String) {
        records.values.filter {
            it.fleetId == fleetId &&
                it.pausedReason != null &&
                it.pausedReason?.startsWith(EXTERNAL_UNKNOWN_PREFIX) != true &&
                it.pausedReason?.startsWith(STORE_FREIGHT_DUE_PREFIX) != true
        }.forEach {
            it.pausedReason = null
        }
    }

    /** Acknowledges an external_unknown sale report without re-selling sold goods (M11). */
    fun acknowledgeExternalUnknown(recordId: String) {
        val record = records[recordId] ?: return
        if (record.pausedReason?.startsWith(EXTERNAL_UNKNOWN_PREFIX) != true) return
        record.pausedReason = null
        val fleet = carrier(record) ?: Fleets.byId(record.fleetId) ?: return
        if (record.manifest.isEmpty()) complete(record, fleet) else reroute(record, fleet, afterSale = true)
    }

    /** Player confirms paying unpaid courier storage freight differential after auto-reroute (M17). */
    fun payStoreFreightAndReroute(recordId: String): Boolean {
        val record = records[recordId] ?: return false
        val reason = record.pausedReason ?: return false
        if (!reason.startsWith(STORE_FREIGHT_DUE_PREFIX)) return false
        val parts = reason.removePrefix(STORE_FREIGHT_DUE_PREFIX).split(':')
        val marketId = parts.getOrNull(0) ?: return false
        val market = Markets.byId(marketId)?.takeIf { it.primaryEntity != null && Misc.playerHasStorageAccess(it) } ?: return false
        val fleet = Fleets.byId(record.fleetId) ?: return false
        val siteLy = siteToMarketLy(record, fleet, market.primaryEntity)
        val freightDiff = DispatchEstimates.storeFreightDue(
            record.manifestUnits().toFloat(),
            siteLy,
            ModSettings.current.dispatch.courierStoreFeePerUnitLy,
            record.storeFreightPaid,
        )
        val dueLong = Math.round(freightDiff.toDouble())
        if (dueLong > 0L && !PlayerTreasury.withdrawCredits(dueLong)) return false
        record.storeFreightPaid += freightDiff
        record.prepaid += dueLong.toFloat()
        record.siteLy = maxOf(record.siteLy, siteLy)
        record.mode = DispatchMode.STORE
        record.targetMarketId = market.id
        record.stage = DispatchStage.TRAVELING
        record.pausedReason = null
        return true
    }

    /** Cancels a paused dispatch holding unpaid store freight or incomplete storage, dropping cargo safely (M11/M17). */
    fun cancelPausedDispatch(recordId: String): Boolean {
        val record = records[recordId] ?: return false
        if (record.pausedReason == null) return cancel(recordId)
        if (CombatReconciler.get().isFrozen(record.fleetId)) return false
        val fleet = Fleets.byId(record.fleetId) ?: return false
        if (record.carrier == CarrierKind.TASK_GROUP && !FleetDutyPolicy.canModifyAssignments(fleet)) return false
        record.pausedReason = null
        if (hasCargoAboard(record)) dropOrDefer(record, fleet, announce = true)
        else {
            val site = CargoSites.byId(record.siteId) ?: return false
            orphan(record, site, announce = false)
        }
        return true
    }

    /** Writes off only the net shortfall of loaded manifest items after surviving combat. */
    fun applySurvivingLoss(fleet: CampaignFleetAPI, incidentId: String, combatLedger: CombatIncidentLedger): Boolean {
        val record = records.values.firstOrNull { it.fleetId == fleet.id && hasCargoAboard(it) } ?: return false
        val cargo = Fleets.cargo(fleet)
        var anyLoss = false
        for (line in record.manifest.toList()) {
            val lineKey = "disp:${record.id}:${line.kind}:${line.id}:${line.data.orEmpty()}"
            val current = CargoRules.quantity(cargo, line.key)
            val shortfall = CombatResolutionRules.netShortfall(line.quantity, current)
            if (shortfall <= 0.01f) continue
            if (!combatLedger.claimWriteOff(incidentId, lineKey)) continue
            line.quantity = (line.quantity - shortfall).coerceAtLeast(0f)
            anyLoss = true
            combatLedger.recordReceipt(
                CombatLossReceipt(
                    incidentId = incidentId,
                    lotOrLineId = lineKey,
                    orderId = record.id,
                    commodityOrShipId = line.id,
                    quantity = shortfall,
                    cost = 0L,
                    timestamp = CampaignClock.now(),
                    isShip = false,
                    groupId = record.carrierEpoch?.substringBefore('|'),
                    carrierEpoch = record.carrierEpoch,
                ),
            )
        }
        record.manifest.removeAll { it.quantity <= 0.01f }
        if (record.manifest.isEmpty()) complete(record, fleet)
        return anyLoss
    }

    /**
     * Confirmed destruction:
     * - Before pickup ([DispatchStage.TO_SITE]): keeps the original cache/drop and remaining lifetime intact as ORPHANED.
     * - After pickup ([DispatchStage.TRAVELING]/[DispatchStage.DROPPING]): writes off only the loaded manifest idempotently.
     */
    fun settleConfirmedDestroyed(fleetId: String, incidentId: String, combatLedger: CombatIncidentLedger) {
        val matching = records.values.filter { it.fleetId == fleetId && (hasOrders(it) || hasCargoAboard(it)) }
        for (record in matching) {
            if (record.stage == DispatchStage.TO_SITE) {
                val site = CargoSites.byId(record.siteId)
                if (site != null) {
                    record.fleetId = null
                    record.stage = DispatchStage.ORPHANED
                    record.pausedReason = null
                    notify("dispatch.notify.orphanedTitle") {
                        Text.line(this, "dispatch.notify.orphaned", listOf(CargoSites.where(site) to hl()))
                    }
                    continue
                }
            }
            for (line in record.manifest) {
                val lineKey = "disp:${record.id}:${line.kind}:${line.id}:${line.data.orEmpty()}"
                if (!combatLedger.claimWriteOff(incidentId, lineKey)) continue
                combatLedger.recordReceipt(
                    CombatLossReceipt(
                        incidentId = incidentId,
                        lotOrLineId = lineKey,
                        orderId = record.id,
                        commodityOrShipId = line.id,
                        quantity = line.quantity,
                        cost = 0L,
                        timestamp = CampaignClock.now(),
                        isShip = false,
                        groupId = record.carrierEpoch?.substringBefore('|'),
                        carrierEpoch = record.carrierEpoch,
                    ),
                )
            }
            notify("dispatch.notify.lost") {}
            end(record, "dispatch.intel.end.lost")
        }
    }

    /** Nex `disband()` transferred cargo aboard to the player; keep uncollected sites orphaned instead of duplicating or booking loss. */
    fun settleNexDisbanded(fleetId: String) {
        val matching = records.values.filter { it.fleetId == fleetId && (hasOrders(it) || hasCargoAboard(it)) }
        for (record in matching) {
            if (record.stage == DispatchStage.TO_SITE) {
                val site = CargoSites.byId(record.siteId)
                if (site != null) {
                    record.fleetId = null
                    record.stage = DispatchStage.ORPHANED
                    record.pausedReason = null
                    continue
                }
            }
            if (record.manifestUnits() > 0) notify("dispatch.notify.groupGone") {}
            end(record, "dispatch.intel.end.groupGone")
        }
    }

    fun settleEntityReplaced(fleetId: String, incidentId: String, combatLedger: CombatIncidentLedger) =
        settleConfirmedDestroyed(fleetId, incidentId, combatLedger)

    fun settleMissingExpired(fleetId: String, incidentId: String, combatLedger: CombatIncidentLedger) {
        val matching = records.values.filter { it.fleetId == fleetId && (hasOrders(it) || hasCargoAboard(it)) }
        for (record in matching) {
            if (record.stage == DispatchStage.TO_SITE) {
                val site = CargoSites.byId(record.siteId)
                if (site != null) {
                    record.fleetId = null
                    record.stage = DispatchStage.ORPHANED
                    record.pausedReason = null
                    continue
                }
            }
            log.warn("Dispatch ${record.id} carrier $fleetId stayed missing past grace window (incident=$incidentId).")
            lose(record)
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
        if (!FleetDutyPolicy.canModifyAssignments(fleet)) return
        fleet.clearAssignments()
        fleet.addAssignment(FleetAssignment.GO_TO_LOCATION_AND_DESPAWN, home, ORDER_DAYS, Text.format("dispatch.activity.returningHome", home.name))
    }

    private fun go(record: DispatchRecord, fleet: CampaignFleetAPI, target: SectorEntityToken, text: String) {
        Fleets.goTo(fleet, target, text)
        if (record.carrier == CarrierKind.TASK_GROUP) NexBridge.showActivity(fleet, text, null, target, taskTimeLimit())
    }

    private fun arrived(fleet: CampaignFleetAPI, target: SectorEntityToken): Boolean = Fleets.arrived(fleet, target, ARRIVAL_DISTANCE)

    private fun chargeTaskGroupInsurance(record: DispatchRecord, fleet: CampaignFleetAPI) {
        if (record.carrier != CarrierKind.TASK_GROUP || record.manifest.isEmpty()) return
        val destMarket = Markets.byId(record.targetMarketId) ?: return
        val load = CargoRules.load(record.manifest)
        val space = load.cargo + load.fuel + load.personnel
        val insuredValue = FleetEscort.estimateManifestValue(record.manifest)
        val delta = FleetEscort.chargeIncremental(
            fleet, destMarket, insuredValue, space, record.insurancePaid, "dispatch:${record.id}", record.unshieldedContract,
        )
        if (delta > 0L) record.insurancePaid += delta
    }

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
        private const val RETRIEVE_DISTANCE = 300f
        private const val TAKE_BACK_DISTANCE = 600f
        private const val SITE_OFFSET = 60f
        private const val EXPIRY_WARNING_DAYS = 30f
        private const val PRICE_TOLERANCE = 1f
        private const val ORDER_DAYS = 999f
        const val EXTERNAL_UNKNOWN_PREFIX = "external_unknown:"
        const val STORE_FREIGHT_DUE_PREFIX = "store_freight_due:"
        private val log = Global.getLogger(LootDispatchManager::class.java)

        internal enum class DropOutcome { DROPPED, EMPTY_TAKEN, FAILED }

        /**
         * Pure single-commit-point handoff helper (C02).
         * Verifies every line received its full requested quantity before invoking [commit].
         * Any short write or exception prior to [commit] reverses every previously added line in reverse
         * order; errors inside [onAfterCommit] never roll back committed cargo.
         */
        internal fun <L> executeSiteHandoff(
            lines: List<L>,
            addLine: (L) -> Float,
            removeAdded: (L, Float) -> Unit,
            commit: () -> Unit,
            onAfterCommit: () -> Unit,
            onRollbackError: (Throwable) -> Unit,
            onAfterCommitError: (Throwable) -> Unit,
            expectedQuantity: (L) -> Float = { (it as ManifestLine).quantity },
        ): Boolean {
            val added = ArrayList<Pair<L, Float>>()
            var committed = false
            try {
                for (line in lines) {
                    val wanted = expectedQuantity(line)
                    val delta = addLine(line)
                    if (delta > 0f) added += line to delta
                    if (delta + 1e-3f < wanted) {
                        throw IllegalStateException("Short write during site handoff: added $delta < wanted $wanted")
                    }
                }
                commit()
                committed = true
            } catch (e: RuntimeException) {
                if (!committed) {
                    for ((line, qty) in added.asReversed()) runCatching { removeAdded(line, qty) }
                    onRollbackError(e)
                    return false
                }
                onAfterCommitError(e)
                return true
            }
            try {
                onAfterCommit()
            } catch (e: RuntimeException) {
                onAfterCommitError(e)
            }
            return true
        }

        /**
         * Pure reverse-drop helper (C02): builds and binds [site] BEFORE removing cargo from the fleet.
         */
        internal fun <S, L> executeDropFrom(
            createSite: () -> S,
            removeSite: (S) -> Unit,
            takeFromFleet: () -> List<L>,
            restoreToFleet: (List<L>) -> Unit,
            onSiteBound: (S, List<L>) -> Unit,
        ): DropOutcome {
            val site = try {
                createSite()
            } catch (_: RuntimeException) {
                return DropOutcome.FAILED
            }
            val taken = try {
                takeFromFleet()
            } catch (_: RuntimeException) {
                removeSite(site)
                return DropOutcome.FAILED
            }
            if (taken.isEmpty()) {
                removeSite(site)
                return DropOutcome.EMPTY_TAKEN
            }
            return try {
                onSiteBound(site, taken)
                DropOutcome.DROPPED
            } catch (_: RuntimeException) {
                runCatching { restoreToFleet(taken) }
                removeSite(site)
                DropOutcome.FAILED
            }
        }

        /** Rolls back a spawned courier or replaced Nex task when launch fails after creation/assignment (C02). */
        internal fun rollbackLaunchedCarrier(
            spawnedCourier: Boolean,
            assignedTaskGroup: Boolean,
            retireListener: () -> Unit,
            releaseFlags: () -> Unit,
            despawnCourier: () -> Unit,
            restoreTaskGroup: () -> Unit,
        ) {
            retireListener()
            releaseFlags()
            if (spawnedCourier) despawnCourier()
            if (assignedTaskGroup) restoreTaskGroup()
        }

        /** Roll back the reservation only before the carrier owns the manifest. */
        internal inline fun withDirectPremium(
            premium: Long,
            withdraw: (Long) -> Boolean,
            refund: (Long) -> Unit,
            handoff: () -> Boolean,
        ): Boolean {
            if (!withdraw(premium)) return false
            var committed = false
            try {
                committed = handoff()
                return committed
            } finally {
                if (!committed) refund(premium)
            }
        }

        internal fun directPremium(
            fleet: CampaignFleetAPI,
            market: MarketAPI,
            items: Map<CargoKey, Float>,
            unshielded: Boolean = BalancePolicy.unshieldedFleets(),
        ): Long {
            if (unshielded || items.isEmpty()) return 0L
            val lines = items.map { (key, qty) -> ManifestLine(key.kind, key.id, key.data, qty) }
            val load = CargoRules.load(items)
            return FleetEscort.quoteIncremental(
                fleet, market.primaryEntity, FleetEscort.isDisrupted(market),
                FleetEscort.hasKnownHostileThreat(market, fleet.faction), FleetEscort.estimateManifestValue(lines),
                load.cargo + load.fuel + load.personnel, 0L, unshielded,
            )
        }

        internal fun canAcceptDirectHandover(
            activeDispatches: Int,
            maxActive: Int,
            nextToPlayer: Boolean,
            canAcceptDispatch: Boolean,
            isTrading: Boolean,
            useTradingGroups: Boolean,
            hasItems: Boolean,
        ): Boolean =
            hasItems &&
                activeDispatches < maxActive &&
                nextToPlayer &&
                canAcceptDispatch &&
                (!isTrading || useTradingGroups)

        internal fun canLoadWholeManifest(room: theinvisiblehand.core.dispatch.CargoRoom, load: theinvisiblehand.core.dispatch.CargoRoom): Boolean =
            room.holds(load)

        internal fun isWithinReach(
            playerLoc: Any?,
            targetLoc: Any?,
            playerAlive: Boolean,
            targetExpired: Boolean,
            distance: Float,
            maxDistance: Float,
        ): Boolean = playerLoc != null && targetLoc != null && playerLoc === targetLoc && playerAlive && !targetExpired && distance <= maxDistance

        /** The sector's manager, created on first use. */
        fun get(): LootDispatchManager {
            val data = Global.getSector().persistentData
            return data[PERSIST_KEY] as? LootDispatchManager ?: LootDispatchManager().also { data[PERSIST_KEY] = it }
        }

        /** Makes sure the manager runs; call once per game load. */
        fun install() {
            val sector = Global.getSector()
            val mgr = get()
            mgr.migrateLegacySites()
            if (!sector.hasScript(LootDispatchManager::class.java)) sector.addScript(mgr)
        }
    }
}
