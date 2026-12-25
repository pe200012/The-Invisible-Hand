package theinvisiblehand.procurement

import com.fs.starfarer.api.EveryFrameScript
import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.CampaignFleetAPI
import com.fs.starfarer.api.campaign.CampaignUIAPI.CoreUITradeMode
import com.fs.starfarer.api.campaign.CargoAPI
import com.fs.starfarer.api.campaign.FleetAssignment
import com.fs.starfarer.api.campaign.PlayerMarketTransaction
import com.fs.starfarer.api.campaign.PlayerMarketTransaction.ShipSaleInfo
import com.fs.starfarer.api.campaign.SectorEntityToken
import com.fs.starfarer.api.campaign.SubmarketPlugin
import com.fs.starfarer.api.campaign.econ.MarketAPI
import com.fs.starfarer.api.campaign.econ.SubmarketAPI
import com.fs.starfarer.api.fleet.FleetMemberAPI
import com.fs.starfarer.api.impl.campaign.DModManager
import com.fs.starfarer.api.impl.campaign.fleets.RouteLocationCalculator
import com.fs.starfarer.api.impl.campaign.ids.Commodities
import com.fs.starfarer.api.impl.campaign.intel.MessageIntel
import com.fs.starfarer.api.util.IntervalUtil
import com.fs.starfarer.api.util.Misc
import theinvisiblehand.autotrade.AutoTradeManager
import theinvisiblehand.config.ModSettings
import theinvisiblehand.core.combat.CombatIncidentLedger
import theinvisiblehand.core.combat.CombatLossReceipt
import theinvisiblehand.core.combat.CombatResolutionRules
import theinvisiblehand.core.dispatch.CargoKey
import theinvisiblehand.core.dispatch.CargoKind
import theinvisiblehand.core.dispatch.CargoRoom
import theinvisiblehand.core.logistics.CarrierIdentity
import theinvisiblehand.core.logistics.CommDelayRules
import theinvisiblehand.core.logistics.DutyMode
import theinvisiblehand.core.logistics.FuelRangeBlockReason
import theinvisiblehand.core.logistics.FuelRangeResult
import theinvisiblehand.core.logistics.HandoverRules
import theinvisiblehand.core.logistics.PendingIntentKind
import theinvisiblehand.core.logistics.TowDisposition
import theinvisiblehand.core.time.NEVER
import theinvisiblehand.core.procurement.ChannelSnapshot
import theinvisiblehand.core.procurement.Delivery
import theinvisiblehand.core.procurement.IntelSource
import theinvisiblehand.core.procurement.OrderLine
import theinvisiblehand.core.procurement.OrderStage
import theinvisiblehand.core.procurement.PlannedPurchase
import theinvisiblehand.core.procurement.PlannedRoute
import theinvisiblehand.core.procurement.PortIntelStore
import theinvisiblehand.core.procurement.ProcurementOrder
import theinvisiblehand.core.procurement.ProcurementWish
import theinvisiblehand.core.procurement.PurchasePlanner
import theinvisiblehand.core.procurement.RareQuote
import theinvisiblehand.core.procurement.Shortfall
import theinvisiblehand.core.procurement.Stop
import theinvisiblehand.core.procurement.TravelTimes
import theinvisiblehand.core.procurement.Want
import theinvisiblehand.core.procurement.WishQueryBudget
import theinvisiblehand.core.procurement.WishState
import theinvisiblehand.core.procurement.WishlistRules
import theinvisiblehand.core.trade.TravelScale
import theinvisiblehand.dispatch.DispatchPricing
import theinvisiblehand.game.BalancePolicy
import theinvisiblehand.game.CampaignClock
import theinvisiblehand.game.CargoRules
import theinvisiblehand.game.CombatReconciler
import theinvisiblehand.game.CommLinks
import theinvisiblehand.game.Economy
import theinvisiblehand.game.FleetDutyPolicy
import theinvisiblehand.game.FleetEscort
import theinvisiblehand.game.Fleets
import theinvisiblehand.game.Markets
import theinvisiblehand.game.NexBridge
import theinvisiblehand.game.PlayerTreasury
import theinvisiblehand.game.StarsectorTradeMarkets
import theinvisiblehand.game.TIHCombatListener
import theinvisiblehand.game.TradeBooks
import theinvisiblehand.game.TradeOrigin
import theinvisiblehand.game.TravelCache
import theinvisiblehand.game.TravelTime
import theinvisiblehand.logistics.Handover
import theinvisiblehand.logistics.Hauls
import theinvisiblehand.logistics.Logistics
import theinvisiblehand.core.transfer.TransferShipState
import theinvisiblehand.text.Text
import theinvisiblehand.transfer.TransferManager
import java.io.Serializable

/**
 * Runs procurement orders: a task group buys what the player picked across the sector and brings it to
 * a storage or to the player. One instance lives in the sector's persistent data and runs as a sector
 * script. Saved: never rename or move this class.
 */
class ProcurementManager private constructor() : EveryFrameScript, Serializable {

    private var orders: LinkedHashMap<String, ProcurementOrder> = LinkedHashMap()

    /** Rare-item channel snapshots captured from real visits, fleet docks, and wishlist polls. */
    private var portIntel: PortIntelStore = PortIntelStore()

    /** Finite-quantity procurement wishes managed under the player-wide [wishBudget]. */
    private var wishes: LinkedHashMap<String, ProcurementWish> = LinkedHashMap()

    /** Player-wide rotating query budget shared across all wishes, fleets and black-market toggles. */
    private var wishBudget: WishQueryBudget = WishQueryBudget()

    @Transient
    private var interval: IntervalUtil? = null

    /** Orders the player put together and left, per task group; gone with a reload. */
    @Transient
    private var drafts: HashMap<String, ProcurementDraft>? = null

    /**
     * Negative observations from arrived stops keyed by `orderId|marketId|submarketId|lineId` ->
     * `portIntel.version` observed right after the dock refresh (M20). Prevents immediate replanning loops
     * back to the same empty shelf even when no receipt was written.
     */
    @Transient
    private var failedOffers: HashMap<String, Int>? = null

    private fun failedOfferKey(orderId: String, marketId: String, submarketId: String, lineId: String): String =
        "$orderId|$marketId|$submarketId|$lineId"

    private fun recordFailedOffer(orderId: String, marketId: String, submarketId: String, lineId: String, observedVersion: Int) {
        val map = failedOffers ?: HashMap<String, Int>().also { failedOffers = it }
        map[failedOfferKey(orderId, marketId, submarketId, lineId)] = observedVersion
    }

    private fun isOfferExcluded(orderId: String?, marketId: String, submarketId: String, lineId: String): Boolean {
        if (orderId == null) return false
        val seenVer = failedOffers?.get(failedOfferKey(orderId, marketId, submarketId, lineId)) ?: return false
        return seenVer == portIntel.version
    }

    private fun clearOrderFailedOffers(orderId: String) {
        val map = failedOffers ?: return
        val prefix = "$orderId|"
        map.keys.removeAll { it.startsWith(prefix) }
    }

    internal fun draft(fleetId: String): ProcurementDraft? = drafts?.get(fleetId)

    internal fun keepDraft(fleetId: String, draft: ProcurementDraft?) {
        val all = drafts ?: HashMap<String, ProcurementDraft>().also { drafts = it }
        if (draft == null || draft.cart.isEmpty()) all.remove(fleetId) else all[fleetId] = draft
    }

    fun order(id: String?): ProcurementOrder? = id?.let { orders[it] }

    fun orderOf(fleetId: String): ProcurementOrder? = orders.values.firstOrNull { it.fleetId == fleetId }

    fun allOrders(): Collection<ProcurementOrder> = orders.values

    fun portIntel(): PortIntelStore = portIntel

    fun wishes(): List<ProcurementWish> = wishes.values.toList()

    fun activeWishes(): List<ProcurementWish> = wishes.values.filter { it.state == WishState.ACTIVE }

    fun wish(id: String?): ProcurementWish? = id?.let { wishes[it] }

    fun wishBudget(): WishQueryBudget = wishBudget

    /** Records rare-item snapshots for every currently accessible submarket on a real player dock visit (Q03). */
    fun recordPlayerVisit(market: MarketAPI, requirePhysicalDock: Boolean = true) {
        if (!BalancePolicy.rareIntelGating()) return
        if (requirePhysicalDock && !PortVisitListener.isPlayerPhysicallyAtMarket(market)) return
        if (!Markets.isTradeable(market, Global.getSector().playerFaction)) {
            portIntel.invalidateMarket(market.id)
            return
        }
        val now = CampaignClock.now()
        for (sub in market.submarketsCopy) {
            val snap = Stock.captureChannelSnapshot(market, sub, IntelSource.PLAYER_VISIT, now)
            if (snap != null) {
                portIntel.record(snap)
            } else {
                portIntel.invalidate(market.id, sub.specId)
            }
        }
    }

    /** Records a rare-item snapshot only for the specific submarket a player STG physically docked/traded at. */
    fun recordFleetDock(market: MarketAPI, sub: SubmarketAPI) {
        if (!BalancePolicy.rareIntelGating()) return
        val snap = Stock.captureChannelSnapshot(market, sub, IntelSource.FLEET_DOCK, CampaignClock.now())
        if (snap != null) {
            portIntel.record(snap)
        } else {
            portIntel.invalidate(market.id, sub.specId)
        }
    }

    /** Creates a finite-quantity procurement wish expiring after `procurement.wishExpiryDays`. Rejects bulk commodities (M22). */
    fun addWish(
        fleetId: String,
        kind: CargoKind?,
        specIdOrBaseHull: String,
        data: String?,
        displayName: String,
        maxDMods: Int,
        quantity: Int,
        maxAllInPrice: Float,
        allowBlackMarkets: Boolean,
        delivery: Delivery,
        storageMarketId: String?,
        minDMods: Int = 0,
    ): ProcurementWish? {
        if (!WishlistRules.isWishKindAllowed(kind)) return null
        val now = CampaignClock.now()
        val expiryDays = ModSettings.current.procurement.wishExpiryDays
        val expiresAt = now + (expiryDays.toDouble() * WishQueryBudget.MS_PER_DAY).toLong()
        val normalizedMin = if (kind == null) minDMods.coerceAtLeast(0) else 0
        val normalizedMax = if (kind == null && maxDMods >= 0) maxOf(maxDMods, normalizedMin) else maxDMods
        val wish = ProcurementWish(
            id = "tih_wish_${Misc.genUID()}",
            fleetId = fleetId,
            kind = kind,
            specIdOrBaseHull = specIdOrBaseHull,
            data = data,
            displayName = displayName,
            maxDMods = normalizedMax,
            quantity = quantity.coerceAtLeast(1),
            maxAllInPrice = maxAllInPrice.coerceAtLeast(0f),
            allowBlackMarkets = allowBlackMarkets,
            delivery = delivery,
            storageMarketId = storageMarketId,
            createdAt = now,
            expiresAt = expiresAt,
            minDMods = normalizedMin,
        )
        wishes[wish.id] = wish
        return wish
    }

    /**
     * Cancels an unfulfilled wish. Intentionally does NOT cancel any in-flight procurement order
     * that may already have purchased items for this wish.
     */
    fun cancelWish(wishId: String): Boolean = wishes[wishId]?.cancel() == true

    /** Unspent goods credits (plus pending handover fees) committed across all active procurement orders (M21). */
    fun hardCommitmentsCredits(): Float =
        orders.values.sumOf { it.unspentGoodsCommitment() }.toFloat()

    /**
     * Collects ship member IDs already locked by active procurement orders, active transfer orders,
     * or towed-ship custody (M21). Shared across manual orders, wishes, listed ships and replacements.
     */
    fun lockedShipMemberIds(excludeOrderId: String? = null): Set<String> {
        val locked = HashSet<String>()
        for (order in orders.values) {
            if (order.id == excludeOrderId) continue
            for (line in order.lines) if (line.isShip && line.open > 0) locked += line.itemId
            locked += order.towedShipIds
        }
        val towed = TowedShips.get()
        for (orderId in towed.heldOrderIds()) {
            if (orderId == excludeOrderId) continue
            for (member in towed.ships(orderId)) locked += member.id
        }
        val transfers = runCatching { TransferManager.get().allOrders() }.getOrNull().orEmpty()
        for (tOrder in transfers) {
            for (ship in tOrder.ships) {
                if (ship.state == TransferShipState.WAITING || ship.state == TransferShipState.TOWED) {
                    locked += ship.memberId
                }
            }
            locked += tOrder.towedShipIds
        }
        return locked
    }

    /**
     * Polls up to 5 eligible channels per `procurement.wishIntervalDays` using the global rotating
     * [wishBudget] cursor (Extended Mode only — M22). Selects channels BEFORE inspecting any shelves,
     * enforces unified spendable budget, storage access, hard price/d-mod caps, shared member locks,
     * and crops sub-order quantities strictly to the reserved amount (C03/M21).
     */
    fun pollWishesIfDue() {
        if (!BalancePolicy.rareIntelGating()) return
        val now = CampaignClock.now()
        for (w in wishes.values) w.markExpiredIfDue(now)
        val active = wishes.values.filter { it.state == WishState.ACTIVE && WishlistRules.isWishKindAllowed(it.kind) }
        if (active.isEmpty()) return
        val intervalDays = ModSettings.current.procurement.wishIntervalDays
        if (!wishBudget.isDue(now, intervalDays)) return
        val allowAnyBlack = active.any { it.allowBlackMarkets }
        val eligible = Stock.eligibleWishChannels(allowAnyBlack)
        val batch = wishBudget.selectNextBatch(eligible, now, intervalDays, WishQueryBudget.DEFAULT_BATCH_SIZE)
        if (batch.isEmpty()) return
        val freshQuotes = ArrayList<Pair<ChannelSnapshot, RareQuote>>()
        for ((marketId, submarketId) in batch) {
            val market = Markets.byId(marketId) ?: continue
            val sub = market.getSubmarket(submarketId) ?: continue
            Stock.refreshIfDue(sub)
            val snap = Stock.captureChannelSnapshot(market, sub, IntelSource.WISH_CONTACT, now)
            if (snap != null) {
                portIntel.record(snap)
                for (q in snap.quotes) freshQuotes += snap to q
            } else {
                portIntel.invalidate(marketId, submarketId)
            }
        }
        if (freshQuotes.isEmpty()) return
        val locked = lockedShipMemberIds().toMutableSet()
        for (wish in active) {
            val fleet = Fleets.byId(wish.fleetId) ?: continue
            if (!WishlistRules.canSpawnOrder(wish, now, Logistics.isFree(fleet))) continue
            if (wish.delivery == Delivery.STORAGE && Markets.byId(wish.storageMarketId)?.let { Misc.playerHasStorageAccess(it) } != true) {
                continue
            }
            val validPolled = freshQuotes.filter { (snap, _) ->
                val market = Markets.byId(snap.marketId) ?: return@filter false
                val sub = market.getSubmarket(snap.submarketId) ?: return@filter false
                Stock.validSnapshot(market, sub, portIntel) != null
            }
            val candidates = validPolled
                .filter { (_, q) -> !q.blackMarket || wish.allowBlackMarkets }
                .map { it.second }
            val hit = WishlistRules.pickBestMatch(wish, candidates, locked)
            if (hit == null) {
                for ((snap, q) in validPolled) {
                    val miss = wish.classifyNearMiss(q) ?: continue
                    wish.recordNearMiss(snap.marketId, q.marketName, miss.first, miss.second, now)
                }
                continue
            }
            if (hit.isShip && !WishlistRules.claimMemberId(hit.itemId, locked)) continue
            val targetQty = if (wish.isShip) 1 else minOf(wish.remaining, hit.quantity)
            if (targetQty <= 0) continue
            val probeLine = buildWishOrderLine(wish, hit, targetQty, freshQuotes.first { it.second === hit }.first.marketId)
            val route = plan(fleet, listOf(probeLine), wish.delivery, wish.storageMarketId, wish.allowBlackMarkets)
            if (route.isEmpty) {
                if (hit.isShip) locked.remove(hit.itemId)
                continue
            }
            val plannedQty = route.stops.flatMap { it.purchases }.sumOf { it.quantity }.coerceAtMost(targetQty)
            val reservedQty = minOf(plannedQty, wish.remaining)
            if (reservedQty <= 0) {
                if (hit.isShip) locked.remove(hit.itemId)
                continue
            }
            // Crop both the persisted OrderLine and PlannedRoute strictly to reservedQty so replans never overbuy (C03).
            val line = buildWishOrderLine(wish, hit, reservedQty, freshQuotes.first { it.second === hit }.first.marketId)
            val cappedStops = capRouteStops(route.stops, line.id, reservedQty)
            val cappedCost = cappedStops.flatMap { it.purchases }.sumOf { (it.unitPrice * it.quantity).toDouble() }.toFloat()
            val cappedRoute = PlannedRoute(cappedStops, emptyMap(), emptyMap(), cappedCost, route.days, route.ly, route.pricedOut)
            val fee = if (wish.delivery == Delivery.PLAYER) CommLinks.handoverQuote(fleet).fee else 0L
            val freeCash = AutoTradeManager.get().currentBudgetSnapshot().freeCash
            if (freeCash < cappedCost + fee.toFloat()) {
                if (hit.isShip) locked.remove(hit.itemId)
                continue
            }
            val order = place(
                fleet = fleet,
                lines = listOf(line),
                route = cappedRoute,
                delivery = wish.delivery,
                storageMarketId = wish.storageMarketId,
                allowBlackMarkets = wish.allowBlackMarkets,
                handoverFee = fee,
                wishId = wish.id,
                wishReservedQty = reservedQty,
            )
            if (order == null) {
                if (hit.isShip) locked.remove(hit.itemId)
                continue
            }
            wish.commit(reservedQty, order.id)
        }
    }

    private fun buildWishOrderLine(wish: ProcurementWish, hit: RareQuote, qty: Int, marketId: String): OrderLine =
        (if (wish.isShip) {
            OrderLine(hit.lineId, null, hit.itemId, hit.data, hit.name, 1, hit.unitPrice, marketId, hit.fuelPerLy)
        } else {
            OrderLine(hit.lineId, hit.kind, hit.itemId, hit.data, hit.name, qty, hit.unitPrice, null, 0f)
        }).apply {
            hardMaxUnitPrice = wish.maxAllInPrice
            maxBuyQty = qty
            if (wish.isShip) {
                minDMods = wish.minDMods
                if (wish.maxDMods >= 0) {
                    hasMaxDModsLimit = true
                    maxDMods = wish.maxDMods
                }
            }
        }

    private fun capRouteStops(stops: List<Stop>, lineId: String, cap: Int): List<Stop> {
        var remaining = cap
        val out = ArrayList<Stop>()
        for (stop in stops) {
            if (remaining <= 0) break
            val kept = ArrayList<PlannedPurchase>()
            for (p in stop.purchases) {
                if (p.lineId != lineId) {
                    kept += p
                    continue
                }
                if (remaining <= 0) continue
                val take = minOf(p.quantity, remaining)
                if (take > 0) {
                    kept += PlannedPurchase(p.lineId, p.submarketId, take, p.unitPrice, p.blackMarket, p.replacement)
                    remaining -= take
                }
            }
            if (kept.isNotEmpty()) out += Stop(stop.marketId, kept)
        }
        return out
    }

    /** Idempotently settles a finished wish sub-order using its persisted [ProcurementOrder.wishReservedQty] (C03). */
    internal fun settleWishForEndedOrder(order: ProcurementOrder, now: Long = CampaignClock.now()) {
        if (order.wishSettled) return
        val targets = if (order.wishId != null) {
            listOfNotNull(wishes[order.wishId])
        } else {
            wishes.values.filter { it.activeOrderId == order.id }
        }
        if (targets.isEmpty()) return
        val bought = order.lines.sumOf { it.bought }
        val reserved = if (order.wishReservedQty > 0) order.wishReservedQty else order.lines.sumOf { it.wanted }
        for (wish in targets) {
            wish.settleSubOrder(order.id, bought, reserved, now)
        }
        order.wishSettled = true
    }

    private fun dutyModeOf(order: ProcurementOrder): DutyMode =
        if (order.unshieldedContract && order.insurancePaid == 0L) DutyMode.UNSHIELDED else DutyMode.SHIELDED

    /** True while [fleetId] works on an order instead of auto-trading; a group still selling its trade cargo does not. */
    fun holds(fleetId: String, excludeOrderId: String? = null): Boolean =
        orders.values.any { it.fleetId == fleetId && it.id != excludeOrderId && it.stage != OrderStage.WAITING_FOR_GROUP }

    /** True while an order waits for auto-trading [fleetId] to sell its trade cargo. */
    fun waitsFor(fleetId: String): Boolean = orderOf(fleetId)?.stage == OrderStage.WAITING_FOR_GROUP

    /**
     * Plans what [fleet] would buy of [lines] and where, from where it is now, at today's prices (or
     * strictly valid snapshots in Extended Mode). Honors hard wish limits, shared ship locks and
     * negative observations recorded for [excludeOrderId] (M18/M20/M21).
     */
    fun plan(
        fleet: CampaignFleetAPI,
        lines: List<OrderLine>,
        delivery: Delivery,
        storageMarketId: String?,
        allowBlackMarkets: Boolean,
        excludeOrderId: String? = null,
    ): PlannedRoute {
        val extended = BalancePolicy.rareIntelGating()
        if (extended) Stock.pruneAllInvalidIntel(portIntel)
        val tolerance = ModSettings.current.procurement.priceTolerance
        val open = lines.filter { it.open > 0 }
        val quoted = open.associateBy { it.id }
        val room = Logistics.roomFor(fleet)
        val locked = lockedShipMemberIds(excludeOrderId = excludeOrderId)
        val allOffers = Stock.offers(
            lines = open,
            room = room,
            allowBlackMarkets = allowBlackMarkets,
            extendedMode = extended,
            portIntel = if (extended) portIntel else null,
            lockedMemberIds = locked,
        ).filterNot { isOfferExcluded(excludeOrderId, it.marketId, it.submarketId, it.lineId) }
        val (offers, dearer) = allOffers.partition { offer ->
            val line = quoted.getValue(offer.lineId)
            offer.unitPrice <= line.effectiveUnitPriceLimit(tolerance) + PRICE_EPSILON
        }
        // A ship still listed is bought where it is (checked strictly via snapshot in Extended Mode — M18).
        val wants = open.sortedBy { !it.isShip }.map { line ->
            val hasListed = line.isShip && if (extended) {
                Stock.hasListedShipInSnapshot(line, allowBlackMarkets, portIntel, locked)
            } else {
                line.itemId !in locked && Stock.listedShip(line, allowBlackMarkets, extendedMode = false, portIntel = null, dockedAtMarketId = line.marketId) != null
            }
            val market = if (hasListed) line.marketId else null
            Want(line.id, line.open, unitRoom(line), market)
        }
        val end = if (delivery == Delivery.STORAGE) storageMarketId else PLAYER_END
        val route = planner(fleet).plan(wants, offers, room, end)
        return route.withPricedOut(dearer.map { it.lineId }.toSet())
    }

    /**
     * Evaluates Extended Mode remote-handover fuel range segment-by-segment for a procurement order:
     * first stop that loads fuel -> remaining stops -> [rendezvousEntity] -> nearest legal supply port (M16).
     */
    fun evaluateFuelRange(
        fleet: CampaignFleetAPI,
        lines: List<OrderLine>,
        route: PlannedRoute?,
        rendezvousEntity: SectorEntityToken? = Global.getSector().playerFleet,
        alreadyLoadedFuel: Float = 0f,
        existingOtherCustomerFuel: Float = 0f,
    ): Pair<FuelRangeResult, MarketAPI?> {
        val openFuelLineIds = lines
            .filter { it.kind == CargoKind.COMMODITY && it.itemId == Commodities.FUEL && it.open > 0 }
            .map { it.id }
            .toSet()
        val plannedFuel = if (route != null && openFuelLineIds.isNotEmpty()) {
            route.stops.flatMap { it.purchases }
                .filter { it.lineId in openFuelLineIds }
                .sumOf { it.quantity.toDouble() }
                .toFloat()
        } else {
            lines.filter { it.kind == CargoKind.COMMODITY && it.itemId == Commodities.FUEL && it.open > 0 }
                .sumOf { it.open.toDouble() }
                .toFloat()
        }
        val requestedFuel = plannedFuel + maxOf(0f, alreadyLoadedFuel)
        val towed = lines.filter { it.isShip }.sumOf { it.fuelPerLy.toDouble() }.toFloat()
        val loadedLegs = ArrayList<SectorEntityToken>()
        if (route != null && route.stops.isNotEmpty() && openFuelLineIds.isNotEmpty()) {
            val firstFuelStopIdx = route.stops.indexOfFirst { stop ->
                stop.purchases.any { it.lineId in openFuelLineIds }
            }
            if (firstFuelStopIdx >= 0) {
                for (stop in route.stops.drop(firstFuelStopIdx)) {
                    Markets.byId(stop.marketId)?.primaryEntity?.let { loadedLegs += it }
                }
            }
        }
        if (loadedLegs.isEmpty()) loadedLegs += fleet
        return CommLinks.evaluateRouteFuel(
            fleet = fleet,
            loadedLegEntities = loadedLegs,
            rendezvousEntity = rendezvousEntity,
            requestedFuel = requestedFuel,
            towedFuelPerLy = towed,
            existingFuelLoad = existingOtherCustomerFuel,
        )
    }

    /**
     * Places an order for [fleet]. [lines] carry the prices per unit the player confirmed; what [route] could
     * not plan is dropped at once. A group selling trade cargo first finishes that sale.
     * When outside comm relay range and not local, queues [PendingIntentKind.START_ORDER] without charging
     * the handover fee or locking the carrier until delivery (M13).
     */
    fun place(
        fleet: CampaignFleetAPI,
        lines: List<OrderLine>,
        route: PlannedRoute,
        delivery: Delivery,
        storageMarketId: String?,
        allowBlackMarkets: Boolean,
        handoverFee: Long = -1L,
        queueIfOffline: Boolean = true,
        wishId: String? = null,
        wishReservedQty: Int = 0,
    ): ProcurementOrder? {
        if (delivery == Delivery.STORAGE && Markets.byId(storageMarketId)?.let { Misc.playerHasStorageAccess(it) } != true) {
            return null
        }
        // Reject conflicting ship reservations across procurement, tow custody and transfers (M21).
        val locked = lockedShipMemberIds()
        if (lines.any { it.isShip && it.itemId in locked }) return null
        val (sysId, hx, hy) = if (delivery == Delivery.PLAYER) CommLinks.playerRendezvous() else Triple(null, 0f, 0f)
        val rendezvousEntity = if (delivery == Delivery.PLAYER) CommLinks.rendezvousTarget(sysId, hx, hy) else null
        if (delivery == Delivery.PLAYER) {
            val (fuelCheck, _) = evaluateFuelRange(fleet, lines, route, rendezvousEntity)
            if (!fuelCheck.safe) return null
        }
        val feeToCharge = if (delivery == Delivery.PLAYER) {
            if (handoverFee >= 0L) handoverFee else CommLinks.handoverQuote(fleet).fee
        } else {
            0L
        }
        // Validate against the unified spendable pool (deducting debt, reserve floor, legacy owed and hard commitments) (M21).
        val freeCash = AutoTradeManager.get().currentBudgetSnapshot().freeCash
        if (freeCash < route.goodsCost + feeToCharge.toFloat()) return null
        val offlineRemote = queueIfOffline && !CommLinks.isInstant(fleet)
        val deferredByCombat = CombatReconciler.get().isFrozen(fleet.id) || !FleetDutyPolicy.canModifyAssignments(fleet)
        val waitForTrade = Logistics.sellingTradeCargo(fleet)
        val deferFee = offlineRemote || deferredByCombat
        // Defer withdrawal and Nex task replacement while offline remote, fleeing, in battle, or frozen (M07/M13).
        if (!deferFee && feeToCharge > 0L && !PlayerTreasury.withdrawCredits(feeToCharge)) return null
        val order = ProcurementOrder("tih_procurement_${Misc.genUID()}", fleet.id, CampaignClock.now(), lines, allowBlackMarkets)
        order.wishId = wishId
        order.wishReservedQty = wishReservedQty
        order.delivery = delivery
        order.storageMarketId = storageMarketId
        if (delivery == Delivery.PLAYER) {
            if (deferFee) {
                order.handoverFeePaid = 0L
                order.pendingHandoverFee = feeToCharge
            } else {
                order.handoverFeePaid = feeToCharge
                order.pendingHandoverFee = 0L
            }
            order.rendezvousSystemId = sysId
            order.rendezvousHyperX = hx
            order.rendezvousHyperY = hy
            order.hasRendezvous = true
        }
        orders[order.id] = order
        ProcurementIntel.add(order.id)
        if (offlineRemote) {
            order.stage = OrderStage.WAITING_FOR_GROUP
            val (ver, intent) = CommLinks.buildIntent(
                currentVersion = order.intentVersion,
                kind = PendingIntentKind.START_ORDER,
                delayTarget = fleet,
                targetMarketId = storageMarketId,
                priceLimit = if (delivery == Delivery.PLAYER) feeToCharge.toFloat() else null,
                expectedTripCost = route.goodsCost,
            )
            order.intentVersion = ver
            order.pendingIntent = intent
            notify(order, "proc.notify.queuedTitle") {
                Text.line(this, "proc.notify.queued", listOf(fleet.name to hl(), Text.days(CommLinks.delayDays(fleet)) to hl()))
            }
        } else if (waitForTrade || deferredByCombat) {
            // Planned again, with the room and balance it really has, once the group can safely take orders.
            order.stage = OrderStage.WAITING_FOR_GROUP
        } else {
            dropUnplanned(order, route)
            start(order, fleet, route)
        }
        return order
    }

    /**
     * Stops buying. Whatever was bought is still delivered; with nothing bought the order ends and the group
     * goes back to what it did before.
     */
    sealed interface CommandResult {
        data object Applied : CommandResult
        data class Queued(val delayDays: Float) : CommandResult
        data object Failed : CommandResult
    }

    fun cancel(orderId: String) {
        val order = orders[orderId] ?: return
        if (CombatReconciler.get().isFrozen(order.fleetId)) return
        val fleet = Fleets.byId(order.fleetId)
        if (order.stage != OrderStage.WAITING_FOR_GROUP && fleet != null && !FleetDutyPolicy.canModifyAssignments(fleet)) return
        order.intentVersion = CommDelayRules.revokeVersion(order.intentVersion)
        order.pendingIntent = null
        order.closeAll(Shortfall.CANCELLED)
        when {
            order.stage == OrderStage.WAITING_FOR_GROUP -> {
                order.pendingHandoverFee = 0L
                end(order, END_CANCELLED)
            }
            !order.hasGoodsAboard() -> {
                fleet?.let { release(order, it) }
                end(order, END_CANCELLED)
            }
            order.stage == OrderStage.RETURNING -> {
                notify(order, "proc.notify.cancelAlreadyReturningTitle") {
                    Text.line(this, "proc.notify.cancelAlreadyReturning", listOf((Markets.byId(order.storageMarketId)?.name ?: "?") to hl()))
                }
            }
            order.stage == OrderStage.BUYING || order.stage == OrderStage.DELIVERING || order.stage == OrderStage.WITH_PLAYER -> {
                val returnStorage = Markets.byId(order.storageMarketId)?.takeIf { Misc.playerHasStorageAccess(it) }
                    ?: fleet?.let { DispatchPricing.nearestStorage(it) }
                if (returnStorage != null && Hauls.canFly(fleet)) {
                    order.delivery = Delivery.STORAGE
                    order.storageMarketId = returnStorage.id
                    order.stage = OrderStage.RETURNING
                    notify(order, "proc.notify.cancelReturningTitle") {
                        Text.line(this, "proc.notify.cancelReturning", listOf(returnStorage.name to hl()))
                    }
                } else {
                    val safePort = fleet?.let { Markets.nearest(it) }
                    order.pausedReason = PAUSE_NO_STORAGE
                    order.retreatMarketId = safePort?.id
                    notify(order, "proc.notify.handoverExpiredTitle") {
                        Text.line(this, "proc.notify.handoverExpiredNoStorage", listOf((fleet?.name ?: "?") to hl(), (safePort?.name ?: "?") to hl()))
                    }
                }
            }
        }
    }

    /** Cancels immediately when online/local or still waiting for the group; otherwise queues the latest intent. */
    fun cancelOrQueue(orderId: String): CommandResult {
        val order = orders[orderId] ?: return CommandResult.Failed
        if (CombatReconciler.get().isFrozen(order.fleetId)) return CommandResult.Failed
        val fleet = Fleets.byId(order.fleetId)
        if (order.stage == OrderStage.WAITING_FOR_GROUP || CommLinks.isInstant(fleet)) {
            cancel(orderId)
            return CommandResult.Applied
        }
        val delay = CommLinks.delayDays(fleet)
        val (ver, intent) = CommLinks.buildIntent(order.intentVersion, PendingIntentKind.ORDER_CANCEL, fleet)
        order.intentVersion = ver
        order.pendingIntent = intent
        return CommandResult.Queued(delay)
    }

    /**
     * The player stopped auto-trading [fleet] while an order waited for it: the order sets off now.
     * Returns false when no order waited.
     */
    fun takeOverWaiting(fleet: CampaignFleetAPI): Boolean {
        val order = orderOf(fleet.id)?.takeIf { it.stage == OrderStage.WAITING_FOR_GROUP } ?: return false
        order.intentVersion = CommDelayRules.revokeVersion(order.intentVersion)
        order.pendingIntent = null
        start(order, fleet, null)
        return true
    }

    /** Quotes the fee delta and fuel-range feasibility of moving [orderId]'s rendezvous to the player's current location (M15). */
    data class RendezvousQuote(
        val systemId: String?,
        val hyperX: Float,
        val hyperY: Float,
        val newFee: Long,
        val deltaFee: Long,
        val fuelResult: FuelRangeResult,
        val nearestSupply: MarketAPI?,
    )

    fun quoteRendezvousChange(orderId: String): RendezvousQuote? {
        val order = orders[orderId] ?: return null
        if (order.delivery != Delivery.PLAYER) return null
        val fleet = Fleets.byId(order.fleetId) ?: return null
        val (sysId, hx, hy) = CommLinks.playerRendezvous()
        val newFee = CommLinks.handoverQuoteToRendezvous(fleet, sysId, hx, hy).fee
        val delta = HandoverRules.handoverFeeDelta(order.handoverFeePaid, newFee)
        val target = CommLinks.rendezvousTarget(sysId, hx, hy)
        val loadedFuel = order.manifest
            .filter { it.kind == CargoKind.COMMODITY && it.id == Commodities.FUEL }
            .sumOf { it.quantity.toDouble() }
            .toFloat()
        val remainingRoute = if (order.stops.isNotEmpty()) PlannedRoute(order.stops, emptyMap(), emptyMap(), 0f, 0f, 0f) else null
        val (fuelRes, supply) = evaluateFuelRange(fleet, order.lines, remainingRoute, target, alreadyLoadedFuel = loadedFuel)
        return RendezvousQuote(sysId, hx, hy, newFee, delta, fuelRes, supply)
    }

    /**
     * Explicitly moves [orderId]'s confirmed rendezvous to `(systemId, hyperX, hyperY)`, charging the
     * positive fee delta and checking Extended fuel range while preserving the original pursuit deadline (M15).
     */
    fun changeRendezvous(orderId: String, systemId: String?, hyperX: Float, hyperY: Float): Boolean {
        val order = orders[orderId] ?: return false
        if (order.delivery != Delivery.PLAYER) return false
        if (CombatReconciler.get().isFrozen(order.fleetId)) return false
        val fleet = Fleets.byId(order.fleetId) ?: return false
        if (order.stage != OrderStage.WAITING_FOR_GROUP && !FleetDutyPolicy.canModifyAssignments(fleet)) return false
        val newFee = CommLinks.handoverQuoteToRendezvous(fleet, systemId, hyperX, hyperY).fee
        val delta = HandoverRules.handoverFeeDelta(order.handoverFeePaid, newFee)
        val target = CommLinks.rendezvousTarget(systemId, hyperX, hyperY)
        val loadedFuel = order.manifest
            .filter { it.kind == CargoKind.COMMODITY && it.id == Commodities.FUEL }
            .sumOf { it.quantity.toDouble() }
            .toFloat()
        val remainingRoute = if (order.stops.isNotEmpty()) PlannedRoute(order.stops, emptyMap(), emptyMap(), 0f, 0f, 0f) else null
        val (fuelRes, supply) = evaluateFuelRange(fleet, order.lines, remainingRoute, target, alreadyLoadedFuel = loadedFuel)
        if (!fuelRes.safe) {
            notifyFuelBlocked(order, fuelRes, supply)
            return false
        }
        if (order.stage != OrderStage.WAITING_FOR_GROUP || order.pendingIntent?.kind != PendingIntentKind.START_ORDER) {
            if (delta > 0L && !PlayerTreasury.withdrawCredits(delta)) {
                notify(order, "handover.notify.rendezvousFailedTitle") {
                    Text.line(this, "handover.problem.cannotAffordFee", listOf(Text.credits(delta.toFloat()) to hl()))
                }
                return false
            }
            order.handoverFeePaid += delta
        } else {
            order.pendingHandoverFee = maxOf(order.pendingHandoverFee, newFee)
        }
        order.rendezvousSystemId = systemId
        order.rendezvousHyperX = hyperX
        order.rendezvousHyperY = hyperY
        order.hasRendezvous = true
        // Supersede any older queued intent, but strictly keep the original pursuitDeadlineAt (M14/M15).
        order.intentVersion = CommDelayRules.revokeVersion(order.intentVersion)
        order.pendingIntent = null
        notify(order, "handover.notify.rendezvousChangedTitle") {
            val where = if (!systemId.isNullOrEmpty()) Global.getSector().getStarSystem(systemId)?.name ?: systemId else Text.get("handover.rendezvous.hyperspace")
            Text.line(this, "handover.notify.rendezvousChanged", listOf(where to hl(), Text.credits(delta.toFloat()) to hl()))
        }
        return true
    }

    fun changeRendezvousOrQueue(orderId: String): CommandResult {
        val order = orders[orderId] ?: return CommandResult.Failed
        if (order.delivery != Delivery.PLAYER) return CommandResult.Failed
        if (CombatReconciler.get().isFrozen(order.fleetId)) return CommandResult.Failed
        val fleet = Fleets.byId(order.fleetId) ?: return CommandResult.Failed
        val (sysId, hx, hy) = CommLinks.playerRendezvous()
        if (CommLinks.isInstant(fleet)) {
            return if (changeRendezvous(orderId, sysId, hx, hy)) CommandResult.Applied else CommandResult.Failed
        }
        val estNewFee = CommLinks.handoverQuoteToRendezvous(fleet, sysId, hx, hy).fee
        val estDelta = HandoverRules.handoverFeeDelta(order.handoverFeePaid, estNewFee)
        val delay = CommLinks.delayDays(fleet)
        val (ver, intent) = CommLinks.buildIntent(
            currentVersion = order.intentVersion,
            kind = PendingIntentKind.ORDER_CHANGE_RENDEZVOUS,
            delayTarget = fleet,
            targetMarketId = sysId,
            priceLimit = estDelta.toFloat(),
            targetHyperX = hx,
            targetHyperY = hy,
        )
        order.intentVersion = ver
        order.pendingIntent = intent
        return CommandResult.Queued(delay)
    }

    private fun notifyFuelBlocked(order: ProcurementOrder, result: FuelRangeResult, nearestSupply: MarketAPI?) {
        val portName = nearestSupply?.name ?: Text.get("handover.fuel.nearestStorageFallback")
        notify(order, "handover.notify.fuelBlockedTitle") {
            if (result.reason == FuelRangeBlockReason.NO_RELIABLE_SUPPLY) {
                Text.line(this, "handover.fuel.noReliableSupply", listOf(portName to hl()))
            } else {
                Text.line(this, "handover.fuel.exceedsRange", listOf(Math.round(result.maxDeliverableFuel) to hl(), portName to hl()))
            }
        }
    }

    /** Sends what is still aboard to the storage at [market] instead of the player. */
    fun deliverToStorage(orderId: String, market: MarketAPI) {
        val order = orders[orderId] ?: return
        if (CombatReconciler.get().isFrozen(order.fleetId)) return
        order.intentVersion = CommDelayRules.revokeVersion(order.intentVersion)
        order.pendingIntent = null
        order.delivery = Delivery.STORAGE
        order.storageMarketId = market.id
        if (order.stage == OrderStage.WITH_PLAYER) order.stage = OrderStage.DELIVERING
        Fleets.byId(order.fleetId)?.let { if (order.hasGoodsAboard()) chargeOrderInsurance(order, it) }
    }

    /** Redirects to storage immediately when online/local, otherwise queues the latest intent. */
    fun deliverToStorageOrQueue(orderId: String, market: MarketAPI): CommandResult {
        val order = orders[orderId] ?: return CommandResult.Failed
        if (CombatReconciler.get().isFrozen(order.fleetId)) return CommandResult.Failed
        val fleet = Fleets.byId(order.fleetId)
        if (order.stage == OrderStage.WAITING_FOR_GROUP || CommLinks.isInstant(fleet)) {
            deliverToStorage(orderId, market)
            return CommandResult.Applied
        }
        val delay = CommLinks.delayDays(fleet)
        val (ver, intent) = CommLinks.buildIntent(order.intentVersion, PendingIntentKind.ORDER_REDIRECT_STORAGE, fleet, targetMarketId = market.id)
        order.intentVersion = ver
        order.pendingIntent = intent
        return CommandResult.Queued(delay)
    }

    /** The handover of [orderId]'s purchases, for the dialog the group's comm link opens. */
    fun handover(orderId: String): Handover = object : Handover {
        override val introKey = "proc.handover.intro"
        override val arrivalKey = "proc.handover.arrival"

        override fun haul() = orders[orderId]?.takeIf {
            (it.stage == OrderStage.WITH_PLAYER || it.pausedReason == PAUSE_NO_STORAGE) &&
                Hauls.nextToPlayer(Fleets.byId(it.fleetId))
        }

        override fun fleet() = orders[orderId]?.let { Fleets.byId(it.fleetId) }

        override fun takeGoods(items: Map<CargoKey, Float>): Int {
            val order = haul() as? ProcurementOrder ?: return 0
            if (CombatReconciler.get().isFrozen(order.fleetId)) return 0
            val fleet = fleet() ?: return 0
            val units = Hauls.handOverGoods(order, fleet, items)
            finishIfEmpty(order, fleet)
            return units
        }

        override fun takeShips(members: List<FleetMemberAPI>): Int {
            val order = haul() as? ProcurementOrder ?: return 0
            if (CombatReconciler.get().isFrozen(order.fleetId)) return 0
            val fleet = fleet() ?: return 0
            val joined = Hauls.handOverShips(order, members, readyShips = true)
            finishIfEmpty(order, fleet)
            return joined
        }

        override fun sendRestToStorage(market: MarketAPI) = deliverToStorage(orderId, market)
    }

    /** Lets a group with nothing left aboard go. */
    fun dismiss(orderId: String) {
        val order = orders[orderId]?.takeIf { !it.hasGoodsAboard() } ?: return
        if (CombatReconciler.get().isFrozen(order.fleetId)) return
        val fleet = Fleets.byId(order.fleetId)
        if (fleet != null && !FleetDutyPolicy.canModifyAssignments(fleet)) return
        fleet?.let { release(order, it) }
        end(order, END_DELIVERED)
    }

    // --- the order's run -----------------------------------------------------------------------

    override fun advance(amount: Float) {
        CombatReconciler.get().reconcileIfDirty()
        if (Economy.busy()) return
        val tick = interval ?: IntervalUtil(TICK_MIN_DAYS, TICK_MAX_DAYS).also { interval = it }
        tick.advance(Misc.getDays(amount))
        if (!tick.intervalElapsed()) return
        runCatching { pollWishesIfDue() }.onFailure { log.error("Wishlist poll failed", it) }
        for (order in orders.values.toList()) {
            try {
                step(order)
            } catch (e: RuntimeException) {
                log.error("Procurement order ${order.id} failed in ${order.stage}", e)
                recover(order)
            }
        }
    }

    override fun isDone(): Boolean = false

    override fun runWhilePaused(): Boolean = false

    private fun processPendingIntent(order: ProcurementOrder) {
        val intent = order.pendingIntent ?: return
        if (!CommLinks.shouldDeliver(intent)) return
        if (!CommDelayRules.isFresh(intent, order.intentVersion)) {
            order.pendingIntent = null
            return
        }
        // Keep queued intent until combat/fleeing/freeze clears (M07/M14).
        if (CombatReconciler.get().isFrozen(order.fleetId)) return
        val fleet = Fleets.byId(order.fleetId)
        if (fleet != null && !FleetDutyPolicy.canModifyAssignments(fleet)) return
        when (intent.kind) {
            PendingIntentKind.START_ORDER -> executeQueuedStart(order, intent, fleet)
            PendingIntentKind.ORDER_CANCEL -> {
                order.pendingIntent = null
                cancel(order.id)
            }
            PendingIntentKind.ORDER_REDIRECT_STORAGE -> {
                val market = Markets.byId(intent.targetMarketId)?.takeIf { Misc.playerHasStorageAccess(it) }
                order.pendingIntent = null
                if (market == null) {
                    notify(order, "dispatch.notify.intentFailedTitle") {
                        Text.line(this, "dispatch.notify.intentTargetInvalid", listOf((intent.targetMarketId ?: "?") to hl()))
                    }
                    return
                }
                deliverToStorage(order.id, market)
            }
            PendingIntentKind.ORDER_CHANGE_RENDEZVOUS -> {
                if (fleet == null) {
                    order.pendingIntent = null
                    return
                }
                val newFee = CommLinks.handoverQuoteToRendezvous(fleet, intent.targetMarketId, intent.targetHyperX, intent.targetHyperY).fee
                val delta = HandoverRules.handoverFeeDelta(order.handoverFeePaid, newFee)
                order.pendingIntent = null
                if (intent.exceedsPriceLimit(delta.toFloat(), PRICE_EPSILON)) {
                    notify(order, "dispatch.notify.intentFailedTitle") {
                        Text.line(this, "dispatch.notify.intentPriceExceeded", listOf(fleet.name to hl(), Text.credits(delta.toFloat()) to hl()))
                    }
                    return
                }
                changeRendezvous(order.id, intent.targetMarketId, intent.targetHyperX, intent.targetHyperY)
            }
            else -> order.pendingIntent = null
        }
    }

    /** Re-validates carrier, storage access, handover fee cap, fuel range and stock when a queued START_ORDER arrives (M13). */
    private fun executeQueuedStart(order: ProcurementOrder, intent: theinvisiblehand.core.logistics.PendingOrderIntent, fleet: CampaignFleetAPI?) {
        if (fleet == null || NexBridge.intel(fleet) == null) {
            order.pendingIntent = null
            order.pendingHandoverFee = 0L
            order.closeAll(Shortfall.CANCELLED)
            notify(order, "proc.notify.reassignedTitle") { Text.line(this, "proc.notify.droppedWaiting", listOf((fleet?.name ?: "?") to hl())) }
            end(order, END_DROPPED)
            return
        }
        // Keep waiting on temporary trade cargo without discarding the pending fee cap.
        if (Logistics.sellingTradeCargo(fleet)) return
        if (!AutoTradeManager.get().isTrading(fleet.id) && !NexBridge.mayInterrupt(fleet)) {
            order.pendingIntent = null
            order.pendingHandoverFee = 0L
            order.closeAll(Shortfall.CANCELLED)
            notify(order, "proc.notify.reassignedTitle") { Text.line(this, "proc.notify.droppedWaiting", listOf(fleet.name to hl())) }
            end(order, END_DROPPED)
            return
        }
        if (order.delivery == Delivery.STORAGE && Markets.byId(order.storageMarketId)?.let { Misc.playerHasStorageAccess(it) } != true) {
            order.pendingIntent = null
            order.pendingHandoverFee = 0L
            order.closeAll(Shortfall.NOT_ALLOWED)
            notify(order, "dispatch.notify.intentFailedTitle") {
                Text.line(this, "dispatch.notify.intentTargetInvalid", listOf((Markets.byId(order.storageMarketId)?.name ?: order.storageMarketId ?: "?") to hl()))
            }
            end(order, END_CANCELLED)
            return
        }
        val actualFee = if (order.delivery == Delivery.PLAYER) {
            CommLinks.handoverQuoteToRendezvous(fleet, order.rendezvousSystemId, order.rendezvousHyperX, order.rendezvousHyperY).fee
        } else {
            0L
        }
        if (order.delivery == Delivery.PLAYER && intent.exceedsPriceLimit(actualFee.toFloat(), PRICE_EPSILON)) {
            order.pendingIntent = null
            order.pendingHandoverFee = 0L
            order.closeAll(Shortfall.TOO_EXPENSIVE)
            notify(order, "dispatch.notify.intentFailedTitle") {
                Text.line(this, "dispatch.notify.intentPriceExceeded", listOf(fleet.name to hl(), Text.credits(actualFee.toFloat()) to hl()))
            }
            end(order, END_CANCELLED)
            return
        }
        val lockedByOthers = lockedShipMemberIds(excludeOrderId = order.id)
        if (order.lines.any { it.isShip && it.open > 0 && it.itemId in lockedByOthers }) {
            order.pendingIntent = null
            order.pendingHandoverFee = 0L
            order.closeAll(Shortfall.SOLD_OUT)
            notify(order, "proc.notify.nothingTitle") { Text.line(this, "proc.notify.nothing", listOf(fleet.name to hl())) }
            end(order, END_NOTHING)
            return
        }
        val route = plan(fleet, order.lines, order.delivery, order.storageMarketId, order.allowBlackMarkets, excludeOrderId = order.id)
        if (route.isEmpty) {
            order.pendingIntent = null
            order.pendingHandoverFee = 0L
            dropUnplanned(order, route)
            notify(order, "proc.notify.nothingTitle") { Text.line(this, "proc.notify.nothing", listOf(fleet.name to hl())) }
            end(order, END_NOTHING)
            return
        }
        if (order.delivery == Delivery.PLAYER) {
            val rendezvous = CommLinks.rendezvousTarget(order.rendezvousSystemId, order.rendezvousHyperX, order.rendezvousHyperY)
            val (fuelRes, supply) = evaluateFuelRange(fleet, order.lines, route, rendezvous)
            if (!fuelRes.safe) {
                order.pendingIntent = null
                order.pendingHandoverFee = 0L
                order.closeAll(Shortfall.NO_ROOM)
                notifyFuelBlocked(order, fuelRes, supply)
                end(order, END_CANCELLED)
                return
            }
        }
        val availableWithoutSelf = AutoTradeManager.get().currentBudgetSnapshot().freeCash + order.unspentGoodsCommitment().toFloat()
        if ((actualFee > 0L && PlayerTreasury.creditsLong() < actualFee) || availableWithoutSelf < route.goodsCost + actualFee.toFloat()) {
            order.pendingIntent = null
            order.pendingHandoverFee = 0L
            order.closeAll(Shortfall.UNAFFORDABLE)
            notify(order, "dispatch.notify.intentFailedTitle") {
                Text.line(this, "dispatch.notify.intentCannotAfford", listOf(Text.credits(maxOf(actualFee.toFloat(), route.goodsCost + actualFee.toFloat())) to hl()))
            }
            end(order, END_CANCELLED)
            return
        }
        // All checks passed: consume intent, lock fee and start.
        order.pendingIntent = null
        order.pendingHandoverFee = actualFee
        dropUnplanned(order, route)
        start(order, fleet, route)
    }

    private fun step(order: ProcurementOrder) {
        if (order.pausedReason != null) return
        processPendingIntent(order)
        if (!orders.containsKey(order.id)) return
        // Never start an order whose queued START_ORDER intent has not yet been delivered/validated (M13).
        if (order.stage == OrderStage.WAITING_FOR_GROUP && order.pendingIntent?.kind == PendingIntentKind.START_ORDER) return
        val fleet = Fleets.byId(order.fleetId) ?: run {
            CombatReconciler.get().handleMissingFleet(order.fleetId, order.carrierEpoch?.substringBefore('|'), order.carrierEpoch)
            return
        }
        if (CombatReconciler.get().isFrozen(fleet.id)) return
        if (order.stage == OrderStage.WAITING_FOR_GROUP) {
            when {
                Logistics.sellingTradeCargo(fleet) -> Unit
                !FleetDutyPolicy.canModifyAssignments(fleet) -> return
                !AutoTradeManager.get().isTrading(fleet.id) && NexBridge.mayInterrupt(fleet) && order.assignmentEpoch == 0 ->
                    start(order, fleet, null)
                // The player stopped auto-trading or gave the group other orders while it was still selling.
                !AutoTradeManager.get().isTrading(fleet.id) || !NexBridge.holdsAutoTradeTask(fleet) -> {
                    order.pendingHandoverFee = 0L
                    notify(order, "proc.notify.reassignedTitle") { Text.line(this, "proc.notify.droppedWaiting", listOf(fleet.name to hl())) }
                    end(order, END_DROPPED)
                }
                else -> start(order, fleet, null)
            }
            return
        }
        if (!FleetDutyPolicy.canModifyAssignments(fleet)) return
        if (!CarrierIdentity.matchesFleet(order.carrierEpoch, fleet.id) ||
            !NexBridge.holdsProcurementTask(fleet, order.id, order.assignmentEpoch.takeIf { it > 0 })
        ) {
            return reassigned(order, fleet)
        }
        FleetDutyPolicy.reconcile(fleet, dutyModeOf(order), holdsOurTask = true)
        trackTow(order, fleet)
        when (order.stage) {
            OrderStage.WAITING_FOR_GROUP -> Unit
            OrderStage.BUYING -> buying(order, fleet)
            OrderStage.DELIVERING -> delivering(order, fleet)
            OrderStage.WITH_PLAYER -> withPlayer(order, fleet)
            OrderStage.RETURNING -> returning(order, fleet)
        }
        if (orders.containsKey(order.id)) Hauls.markForPlayer(fleet, comesToPlayer(order))
    }

    private fun comesToPlayer(order: ProcurementOrder) =
        order.stage == OrderStage.WITH_PLAYER || order.stage == OrderStage.DELIVERING && order.delivery == Delivery.PLAYER

    private fun start(order: ProcurementOrder, fleet: CampaignFleetAPI, route: PlannedRoute?) {
        // Stay WAITING_FOR_GROUP while fleeing, in battle or frozen instead of mistaking guard rejection for groupGone (M07).
        if (CombatReconciler.get().isFrozen(fleet.id) || !FleetDutyPolicy.canModifyAssignments(fleet)) {
            order.stage = OrderStage.WAITING_FOR_GROUP
            return
        }
        if (order.pendingHandoverFee > 0L) {
            if (!PlayerTreasury.withdrawCredits(order.pendingHandoverFee)) {
                order.pendingHandoverFee = 0L
                order.closeAll(Shortfall.UNAFFORDABLE)
                notify(order, "proc.notify.reassignedTitle") { Text.line(this, "proc.notify.droppedWaiting", listOf(fleet.name to hl())) }
                end(order, END_CANCELLED)
                return
            }
            order.handoverFeePaid += order.pendingHandoverFee
            order.pendingHandoverFee = 0L
        }
        val epoch = AutoTradeManager.get().nextEpoch()
        if (!NexBridge.assignProcurementTask(fleet, taskTimeLimit(), Text.get("proc.activity.starting"), order.id, epoch)) {
            if (NexBridge.intel(fleet) != null && !FleetDutyPolicy.canModifyAssignments(fleet)) {
                order.stage = OrderStage.WAITING_FOR_GROUP
                return
            }
            return groupGone(order)
        }
        order.assignmentEpoch = epoch
        order.carrierEpoch = NexBridge.carrierEpoch(fleet, epoch)
        order.unshieldedContract = BalancePolicy.unshieldedFleets() && order.insurancePaid == 0L
        // Record confirmed rendezvous (if unset) and freeze pursuit deadline immediately on departure (M15).
        if (order.delivery == Delivery.PLAYER) {
            if (!order.hasRendezvous) {
                val (sysId, hx, hy) = CommLinks.playerRendezvous()
                order.rendezvousSystemId = sysId
                order.rendezvousHyperX = hx
                order.rendezvousHyperY = hy
                order.hasRendezvous = true
            }
            val anchor = CommLinks.rendezvousTarget(order.rendezvousSystemId, order.rendezvousHyperX, order.rendezvousHyperY)
            if (order.pursuitDeadlineAt == NEVER || order.pursuitDeadlineAt == 0L) {
                val estDays = anchor?.let { TravelTime.days(fleet, fleet, it) } ?: 0f
                order.pursuitDeadlineAt = HandoverRules.lockPursuitDeadline(order.pursuitDeadlineAt, CampaignClock.now(), estDays)
            }
        }
        FleetDutyPolicy.reconcile(fleet, dutyModeOf(order), holdsOurTask = true)
        CombatReconciler.get().trackFleet(fleet, NexBridge.groupId(fleet), order.carrierEpoch, order.unshieldedContract)
        if (FleetDutyPolicy.canModifyAssignments(fleet)) fleet.clearAssignments()
        order.stage = OrderStage.BUYING
        if (route == null) replan(order, fleet) else order.stops = ArrayList(route.stops)
        if (order.stops.isEmpty()) toDelivery(order, fleet)
    }

    private fun buying(order: ProcurementOrder, fleet: CampaignFleetAPI) {
        val stop = order.stops.firstOrNull() ?: return toDelivery(order, fleet)
        val market = Markets.byId(stop.marketId)
        val block = theinvisiblehand.core.logistics.FleetDutyRules.preFlightBlock(
            tradeable = market != null && Markets.isTradeable(market, Global.getSector().playerFaction),
            blockaded = market?.hasCondition(com.fs.starfarer.api.impl.campaign.ids.Conditions.BLOCKADED) == true,
            inBattle = fleet.battle != null,
            isFleeing = !FleetDutyPolicy.canModifyAssignments(fleet),
            canFit = true,
        )
        if (block != null || market == null) {
            if (block == theinvisiblehand.core.logistics.PreFlightBlock.IN_BATTLE ||
                block == theinvisiblehand.core.logistics.PreFlightBlock.FLEEING
            ) return
            order.stops.removeAt(0)
            return replan(order, fleet)
        }
        val entity = market.primaryEntity
        go(fleet, entity, Text.format("proc.activity.buying", market.name))
        if (!Fleets.arrived(fleet, entity, ARRIVAL_DISTANCE)) return
        order.stops.removeAt(0)
        buyAt(order, fleet, market, stop.purchases)
        // Lines closed here, for want of room or credits, are bought nowhere else.
        order.stops = order.stops.mapNotNull { next ->
            val kept = next.purchases.filter { (order.line(it.lineId)?.open ?: 0) > 0 }
            if (kept.isEmpty()) null else Stop(next.marketId, kept)
        }.toMutableList()
        val stillPlanned = order.stops.flatMap { it.purchases }.groupBy { it.lineId }.mapValues { (_, p) -> p.sumOf { it.quantity } }
        if (order.lines.any { it.open > (stillPlanned[it.id] ?: 0) }) replan(order, fleet)
        if (order.stops.isEmpty()) toDelivery(order, fleet)
    }

    /** Re-plans the open lines from where the group is; what no market offers any more is dropped. */
    private fun replan(order: ProcurementOrder, fleet: CampaignFleetAPI) {
        val route = plan(fleet, order.lines, order.delivery, order.storageMarketId, order.allowBlackMarkets, excludeOrderId = order.id)
        if (order.delivery == Delivery.PLAYER && !route.isEmpty) {
            val loadedFuel = order.manifest
                .filter { it.kind == CargoKind.COMMODITY && it.id == Commodities.FUEL }
                .sumOf { it.quantity.toDouble() }
                .toFloat()
            val anchor = CommLinks.rendezvousTarget(order.rendezvousSystemId, order.rendezvousHyperX, order.rendezvousHyperY)
            val (fuelRes, supply) = evaluateFuelRange(fleet, order.lines, route, anchor, alreadyLoadedFuel = loadedFuel)
            if (!fuelRes.safe) {
                order.pausedReason = PAUSE_FUEL_RANGE
                order.stops.clear()
                notifyFuelBlocked(order, fuelRes, supply)
                return
            }
        }
        dropUnplanned(order, route)
        order.stops = ArrayList(route.stops)
    }

    private fun dropUnplanned(order: ProcurementOrder, route: PlannedRoute) {
        for ((lineId, units) in route.unsold) {
            val why = if (lineId in route.pricedOut) Shortfall.TOO_EXPENSIVE else Shortfall.SOLD_OUT
            order.line(lineId)?.let { order.drop(it, units, why) }
        }
        for ((lineId, units) in route.noRoom) order.line(lineId)?.let { order.drop(it, units, Shortfall.NO_ROOM) }
    }

    private fun toDelivery(order: ProcurementOrder, fleet: CampaignFleetAPI) {
        order.stops.clear()
        if (!order.hasGoodsAboard()) {
            release(order, fleet)
            notify(order, "proc.notify.nothingTitle") { Text.line(this, "proc.notify.nothing", listOf(fleet.name to hl())) }
            return end(order, END_NOTHING)
        }
        order.stage = OrderStage.DELIVERING
        chargeOrderInsurance(order, fleet)
    }

    private fun chargeOrderInsurance(order: ProcurementOrder, fleet: CampaignFleetAPI) {
        val ships = Hauls.ships(order)
        if (order.manifest.isEmpty() && ships.isEmpty()) return
        val destMarket = if (order.delivery == Delivery.STORAGE) Markets.byId(order.storageMarketId) else null
        val destEntity = if (order.delivery == Delivery.STORAGE) {
            destMarket?.primaryEntity
        } else {
            Global.getSector().playerFleet
        } ?: return
        val destId = destMarket?.id ?: "player"
        val disrupted = FleetEscort.isDisrupted(destMarket)
        val hostile = FleetEscort.hasKnownHostileThreat(destMarket, fleet.faction)
        val (insuredValue, space) = FleetEscort.estimateOrderInsuredBase(order.manifest, ships)
        val delta = FleetEscort.chargeIncrementalAt(
            fleet = fleet,
            destEntity = destEntity,
            destId = destId,
            disrupted = disrupted,
            knownHostileThreat = hostile,
            insuredValue = insuredValue,
            cargoSpace = space,
            alreadyPaid = order.insurancePaid,
            unshielded = order.unshieldedContract,
            label = "procurement:${order.id}",
        )
        if (delta > 0L) order.insurancePaid += delta
    }

    private fun returning(order: ProcurementOrder, fleet: CampaignFleetAPI) {
        val market = Markets.byId(order.storageMarketId)?.takeIf { it.primaryEntity != null && Misc.playerHasStorageAccess(it) }
            ?: DispatchPricing.nearestStorage(fleet)
        if (market == null) {
            // Never teleport cargo away from a flyable fleet when all storages are gone; hold at a safe port (M12).
            val safePort = Markets.nearest(fleet)
            order.pausedReason = PAUSE_NO_STORAGE
            order.retreatMarketId = safePort?.id
            safePort?.primaryEntity?.let { go(fleet, it, Text.format("proc.activity.returning", safePort.name)) }
            notify(order, "proc.notify.handoverExpiredTitle") {
                Text.line(this, "proc.notify.handoverExpiredNoStorage", listOf(fleet.name to hl(), (safePort?.name ?: "?") to hl()))
            }
            return
        }
        val entity = market.primaryEntity
        go(fleet, entity, Text.format("proc.activity.returning", market.name))
        if (!Fleets.arrived(fleet, entity, ARRIVAL_DISTANCE)) return
        val fee = Hauls.chargeTow(order)
        val unloaded = Hauls.unload(order, fleet, market, readyShips = true)
        notify(order, "proc.notify.storedTitle") {
            Text.line(this, "proc.notify.stored", listOf(market.name to (market.textColorForFactionOrPlanet ?: hl())))
            if (unloaded.units > 0) Text.line(this, "proc.notify.storedGoods", listOf(Counts.units(unloaded.units) to hl()))
            if (unloaded.ships.isNotEmpty()) Text.line(this, "proc.notify.storedShips", listOf(Counts.ships(unloaded.ships.size) to hl()))
            if (fee > 0f) Text.line(this, "proc.notify.towFee", listOf(Text.credits(fee) to hl()))
        }
        release(order, fleet)
        end(order, if (order.returnReassigned) END_REASSIGNED else END_CANCELLED)
    }

    private fun delivering(order: ProcurementOrder, fleet: CampaignFleetAPI) {
        if (order.delivery == Delivery.PLAYER) return toPlayer(order, fleet)
        val market = Markets.byId(order.storageMarketId)?.takeIf { it.primaryEntity != null && Misc.playerHasStorageAccess(it) }
        if (market == null) {
            val other = DispatchPricing.nearestStorage(fleet)
            if (other == null) {
                order.delivery = Delivery.PLAYER
            } else {
                order.storageMarketId = other.id
                chargeOrderInsurance(order, fleet)
                notify(order, "proc.notify.reroutedTitle") { Text.line(this, "proc.notify.rerouted", listOf(other.name to hl())) }
            }
            return
        }
        val entity = market.primaryEntity
        go(fleet, entity, Text.format("proc.activity.delivering", market.name))
        if (!Fleets.arrived(fleet, entity, ARRIVAL_DISTANCE)) return
        val fee = Hauls.chargeTow(order)
        val unloaded = Hauls.unload(order, fleet, market, readyShips = true)
        val stored = unloaded.units
        val ships = unloaded.ships
        notify(order, "proc.notify.storedTitle") {
            Text.line(this, "proc.notify.stored", listOf(market.name to (market.textColorForFactionOrPlanet ?: hl())))
            if (stored > 0) Text.line(this, "proc.notify.storedGoods", listOf(Counts.units(stored) to hl()))
            if (ships.isNotEmpty()) Text.line(this, "proc.notify.storedShips", listOf(Counts.ships(ships.size) to hl()))
            if (fee > 0f) Text.line(this, "proc.notify.towFee", listOf(Text.credits(fee) to hl()))
        }
        release(order, fleet)
        end(order, END_DELIVERED)
    }

    private fun toPlayer(order: ProcurementOrder, fleet: CampaignFleetAPI) {
        val player = Global.getSector().playerFleet ?: return
        val now = CampaignClock.now()
        if (!order.hasRendezvous) {
            val (sysId, hx, hy) = CommLinks.playerRendezvous()
            order.rendezvousSystemId = sysId
            order.rendezvousHyperX = hx
            order.rendezvousHyperY = hy
            order.hasRendezvous = true
        }
        // Never overwrite the confirmed rendezvous for free when the player leaves the system (M15),
        // but home in directly on the player once they are inside the confirmed rendezvous or same system.
        val anchor = CommLinks.rendezvousTarget(order.rendezvousSystemId, order.rendezvousHyperX, order.rendezvousHyperY)
        val navTarget = CommLinks.pursuitNavTarget(fleet, player, order.rendezvousSystemId, order.rendezvousHyperX, order.rendezvousHyperY)
        if (order.pursuitDeadlineAt == NEVER || order.pursuitDeadlineAt == 0L) {
            val estDays = TravelTime.days(fleet, fleet, anchor ?: navTarget)
            order.pursuitDeadlineAt = HandoverRules.lockPursuitDeadline(order.pursuitDeadlineAt, now, estDays)
        }
        when (HandoverRules.resolvePursuitStep(Fleets.arrived(fleet, player, MEET_DISTANCE), now, order.pursuitDeadlineAt)) {
            HandoverRules.PursuitStep.MEET -> {
                order.stage = OrderStage.WITH_PLAYER
                val (started, deadline) = HandoverRules.lockFollowWindow(order.followStartedAt, order.followDeadlineAt, now, CommLinks.followWindowDays())
                order.followStartedAt = started
                order.followDeadlineAt = deadline
                // The group hails the player next, and the handover names the towing fee.
                Hauls.chargeTow(order)
            }
            HandoverRules.PursuitStep.EXPIRE -> expireHandoverToStorage(order, fleet, "proc.notify.pursuitExpired")
            HandoverRules.PursuitStep.CONTINUE -> go(fleet, navTarget, Text.get("proc.activity.toPlayer"))
        }
    }

    /**
     * Hails the player once with the handover, then keeps close to the player until everything is taken
     * or the fixed follow window expires (never reset by partial handovers or reloads).
     */
    private fun withPlayer(order: ProcurementOrder, fleet: CampaignFleetAPI) {
        Hauls.reconcile(order, fleet)
        if (!order.hasGoodsAboard()) return dismiss(order.id)
        val now = CampaignClock.now()
        val (started, deadline) = HandoverRules.lockFollowWindow(order.followStartedAt, order.followDeadlineAt, now, CommLinks.followWindowDays())
        order.followStartedAt = started
        order.followDeadlineAt = deadline
        if (HandoverRules.isFollowExpired(now, order.followDeadlineAt)) {
            expireHandoverToStorage(order, fleet, "proc.notify.followExpired")
            return
        }
        if (!order.hailed && Hauls.hail(handover(order.id))) order.hailed = true
        val player = Global.getSector().playerFleet ?: return
        val text = Text.get("proc.activity.withPlayer")
        if (Fleets.arrived(fleet, player, FOLLOW_DISTANCE)) {
            val current = fleet.currentAssignment
            if (current == null || current.assignment != FleetAssignment.ORBIT_PASSIVE || current.target !== player || current.onCompletion != null) {
                if (FleetDutyPolicy.canModifyAssignments(fleet)) {
                    fleet.clearAssignments()
                    fleet.addAssignment(FleetAssignment.ORBIT_PASSIVE, player, FOLLOW_DAYS, text)
                }
            } else {
                current.actionText = text
            }
            NexBridge.showActivity(fleet, text, null, player, taskTimeLimit())
        } else if (CommLinks.inCommRange() || CommLinks.isLocal(fleet)) {
            go(fleet, player, text)
        } else {
            val anchor = CommLinks.rendezvousTarget(order.rendezvousSystemId, order.rendezvousHyperX, order.rendezvousHyperY)
            if (anchor != null) go(fleet, anchor, text)
        }
    }

    /** Returns cargo physically to authorized storage (never teleports via putAway) when a handover window expires. */
    private fun expireHandoverToStorage(order: ProcurementOrder, fleet: CampaignFleetAPI, msgKey: String) {
        val target = Markets.byId(order.storageMarketId)?.takeIf { it.primaryEntity != null && Misc.playerHasStorageAccess(it) }
            ?: DispatchPricing.nearestStorage(fleet)
        if (target != null) {
            order.delivery = Delivery.STORAGE
            order.storageMarketId = target.id
            order.stage = OrderStage.RETURNING
            notify(order, "proc.notify.handoverExpiredTitle") {
                Text.line(this, msgKey, listOf(fleet.name to hl(), target.name to hl()))
            }
            return
        }
        val safePort = Markets.nearest(fleet)
        order.pausedReason = PAUSE_NO_STORAGE
        order.retreatMarketId = safePort?.id
        safePort?.primaryEntity?.let { go(fleet, it, Text.format("proc.activity.returning", safePort.name)) }
        notify(order, "proc.notify.handoverExpiredTitle") {
            Text.line(this, "proc.notify.handoverExpiredNoStorage", listOf(fleet.name to hl(), (safePort?.name ?: "?") to hl()))
        }
    }

    private fun finishIfEmpty(order: ProcurementOrder, fleet: CampaignFleetAPI) {
        if (order.hasGoodsAboard()) return
        order.pausedReason = null
        order.retreatMarketId = null
        release(order, fleet)
        end(order, END_DELIVERED)
    }

    // --- buying --------------------------------------------------------------------------------

    /** One submarket's purchases, reported to the game as one transaction. */
    private class Receipt(val sub: SubmarketAPI) {
        val bought: CargoAPI = Global.getFactory().createCargo(true)
        val ships = ArrayList<ShipSaleInfo>()
        var total = 0f
    }

    private fun buyAt(order: ProcurementOrder, fleet: CampaignFleetAPI, market: MarketAPI, planned: List<PlannedPurchase>) {
        Stock.refresh(market, order.allowBlackMarkets)
        val touchedSubs = Stock.submarkets(market, order.allowBlackMarkets)
        val receipts = LinkedHashMap<String, Receipt>()
        val failedSubs = ArrayList<Pair<String, String>>()
        val before = order.purchases.size
        val failed = LinkedHashMap<String, Shortfall>()
        // Open and military sellers can cover one another, but a shortfall must not send us straight to the black market.
        for (purchases in planned.groupBy { it.lineId to it.blackMarket }.values) {
            val purchase = purchases.first()
            val line = order.line(purchase.lineId) ?: continue
            if (line.open <= 0) continue
            val why = if (line.isShip) {
                buyShip(order, market, line, purchase, receipts)
            } else {
                val wanted = minOf(purchases.sumOf { it.quantity }, line.open)
                buyGoods(order, fleet, market, line, wanted, purchase.blackMarket, receipts)
            }
            if (why != null) {
                failed[line.name] = why
                if (why == Shortfall.SOLD_OUT || why == Shortfall.TOO_EXPENSIVE || why == Shortfall.NOT_ALLOWED) {
                    for (sub in touchedSubs) {
                        if (line.isShip || sub.blackMarket == purchase.blackMarket) {
                            failedSubs += sub.specId to line.id
                        }
                    }
                }
            }
        }
        var reportFailed = false
        val reportFailedSubs = HashSet<String>()
        for (receipt in receipts.values) {
            val res = report(market, receipt)
            if (res == TradeBooks.ReportResult.PLUGIN_FAILED) {
                reportFailed = true
                reportFailedSubs += receipt.sub.specId
            }
        }
        // Record dock observations for EVERY authorized submarket touched (including completely empty shelves
        // or newly unauthorized channels with zero receipts) so replan never loops back to the same empty port (M20).
        if (BalancePolicy.rareIntelGating()) {
            for (sub in market.submarketsCopy) {
                if (sub.specId in reportFailedSubs) continue
                if (sub in touchedSubs || portIntel.hasSnapshot(market.id, sub.specId)) {
                    recordFleetDock(market, sub)
                }
            }
        }
        val observedVersion = portIntel.version
        for ((subId, lineId) in failedSubs) {
            recordFailedOffer(order.id, market.id, subId, lineId, observedVersion)
        }
        if (reportFailed) {
            order.pausedReason = "external_unknown:buy:${market.id}"
            notify(order, "proc.notify.pausedTitle") { Text.line(this, "proc.notify.paused", emptyList()) }
        }
        val bought = order.purchases.subList(before, order.purchases.size).toList()
        if (bought.isEmpty() && failed.isEmpty()) return
        notify(order, "proc.notify.boughtTitle") {
            Text.line(this, "proc.notify.market", listOf(market.name to (market.textColorForFactionOrPlanet ?: hl())))
            for (purchase in bought.take(NOTIFY_LINES)) {
                val line = order.line(purchase.lineId)
                val name = line?.replacementName ?: line?.name ?: purchase.lineId
                val item = if (purchase.blackMarket) Text.format("proc.blackMarket", name) else name
                if (line?.replacementName != null) {
                    Text.line(this, "proc.notify.boughtInstead", listOf(item to hl(), Text.credits(purchase.cost) to hl()))
                } else {
                    Text.line(this, "proc.notify.bought", listOf(purchase.quantity to hl(), item to hl(), Text.credits(purchase.cost) to hl()))
                }
            }
            if (bought.size > NOTIFY_LINES) {
                val key = if (bought.drop(NOTIFY_LINES).any { it.blackMarket }) "proc.notify.moreBlackMarket" else "proc.notify.boughtMore"
                Text.line(this, key, listOf(bought.size - NOTIFY_LINES to hl()))
            }
            for ((name, why) in failed) Text.line(this, "proc.notify.short.${why.name}", listOf(name to Misc.getNegativeHighlightColor()))
        }
    }

    /**
     * Buys up to [wanted] units of [line] from the planned kind of seller. The legal share goes to
     * open and military markets, cheapest first. The black-market share goes only to the black market.
     * Returns the reason for any shortfall, or null if the full quantity was bought.
     */
    private fun buyGoods(
        order: ProcurementOrder,
        fleet: CampaignFleetAPI,
        market: MarketAPI,
        line: OrderLine,
        wanted: Int,
        blackMarket: Boolean,
        receipts: MutableMap<String, Receipt>,
    ): Shortfall? {
        val key = line.key ?: return null
        val limitPerUnit = line.effectiveUnitPriceLimit(ModSettings.current.procurement.priceTolerance) + PRICE_EPSILON
        var left = minOf(wanted, line.open)
        var why: Shortfall? = Shortfall.SOLD_OUT
        val sellers = Stock.submarkets(market, order.allowBlackMarkets)
            .filter { it.blackMarket == blackMarket }
            .mapNotNull { sub -> Stock.stack(sub.cargo, key)?.takeIf { it.size >= 1f && Stock.mayBuy(sub, it) }?.let { sub to it } }
            .sortedBy { (sub, stack) -> Stock.price(market, sub, stack, 1) }
        for ((sub, stack) in sellers) {
            if (left <= 0) break
            val fits = PurchasePlanner.unitsFitting(CargoRules.room(Fleets.cargo(fleet)), Stock.unitRoom(key))
            var quantity = minOf(left, stack.size.toInt(), fits)
            if (quantity <= 0) {
                why = Shortfall.NO_ROOM
                break
            }
            val price = { n: Int -> Stock.price(market, sub, stack, n) }
            quantity = largestWhere(quantity) { price(it) <= limitPerUnit * it }
            if (quantity <= 0) {
                why = Shortfall.TOO_EXPENSIVE
                continue
            }
            val credits = PlayerTreasury.credits()
            quantity = largestWhere(quantity) { price(it) <= credits }
            if (quantity <= 0) {
                why = Shortfall.UNAFFORDABLE
                break
            }
            val cost = price(quantity)
            val costLong = Math.round(cost.toDouble())
            if (!PlayerTreasury.withdrawCredits(costLong)) {
                why = Shortfall.UNAFFORDABLE
                break
            }
            val type = CargoRules.itemType(key.kind)
            val data = CargoRules.itemData(key)
            var removed = 0f
            var added = 0f
            var committedPurchase = false
            try {
                removed = CargoRules.removeActual(sub.cargo, key, quantity.toFloat())
                val actualQuantity = removed.toInt()
                if (actualQuantity <= 0) {
                    if (removed > 0f) sub.cargo.addItems(type, data, removed)
                    PlayerTreasury.depositCredits(costLong)
                    why = Shortfall.SOLD_OUT
                    continue
                }
                val leftoverRemoved = removed - actualQuantity.toFloat()
                if (leftoverRemoved > 1e-3f) sub.cargo.addItems(type, data, leftoverRemoved)
                added = CargoRules.addRawActual(fleet.cargo, type, data, actualQuantity.toFloat())
                val receivedQty = added.toInt()
                if (receivedQty <= 0) {
                    if (added > 0f) CargoRules.removeActual(fleet.cargo, key, added)
                    sub.cargo.addItems(type, data, actualQuantity.toFloat())
                    PlayerTreasury.depositCredits(costLong)
                    why = Shortfall.NO_ROOM
                    break
                }
                val shortFromAdd = actualQuantity.toFloat() - receivedQty.toFloat()
                if (shortFromAdd > 1e-3f) sub.cargo.addItems(type, data, shortFromAdd)
                val actualCost = if (receivedQty == quantity) cost else price(receivedQty)
                val actualCostLong = Math.round(actualCost.toDouble())
                sub.cargo.removeEmptyStacks()
                val receipt = receipts.getOrPut(sub.specId) { Receipt(sub) }
                receipt.bought.addItems(type, data, receivedQty.toFloat())
                receipt.total += actualCost
                order.recordPurchase(line, receivedQty, actualCost, market.name, CampaignClock.now(), sub.blackMarket)
                committedPurchase = true
                if (costLong > actualCostLong) PlayerTreasury.depositCredits(costLong - actualCostLong)
                left -= receivedQty
                if (receivedQty < quantity) why = if (receivedQty < actualQuantity) Shortfall.NO_ROOM else Shortfall.SOLD_OUT
            } catch (e: RuntimeException) {
                log.error("Procurement buyGoods failed at ${market.id} for ${key.id}; rolling back.", e)
                if (!committedPurchase) {
                    if (added > 0f) runCatching { CargoRules.removeActual(fleet.cargo, key, added) }
                    if (removed > 0f) runCatching { sub.cargo.addItems(type, data, removed) }
                    runCatching { PlayerTreasury.depositCredits(costLong) }
                }
                why = Shortfall.SOLD_OUT
                break
            }
        }
        if (left <= 0) return null
        // Too little room or money now will not be better at the next market; a sold-out or dearer market may be.
        if (why == Shortfall.NO_ROOM || why == Shortfall.UNAFFORDABLE) order.drop(line, line.open, why)
        return why
    }

    /**
     * If the picked ship has sold, takes the cheapest legal ship of the same base hull within the price
     * limit here. If none qualifies, buys on the black market only if a sector-wide search already
     * selected a black-market replacement here. Otherwise the line stays open for replanning.
     * A picked ship still listed but forbidden or over the limit is dropped without replacement.
     */
    private fun buyShip(
        order: ProcurementOrder,
        market: MarketAPI,
        line: OrderLine,
        purchase: PlannedPurchase,
        receipts: MutableMap<String, Receipt>,
    ): Shortfall? {
        val limit = line.effectiveUnitPriceLimit(ModSettings.current.procurement.priceTolerance) + PRICE_EPSILON
        val lockedByOthers = lockedShipMemberIds(excludeOrderId = order.id)
        val sellers = Stock.submarkets(market, order.allowBlackMarkets)
        val listedHere = if (line.itemId in lockedByOthers) {
            null
        } else {
            sellers.firstNotNullOfOrNull { sub -> Stock.ship(sub, line.itemId)?.let { sub to it } }
        }
        val listedWhy = when {
            listedHere == null -> Shortfall.SOLD_OUT
            listedHere.first.plugin.isIllegalOnSubmarket(listedHere.second, SubmarketPlugin.TransferAction.PLAYER_BUY) -> Shortfall.NOT_ALLOWED
            !line.allowsShipDMods(DModManager.getNumDMods(listedHere.second.variant)) -> Shortfall.NOT_ALLOWED
            Stock.shipPrice(listedHere.second, listedHere.first) > limit -> Shortfall.TOO_EXPENSIVE
            else -> null
        }
        val pick = if (listedWhy == null) {
            listedHere
        } else if (listedWhy == Shortfall.SOLD_OUT) {
            val picked = order.lines.filter { it.isShip && it !== line }.map { it.itemId }.toSet() + lockedByOthers
            // Only a replan can establish that no legal replacement is available elsewhere.
            // Pass dockedAtMarketId = market.id so live mothballed ship inspection is allowed only on arrival (M18).
            sellers.filter { !it.blackMarket || (purchase.replacement && purchase.blackMarket) }
                .mapNotNull { sub ->
                    Stock.replacement(sub, line, picked, dockedAtMarketId = market.id)?.let { (member, price) -> Triple(sub, member, price) }
                }
                .filter { it.third <= limit }
                .minWithOrNull(compareBy({ it.first.blackMarket }, { it.third }))
                ?.let { it.first to it.second }
        } else {
            null
        }
        if (pick == null) {
            // Sold here: the replan may still find a replacement elsewhere. Dearer or forbidden: the player's limits.
            if (listedWhy != Shortfall.SOLD_OUT) order.drop(line, line.open, listedWhy!!)
            return listedWhy
        }
        val (sub, member) = pick
        val price = Stock.shipPrice(member, sub)
        val priceLong = Math.round(price.toDouble())
        if (!PlayerTreasury.withdrawCredits(priceLong)) {
            order.drop(line, line.open, Shortfall.UNAFFORDABLE)
            return Shortfall.UNAFFORDABLE
        }
        val mothballed = sub.cargo.mothballedShips
        val removedOk = mothballed != null && try {
            mothballed.removeFleetMember(member)
            mothballed.membersListCopy.none { it.id == member.id }
        } catch (e: RuntimeException) {
            log.error("Failed to remove purchased ship ${member.id} from ${market.id}; refunding.", e)
            false
        }
        if (!removedOk) {
            PlayerTreasury.depositCredits(priceLong)
            order.drop(line, line.open, Shortfall.SOLD_OUT)
            return Shortfall.SOLD_OUT
        }
        val addedTow = try {
            TowedShips.get().add(order.id, member, market.id, order.carrierEpoch)
        } catch (e: RuntimeException) {
            log.error("Failed to register towed ship ${member.id} for ${order.id}; restoring to seller and refunding.", e)
            false
        }
        if (!addedTow) {
            runCatching { mothballed?.addFleetMember(member) }
            PlayerTreasury.depositCredits(priceLong)
            order.drop(line, line.open, Shortfall.SOLD_OUT)
            return Shortfall.SOLD_OUT
        }
        try {
            if (member.id != line.itemId) line.replaceShip(member.id, market.id, member.fuelUse, Stock.shipName(member))
            receipts.getOrPut(sub.specId) { Receipt(sub) }.let {
                it.ships += ShipSaleInfo(member, price)
                it.total += price
            }
            order.recordPurchase(line, 1, price, market.name, CampaignClock.now(), sub.blackMarket)
        } catch (e: RuntimeException) {
            log.error("Failed to book ship purchase ${member.id} for ${order.id}; rolling back tow, seller and payment.", e)
            runCatching { TowedShips.get().remove(order.id, member, TowDisposition.RETURNED) }
            runCatching { mothballed?.addFleetMember(member) }
            runCatching { PlayerTreasury.depositCredits(priceLong) }
            order.drop(line, line.open, Shortfall.SOLD_OUT)
            return Shortfall.SOLD_OUT
        }
        return null
    }

    /** Tells the market and the sector's listeners, as the game's trade screen does after the player buys. */
    private fun report(market: MarketAPI, receipt: Receipt): TradeBooks.ReportResult {
        val transaction = PlayerMarketTransaction(market, receipt.sub, CoreUITradeMode.OPEN)
        transaction.creditValue = -receipt.total
        transaction.bought = receipt.bought
        transaction.shipsBought.addAll(receipt.ships)
        val result = TradeBooks.report(transaction, TradeOrigin.PROCUREMENT)
        val venueName = if (receipt.sub.blackMarket) "black" else receipt.sub.specId
        log.info("Procurement purchase ${StarsectorTradeMarkets.diagTag(market.id)} venue=$venueName paid=${Math.round(receipt.total)} ships=${receipt.ships.size} report=$result")
        return result
    }

    // --- towing --------------------------------------------------------------------------------

    /** Adds the fuel the towed ships burn for the hyperspace distance flown since the last update. */
    private fun trackTow(order: ProcurementOrder, fleet: CampaignFleetAPI) {
        // Delivered once the group reaches the player: following them costs nothing more.
        if (order.stage == OrderStage.WITH_PLAYER) order.trackingHyper = false else Hauls.trackTow(order, fleet)
    }

    // --- endings -------------------------------------------------------------------------------

    /**
     * The player gave the group other orders: when the fleet is alive and controllable and carries cargo,
     * fly back to an authorized storage physically ([OrderStage.RETURNING]) instead of teleporting cargo.
     */
    private fun reassigned(order: ProcurementOrder, fleet: CampaignFleetAPI) {
        NexBridge.logTaskReplacement(fleet, "ProcurementTask", order.id, order.assignmentEpoch, order.carrierEpoch)
        if (CombatReconciler.get().isFrozen(fleet.id) || !FleetDutyPolicy.canModifyAssignments(fleet)) return
        order.closeAll(Shortfall.CANCELLED)
        val hasCustody = hasUndeliveredCustody(order)
        if (!order.returnReassigned && hasCustody && Hauls.canFly(fleet)) {
            val target = Markets.byId(order.storageMarketId)?.takeIf { it.primaryEntity != null && Misc.playerHasStorageAccess(it) }
                ?: DispatchPricing.nearestStorage(fleet)
            val epoch = AutoTradeManager.get().nextEpoch()
            if (target != null && NexBridge.assignProcurementTask(fleet, taskTimeLimit(), Text.format("proc.activity.returning", target.name), order.id, epoch)) {
                order.returnReassigned = true
                order.assignmentEpoch = epoch
                order.carrierEpoch = NexBridge.carrierEpoch(fleet, epoch)
                order.delivery = Delivery.STORAGE
                order.storageMarketId = target.id
                order.stage = OrderStage.RETURNING
                FleetDutyPolicy.reconcile(fleet, dutyModeOf(order), holdsOurTask = true)
                target.primaryEntity?.let { go(fleet, it, Text.format("proc.activity.returning", target.name)) }
                notify(order, "proc.notify.reassignedTitle") {
                    Text.line(this, "proc.notify.returningReassigned", listOf(fleet.name to hl()))
                }
                return
            }
        }
        FleetDutyPolicy.release(fleet, hasOurTaskOrLegacyOwnership = true)
        // M12: Never delete the last owning order while towed ships or undelivered cargo remain on a flyable fleet.
        if (hasCustody && Hauls.canFly(fleet)) {
            val safePort = Markets.nearest(fleet)
            order.pausedReason = PAUSE_NO_STORAGE
            order.retreatMarketId = safePort?.id
            notify(order, "proc.notify.handoverExpiredTitle") {
                Text.line(this, "proc.notify.handoverExpiredNoStorage", listOf(fleet.name to hl(), (safePort?.name ?: "?") to hl()))
            }
            return
        }
        val put = if (Hauls.canFly(fleet)) null else Hauls.putAway(order, fleet, readyShips = true)
        if ((put?.retainedShips ?: 0) > 0 || Hauls.ships(order).isNotEmpty()) {
            order.pausedReason = PAUSE_NO_STORAGE
            notify(order, "proc.notify.reassignedTitle") {
                Text.line(this, "proc.notify.reassigned", listOf(fleet.name to hl()))
                put?.let { putAway(it) }
            }
            return
        }
        notify(order, "proc.notify.reassignedTitle") {
            Text.line(this, "proc.notify.reassigned", listOf(fleet.name to hl()))
            put?.let { putAway(it) }
        }
        end(order, END_REASSIGNED)
    }

    private fun groupGone(order: ProcurementOrder) {
        val put = Hauls.putAway(order, null, readyShips = true)
        notify(order, "proc.notify.groupGoneTitle") {
            Text.line(this, "proc.notify.groupGone", emptyList())
            put?.let { putAway(it) }
        }
        if ((put?.retainedShips ?: 0) > 0 || Hauls.ships(order).isNotEmpty()) {
            order.pausedReason = PAUSE_NO_STORAGE
            return
        }
        end(order, END_GROUP_GONE)
    }

    private fun hasUndeliveredCustody(order: ProcurementOrder): Boolean =
        order.manifest.any { it.quantity > 0.01f } || Hauls.ships(order).isNotEmpty()

    private fun MessageIntel.putAway(put: Hauls.PutAway) {
        if (put.storage != null || put.units > 0 || put.ships > 0) {
            Text.line(this, "proc.notify.shipsStoredAt", listOf((put.storage ?: Text.get("proc.intel.toYou")) to hl()))
        }
        if (put.retainedShips > 0) Text.line(this, "proc.notify.retainedShips", listOf(put.retainedShips to hl()))
        if (put.fee > 0f) Text.line(this, "proc.notify.putAwayFee", listOf(Text.credits(put.fee) to hl()))
    }

    /**
     * After an error: a group still buying stops and delivers what it has. A delivery that failed ends the
     * order, with the towed ships in storage (or retained in custody) and the goods left aboard or put away.
     */
    private fun recover(order: ProcurementOrder) {
        val fleet = Fleets.byId(order.fleetId)
        try {
            order.closeAll(Shortfall.CANCELLED)
            if (fleet != null && order.hasGoodsAboard() && order.stage == OrderStage.BUYING) {
                order.stage = OrderStage.DELIVERING
                return
            }
            if (Hauls.canFly(fleet) && order.hasGoodsAboard() && order.stage != OrderStage.RETURNING) {
                val target = Markets.byId(order.storageMarketId)?.takeIf { it.primaryEntity != null && Misc.playerHasStorageAccess(it) }
                    ?: DispatchPricing.nearestStorage(fleet!!)
                if (target != null) {
                    order.delivery = Delivery.STORAGE
                    order.storageMarketId = target.id
                    order.stage = OrderStage.RETURNING
                    return
                }
            }
            Hauls.putAway(order, fleet, readyShips = true)
            // A group still selling its trade cargo never left auto-trade.
            if (order.stage != OrderStage.WAITING_FOR_GROUP) fleet?.let { release(order, it) }
            end(order, END_FAILED)
        } catch (e: RuntimeException) {
            log.error("Procurement order ${order.id} could not be recovered; pausing order.", e)
            order.pausedReason = "recovery_failed"
            runCatching { Hauls.markForPlayer(fleet, false) }
            runCatching { notify(order, "proc.notify.pausedTitle") { Text.line(this, "proc.notify.paused", emptyList()) } }
        }
    }

    private fun end(order: ProcurementOrder, key: String, allowCustodyRelease: Boolean = false) {
        if (!allowCustodyRelease && !mayDeleteOrder(0f, Hauls.ships(order).size)) {
            log.error("Refused deleting procurement order ${order.id} while towed ships remain in custody.")
            order.pausedReason = PAUSE_NO_STORAGE
            return
        }
        orders.remove(order.id)
        clearOrderFailedOffers(order.id)
        settleWishForEndedOrder(order)
        Hauls.markForPlayer(Fleets.byId(order.fleetId), false)
        ProcurementIntel.end(order, key)
    }

    /** The group's work is done: it resumes auto-trading, or its previous order, or waits at a market. */
    private fun release(order: ProcurementOrder, fleet: CampaignFleetAPI) {
        if (!NexBridge.holdsProcurementTask(fleet, order.id, order.assignmentEpoch.takeIf { it > 0 })) {
            return FleetDutyPolicy.release(fleet, hasOurTaskOrLegacyOwnership = true)
        }
        if (!FleetDutyPolicy.canModifyAssignments(fleet) || CombatReconciler.get().isFrozen(fleet.id)) return
        fleet.clearAssignments()
        if (AutoTradeManager.get().resume(fleet, releasingOrderId = order.id, releasingEpoch = order.carrierEpoch)) return
        FleetDutyPolicy.release(fleet, hasOurTaskOrLegacyOwnership = true)
        TIHCombatListener.retireAll(fleet)
        NexBridge.endHaul(fleet, (AutoTradeManager.get().idleMarket(fleet) ?: Markets.nearest(fleet))?.primaryEntity, order.id, order.assignmentEpoch.takeIf { it > 0 })
    }

    // --- combat reconciliation hooks -----------------------------------------------------------

    fun pauseForDisband(fleetId: String) {
        orderOf(fleetId)?.let { if (it.pausedReason == null) it.pausedReason = "nex_disband_pending" }
    }

    fun resumeFromDisband(fleetId: String) {
        orderOf(fleetId)?.let { if (it.pausedReason == "nex_disband_pending") it.pausedReason = null }
    }

    fun pauseForRebuild(fleetId: String) {
        orderOf(fleetId)?.let { if (it.pausedReason == null) it.pausedReason = "nex_rebuild_paused" }
    }

    fun resumeFromRebuild(fleetId: String) {
        orderOf(fleetId)?.let { if (it.pausedReason == "nex_rebuild_paused") it.pausedReason = null }
    }

    fun pauseForMissingGrace(fleetId: String) {
        orderOf(fleetId)?.let { if (it.pausedReason == null) it.pausedReason = "missing_grace" }
    }

    fun resumeFromMissingGrace(fleetId: String) {
        orderOf(fleetId)?.let { if (it.pausedReason == "missing_grace") it.pausedReason = null }
    }

    fun pauseForRetreat(fleetId: String, reasonCode: String, portId: String) {
        orderOf(fleetId)?.let {
            it.pausedReason = reasonCode
            it.retreatMarketId = portId
        }
    }

    fun resumeFromPause(fleetId: String) {
        orderOf(fleetId)?.let {
            if (it.pausedReason?.startsWith(EXTERNAL_UNKNOWN_PREFIX) == true) return
            it.pausedReason = null
            it.retreatMarketId = null
        }
    }

    /** Acknowledges an external_unknown receipt without replaying purchases (M11). */
    fun acknowledgeExternalUnknown(orderId: String) {
        val order = orders[orderId] ?: return
        if (order.pausedReason?.startsWith(EXTERNAL_UNKNOWN_PREFIX) != true) return
        order.pausedReason = null
        if (order.stops.isEmpty()) {
            val fleet = Fleets.byId(order.fleetId)
            if (fleet != null && !order.hasGoodsAboard()) {
                release(order, fleet)
                end(order, END_DELIVERED)
            } else if (order.hasGoodsAboard()) {
                order.stage = OrderStage.DELIVERING
            }
        }
    }

    /** Writes off only the net shortfall of purchased manifest cargo after surviving combat. */
    fun applySurvivingLoss(fleet: CampaignFleetAPI, incidentId: String, combatLedger: CombatIncidentLedger): Boolean {
        val order = orderOf(fleet.id) ?: return false
        val cargo = Fleets.cargo(fleet)
        var anyLoss = false
        for (line in order.manifest.toList()) {
            val lineKey = "proc:${order.id}:${line.kind}:${line.id}:${line.data.orEmpty()}"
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
                    orderId = order.id,
                    commodityOrShipId = line.id,
                    quantity = shortfall,
                    cost = 0L,
                    timestamp = CampaignClock.now(),
                    isShip = false,
                    groupId = order.carrierEpoch?.substringBefore('|'),
                    carrierEpoch = order.carrierEpoch,
                ),
            )
        }
        order.manifest.removeAll { it.quantity <= 0.01f }
        return anyLoss
    }

    /**
     * Confirmed destruction: closes unbought lines, writes off cargo aboard, and under Extended new contracts
     * permanently removes towed ships from [TowedShips] with entity-free loss vouchers.
     * Normal / legacy contracts still route towed ships through [Hauls.putAway].
     */
    fun settleConfirmedDestroyed(fleetId: String, incidentId: String, combatLedger: CombatIncidentLedger) {
        val order = orderOf(fleetId) ?: return
        order.closeAll(Shortfall.CANCELLED)
        for (line in order.manifest) {
            val lineKey = "proc:${order.id}:${line.kind}:${line.id}:${line.data.orEmpty()}"
            if (!combatLedger.claimWriteOff(incidentId, lineKey)) continue
            combatLedger.recordReceipt(
                CombatLossReceipt(
                    incidentId = incidentId,
                    lotOrLineId = lineKey,
                    orderId = order.id,
                    commodityOrShipId = line.id,
                    quantity = line.quantity,
                    cost = 0L,
                    timestamp = CampaignClock.now(),
                    isShip = false,
                    groupId = order.carrierEpoch?.substringBefore('|'),
                    carrierEpoch = order.carrierEpoch,
                ),
            )
        }
        if (order.unshieldedContract) {
            val ships = Hauls.ships(order)
            for (member in ships) {
                val shipKey = "proc:${order.id}:ship:${member.id}"
                if (!combatLedger.claimWriteOff(incidentId, shipKey)) continue
                if (TowedShips.get().remove(order.id, member, TowDisposition.LOST)) {
                    order.towedShipIds.remove(member.id)
                    combatLedger.recordReceipt(
                        CombatLossReceipt(
                            incidentId = incidentId,
                            lotOrLineId = shipKey,
                            orderId = order.id,
                            commodityOrShipId = member.id,
                            quantity = 1f,
                            cost = 0L,
                            timestamp = CampaignClock.now(),
                            isShip = true,
                            groupId = order.carrierEpoch?.substringBefore('|'),
                            carrierEpoch = order.carrierEpoch,
                        ),
                    )
                }
            }
            notify(order, "proc.notify.groupGoneTitle") {
                Text.line(this, "combat.notify.towedShipsLost", listOf(ships.size to Misc.getNegativeHighlightColor()))
            }
            end(order, END_GROUP_GONE)
        } else {
            groupGone(order)
        }
    }

    /** Nex `disband()` already copied cargo to the player; keep towed ships safely put away without duplicating cargo. */
    fun settleNexDisbanded(fleetId: String) {
        val order = orderOf(fleetId) ?: return
        order.closeAll(Shortfall.CANCELLED)
        groupGone(order)
    }

    fun settleEntityReplaced(fleetId: String, incidentId: String, combatLedger: CombatIncidentLedger) {
        val order = orderOf(fleetId) ?: return
        order.closeAll(Shortfall.CANCELLED)
        groupGone(order)
    }

    fun settleMissingExpired(fleetId: String, incidentId: String, combatLedger: CombatIncidentLedger) {
        val order = orderOf(fleetId) ?: return
        order.closeAll(Shortfall.CANCELLED)
        log.warn("Procurement order ${order.id} fleet $fleetId remained missing past grace window (incident=$incidentId).")
        groupGone(order)
    }

    // --- helpers -------------------------------------------------------------------------------

    private fun go(fleet: CampaignFleetAPI, target: SectorEntityToken, text: String) {
        Fleets.goTo(fleet, target, text)
        NexBridge.showActivity(fleet, text, null, target, taskTimeLimit())
    }

    private fun planner(fleet: CampaignFleetAPI): PurchasePlanner {
        val costs = StarsectorTradeMarkets.forFaction(Global.getSector().playerFaction).unitCosts()
        return PurchasePlanner(
            FleetTravel(fleet),
            // The group uses up its supplies wherever it is; a longer trip costs the player the wait.
            costPerDay = ModSettings.current.procurement.detourCostPerDay,
            costPerLy = fleet.logistics.fuelCostPerLightYear * costs.fuel,
        )
    }

    /** Travel from [fleet] and between markets. */
    private class FleetTravel(private val fleet: CampaignFleetAPI) : TravelTimes {
        private val timeScale = TravelTime.scale(fleet)

        private fun place(id: String?): SectorEntityToken? = when (id) {
            null -> fleet
            PLAYER_END -> Global.getSector().playerFleet
            else -> Stock.entity(id)
        }

        override fun days(from: String?, to: String): Float {
            if (from != null && from != PLAYER_END && to != PLAYER_END) {
                return TravelScale.apply(TravelCache.days(from, to), timeScale, UNREACHABLE)
            }
            val a = place(from) ?: return UNREACHABLE
            val b = place(to) ?: return UNREACHABLE
            return RouteLocationCalculator.getTravelDays(a, b) * timeScale
        }

        override fun ly(from: String?, to: String): Float {
            if (from != null && from != PLAYER_END && to != PLAYER_END) return TravelCache.ly(from, to)
            val a = place(from) ?: return UNREACHABLE
            val b = place(to) ?: return UNREACHABLE
            return Misc.getDistanceLY(a, b)
        }
    }

    private fun taskTimeLimit() = ModSettings.current.behavior.taskTimeLimitDays

    /** Shows a message about [order]; clicking it opens the order's intel entry. */
    private fun notify(order: ProcurementOrder, titleKey: String, lines: MessageIntel.() -> Unit) {
        if (!ModSettings.current.notifications.procurement) return
        val message = MessageIntel(Text.get(titleKey), Misc.getBasePlayerColor())
        message.lines()
        message.icon = ICON
        message.sound = "ui_intel_log_update"
        Text.notify(message, ProcurementIntel.of(order.id))
    }

    private fun hl() = Misc.getHighlightColor()

    @Suppress("SENSELESS_COMPARISON")
    private fun readResolve(): Any {
        if (orders == null) orders = LinkedHashMap()
        if (portIntel == null) portIntel = PortIntelStore()
        if (wishes == null) wishes = LinkedHashMap()
        if (wishBudget == null) wishBudget = WishQueryBudget()
        return this
    }

    companion object {
        private const val serialVersionUID = 1L
        private const val PERSIST_KEY = "tih_procurement_manager"
        const val ICON = "graphics/icons/intel/production_report.png"

        const val END_DELIVERED = "proc.intel.end.delivered"
        const val END_CANCELLED = "proc.intel.end.cancelled"
        const val END_NOTHING = "proc.intel.end.nothing"
        const val END_REASSIGNED = "proc.intel.end.reassigned"
        const val END_DROPPED = "proc.intel.end.dropped"
        const val END_GROUP_GONE = "proc.intel.end.groupGone"
        const val END_FAILED = "proc.intel.end.failed"
        const val PAUSE_NO_STORAGE = "handover_expired_no_storage"
        const val PAUSE_FUEL_RANGE = "fuel_range_exceeded"
        const val EXTERNAL_UNKNOWN_PREFIX = "external_unknown:"

        /** M12: never delete the last owning order while cargo or towed ships remain in custody. */
        internal fun mayDeleteOrder(manifestUnits: Float, towedCount: Int): Boolean =
            manifestUnits <= 0.01f && towedCount <= 0

        private const val TICK_MIN_DAYS = 0.05f
        private const val TICK_MAX_DAYS = 0.1f
        private const val ARRIVAL_DISTANCE = 300f
        private const val MEET_DISTANCE = 200f
        private const val FOLLOW_DISTANCE = 600f
        private const val FOLLOW_DAYS = 999f
        private const val NOTIFY_LINES = 6
        private const val PRICE_EPSILON = 0.5f
        private const val UNREACHABLE = 1e6f

        /** Stands for the player's position as the end of a delivery to the player. */
        private const val PLAYER_END = "tih_procurement_player"
        private val log = Global.getLogger(ProcurementManager::class.java)

        /** The room one unit of [line] takes aboard; towed ships take none. */
        fun unitRoom(line: OrderLine): CargoRoom = line.key?.let { Stock.unitRoom(it) } ?: CargoRoom(0f, 0f, 0f)

        /** The largest n in 1..[max] for which [ok] holds, assuming it holds for every smaller n too; 0 if none. */
        fun largestWhere(max: Int, ok: (Int) -> Boolean): Int {
            if (max <= 0 || !ok(1)) return 0
            var lo = 1
            var hi = max
            while (lo < hi) {
                val mid = lo + (hi - lo + 1) / 2
                if (ok(mid)) lo = mid else hi = mid - 1
            }
            return lo
        }

        fun get(): ProcurementManager {
            val data = Global.getSector().persistentData
            return data[PERSIST_KEY] as? ProcurementManager ?: ProcurementManager().also { data[PERSIST_KEY] = it }
        }

        /** Makes sure the manager runs; call once per game load. */
        fun install() {
            val sector = Global.getSector()
            if (!sector.hasScript(ProcurementManager::class.java)) sector.addScript(get())
        }
    }
}
