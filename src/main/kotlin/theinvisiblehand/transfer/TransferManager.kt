package theinvisiblehand.transfer

import com.fs.starfarer.api.EveryFrameScript
import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.CampaignFleetAPI
import com.fs.starfarer.api.campaign.FleetAssignment
import com.fs.starfarer.api.campaign.SectorEntityToken
import com.fs.starfarer.api.campaign.econ.MarketAPI
import com.fs.starfarer.api.fleet.FleetMemberAPI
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
import theinvisiblehand.core.dispatch.DispatchMode
import theinvisiblehand.core.dispatch.DispatchRules
import theinvisiblehand.core.logistics.CarrierIdentity
import theinvisiblehand.core.logistics.CommDelayRules
import theinvisiblehand.core.logistics.DutyMode
import theinvisiblehand.core.logistics.FuelRangeBlockReason
import theinvisiblehand.core.logistics.FuelRangeResult
import theinvisiblehand.core.logistics.HandoverRules
import theinvisiblehand.core.logistics.PendingIntentKind
import theinvisiblehand.core.logistics.TowDisposition
import theinvisiblehand.core.time.NEVER
import theinvisiblehand.core.transfer.MilkRun
import theinvisiblehand.core.transfer.PickupAction
import theinvisiblehand.core.transfer.StandingKind
import theinvisiblehand.core.transfer.StandingPause
import theinvisiblehand.core.transfer.StandingSchedule
import theinvisiblehand.core.transfer.StandingTransfer
import theinvisiblehand.core.transfer.TransferDestination
import theinvisiblehand.core.transfer.TransferLine
import theinvisiblehand.core.transfer.TransferOrder
import theinvisiblehand.core.transfer.TransferShip
import theinvisiblehand.core.transfer.TransferShipState
import theinvisiblehand.core.transfer.TransferShortfall
import theinvisiblehand.core.transfer.TransferStage
import theinvisiblehand.dispatch.DispatchPricing
import theinvisiblehand.game.BalancePolicy
import theinvisiblehand.game.CampaignClock
import theinvisiblehand.game.CargoRules
import theinvisiblehand.game.CombatReconciler
import theinvisiblehand.game.CommLinks
import theinvisiblehand.game.DepositResult
import theinvisiblehand.game.Economy
import theinvisiblehand.game.FleetDutyPolicy
import theinvisiblehand.game.FleetEscort
import theinvisiblehand.game.Fleets
import theinvisiblehand.game.TradeOrigin
import theinvisiblehand.game.Markets
import theinvisiblehand.game.NexBridge
import theinvisiblehand.game.PlayerTreasury
import theinvisiblehand.game.TIHCombatListener
import theinvisiblehand.game.TravelTime
import theinvisiblehand.logistics.Handover
import theinvisiblehand.logistics.Hauls
import theinvisiblehand.logistics.Logistics
import theinvisiblehand.logistics.Stockpiles
import theinvisiblehand.procurement.Counts
import theinvisiblehand.procurement.TowedShips
import theinvisiblehand.text.Text
import java.io.Serializable

/**
 * Runs storage transfers: a task group fetches goods and ships from one of the player's storages and takes
 * them to another storage, to the player, or sells the goods at a market. To a storage or a market it
 * keeps making trips until everything is moved. Standing transfers start such transfers on a schedule, one
 * run per source. One instance lives in the sector's persistent data and runs as a sector script. Saved:
 * never rename or move this class.
 */
class TransferManager private constructor() : EveryFrameScript, Serializable {

    private var orders: LinkedHashMap<String, TransferOrder> = LinkedHashMap()

    private var standing: LinkedHashMap<String, StandingTransfer> = LinkedHashMap()

    @Transient
    private var interval: IntervalUtil? = null

    /** When each standing transfer last looked for something to move: a look that found too little waits a day. */
    @Transient
    private var lookedAt: HashMap<String, Long>? = null

    /** Transfers and standing transfers the player left unfinished, per task group; gone with a reload. */
    @Transient
    private var transferDrafts: HashMap<String, TransferDraft>? = null

    @Transient
    private var standingDrafts: HashMap<String, StandingDraft>? = null

    fun order(id: String?): TransferOrder? = id?.let { orders[it] }

    fun orderOf(fleetId: String): TransferOrder? = orders.values.firstOrNull { it.fleetId == fleetId }

    fun allOrders(): Collection<TransferOrder> = orders.values

    private fun dutyModeOf(order: TransferOrder): DutyMode =
        if (order.unshieldedContract && order.insurancePaid == 0L) DutyMode.UNSHIELDED else DutyMode.SHIELDED

    /** True while [fleetId] works on a transfer instead of auto-trading; a group still selling its trade cargo does not. */
    fun holds(fleetId: String, excludeOrderId: String? = null): Boolean =
        orders.values.any { it.fleetId == fleetId && it.id != excludeOrderId && it.stage != TransferStage.WAITING_FOR_GROUP }

    /** True while a transfer waits for auto-trading [fleetId] to sell its trade cargo. */
    fun waitsFor(fleetId: String): Boolean = orderOf(fleetId)?.stage == TransferStage.WAITING_FOR_GROUP

    /**
     * Evaluates Extended Mode remote-handover fuel range segment-by-segment for a transfer order:
     * pickup source -> any extra milk-run stops -> [rendezvousEntity] -> nearest legal supply port (M16).
     */
    fun evaluateFuelRange(
        fleet: CampaignFleetAPI,
        sourceMarket: MarketAPI?,
        extraSourceIds: List<String>,
        lines: List<TransferLine>,
        ships: List<TransferShip>,
        rendezvousEntity: SectorEntityToken? = Global.getSector().playerFleet,
        alreadyLoadedFuel: Float = 0f,
        existingOtherCustomerFuel: Float = 0f,
    ): Pair<FuelRangeResult, MarketAPI?> {
        val remainingFuel = lines
            .filter { it.kind == CargoKind.COMMODITY && it.id == Commodities.FUEL && it.remaining > 0.01f }
            .sumOf { it.remaining.toDouble() }
            .toFloat()
        val requestedFuel = remainingFuel + maxOf(0f, alreadyLoadedFuel)
        val towed = ships.sumOf { it.fuelPerLy.toDouble() }.toFloat()
        val loadedLegs = ArrayList<SectorEntityToken>()
        sourceMarket?.primaryEntity?.let { loadedLegs += it }
        for (srcId in extraSourceIds) {
            Markets.byId(srcId)?.primaryEntity?.let { loadedLegs += it }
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
     * Places a transfer for [fleet] from the storage of [source]. A group selling trade cargo first finishes that
     * sale. A run of the standing transfer [standingId] shows in that transfer's intel entry instead of one of
     * its own. When outside comm relay range and not local (for player-placed orders), queues
     * [PendingIntentKind.START_ORDER] without charging the handover fee or locking the carrier until delivery (M13).
     */
    fun place(
        fleet: CampaignFleetAPI,
        source: MarketAPI,
        lines: List<TransferLine>,
        ships: List<TransferShip>,
        destination: TransferDestination,
        destinationMarketId: String?,
        standingId: String? = null,
        extraSources: List<String> = emptyList(),
        topUpTargets: Map<CargoKey, Float>? = null,
        handoverFee: Long = -1L,
        queueIfOffline: Boolean = true,
    ): TransferOrder? {
        if (!Misc.playerHasStorageAccess(source)) return null
        when (destination) {
            TransferDestination.STORAGE -> if (storage(destinationMarketId) == null) return null
            TransferDestination.STOCKPILE -> if (Stockpiles.market(destinationMarketId) == null) return null
            else -> Unit
        }
        val (sysId, hx, hy) = if (destination == TransferDestination.PLAYER) CommLinks.playerRendezvous() else Triple(null, 0f, 0f)
        val rendezvousEntity = if (destination == TransferDestination.PLAYER) CommLinks.rendezvousTarget(sysId, hx, hy) else null
        if (destination == TransferDestination.PLAYER) {
            val (fuelCheck, _) = evaluateFuelRange(fleet, source, extraSources, lines, ships, rendezvousEntity)
            if (!fuelCheck.safe) return null
        }
        val feeToCharge = if (destination == TransferDestination.PLAYER) {
            if (handoverFee >= 0L) handoverFee else CommLinks.handoverQuote(fleet).fee
        } else {
            0L
        }
        val offlineRemote = queueIfOffline && standingId == null && !CommLinks.isInstant(fleet)
        val deferredByCombat = CombatReconciler.get().isFrozen(fleet.id) || !FleetDutyPolicy.canModifyAssignments(fleet)
        val waitForTrade = Logistics.sellingTradeCargo(fleet)
        val deferFee = offlineRemote || deferredByCombat
        // Defer withdrawal and Nex task replacement while offline remote, fleeing, in battle or frozen (M07/M13).
        if (!deferFee && feeToCharge > 0L && !PlayerTreasury.withdrawCredits(feeToCharge)) return null
        val order = TransferOrder("tih_transfer_${Misc.genUID()}", fleet.id, CampaignClock.now(), source.id, lines, ships)
        order.destination = destination
        order.destinationMarketId = destinationMarketId
        order.standingId = standingId
        order.extraSources = ArrayList(extraSources)
        order.currentSourceId = source.id
        order.topUpTargets = topUpTargets?.let { LinkedHashMap(it) }
        if (destination == TransferDestination.PLAYER) {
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
        if (standingId == null) TransferIntel.add(order.id)
        if (offlineRemote) {
            order.stage = TransferStage.WAITING_FOR_GROUP
            val (ver, intent) = CommLinks.buildIntent(
                currentVersion = order.intentVersion,
                kind = PendingIntentKind.START_ORDER,
                delayTarget = fleet,
                targetMarketId = destinationMarketId,
                priceLimit = if (destination == TransferDestination.PLAYER) feeToCharge.toFloat() else null,
            )
            order.intentVersion = ver
            order.pendingIntent = intent
            notify(order, "xfer.notify.queuedTitle") {
                Text.line(this, "xfer.notify.queued", listOf(fleet.name to hl(), Text.days(CommLinks.delayDays(fleet)) to hl()))
            }
        } else if (waitForTrade || deferredByCombat) {
            order.stage = TransferStage.WAITING_FOR_GROUP
        } else {
            start(order, fleet)
        }
        return order
    }

    /**
     * Calls the transfer off: nothing more is fetched, and what the group carries goes back to the source
     * storage. A group with the player hands over or stores the rest through the handover instead.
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
        if (order.stage != TransferStage.WAITING_FOR_GROUP && fleet != null && !FleetDutyPolicy.canModifyAssignments(fleet)) return
        order.intentVersion = CommDelayRules.revokeVersion(order.intentVersion)
        order.pendingIntent = null
        order.closeAll(TransferShortfall.CANCELLED)
        // Picking up for a sale may carry unsold goods from an earlier trip; milk-run pickups carry cargo meant for delivery.
        if (order.stage == TransferStage.DELIVERING || order.stage == TransferStage.WITH_PLAYER ||
            (order.stage == TransferStage.PICKING_UP && order.destination != TransferDestination.SELL)
        ) {
            order.returnAboard(TransferShortfall.CANCELLED)
        }
        when {
            order.stage == TransferStage.WAITING_FOR_GROUP -> {
                order.pendingHandoverFee = 0L
                end(order, END_CANCELLED)
            }
            !order.hasGoodsAboard() -> {
                fleet?.let { release(order, it) }
                end(order, END_CANCELLED)
            }
            order.stage == TransferStage.RETURNING -> {
                notify(order, "xfer.notify.cancelAlreadyReturningTitle") {
                    Text.line(this, "xfer.notify.cancelAlreadyReturning", listOf((Markets.byId(order.returnSourceId())?.name ?: "?") to hl()))
                }
            }
            else -> {
                val returnTarget = order.pendingReturnSources().mapNotNull { storage(it) }.firstOrNull()
                    ?: storage(order.sourceMarketId)
                    ?: fleet?.let { DispatchPricing.nearestStorage(it) }
                if (returnTarget != null && Hauls.canFly(fleet)) {
                    order.stage = TransferStage.RETURNING
                    notify(order, "xfer.notify.cancelReturningTitle") {
                        Text.line(this, "xfer.notify.cancelReturning", listOf(returnTarget.name to hl()))
                    }
                } else {
                    val safePort = fleet?.let { Markets.nearest(it) }
                    order.pausedReason = PAUSE_NO_STORAGE
                    order.retreatMarketId = safePort?.id
                    notify(order, "xfer.notify.handoverExpiredTitle") {
                        Text.line(this, "xfer.notify.handoverExpiredNoStorage", listOf((fleet?.name ?: "?") to hl(), (safePort?.name ?: "?") to hl()))
                    }
                }
            }
        }
    }

    /** Cancels immediately when online/local or waiting for group; otherwise queues the latest intent. */
    fun cancelOrQueue(orderId: String): CommandResult {
        val order = orders[orderId] ?: return CommandResult.Failed
        if (CombatReconciler.get().isFrozen(order.fleetId)) return CommandResult.Failed
        val fleet = Fleets.byId(order.fleetId)
        if (order.stage == TransferStage.WAITING_FOR_GROUP || CommLinks.isInstant(fleet)) {
            cancel(orderId)
            return CommandResult.Applied
        }
        val delay = CommLinks.delayDays(fleet)
        val (ver, intent) = CommLinks.buildIntent(order.intentVersion, PendingIntentKind.ORDER_CANCEL, fleet)
        order.intentVersion = ver
        order.pendingIntent = intent
        return CommandResult.Queued(delay)
    }

    /** The player stopped auto-trading [fleet] while a transfer waited for it: the transfer starts now. */
    fun takeOverWaiting(fleet: CampaignFleetAPI): Boolean {
        val order = orderOf(fleet.id)?.takeIf { it.stage == TransferStage.WAITING_FOR_GROUP } ?: return false
        order.intentVersion = CommDelayRules.revokeVersion(order.intentVersion)
        order.pendingIntent = null
        start(order, fleet)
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
        if (order.destination != TransferDestination.PLAYER) return null
        val fleet = Fleets.byId(order.fleetId) ?: return null
        val (sysId, hx, hy) = CommLinks.playerRendezvous()
        val newFee = CommLinks.handoverQuoteToRendezvous(fleet, sysId, hx, hy).fee
        val delta = HandoverRules.handoverFeeDelta(order.handoverFeePaid, newFee)
        val target = CommLinks.rendezvousTarget(sysId, hx, hy)
        val loadedFuel = order.manifest
            .filter { it.kind == CargoKind.COMMODITY && it.id == Commodities.FUEL }
            .sumOf { it.quantity.toDouble() }
            .toFloat()
        val src = if (order.stage == TransferStage.PICKING_UP || order.stage == TransferStage.WAITING_FOR_GROUP) storage(order.activeSourceId()) else null
        val (fuelRes, supply) = evaluateFuelRange(fleet, src, order.extraSources, order.lines, order.ships, target, alreadyLoadedFuel = loadedFuel)
        return RendezvousQuote(sysId, hx, hy, newFee, delta, fuelRes, supply)
    }

    /**
     * Explicitly moves [orderId]'s confirmed rendezvous to `(systemId, hyperX, hyperY)`, charging the
     * positive fee delta and checking Extended fuel range while preserving the original pursuit deadline (M15).
     */
    fun changeRendezvous(orderId: String, systemId: String?, hyperX: Float, hyperY: Float): Boolean {
        val order = orders[orderId] ?: return false
        if (order.destination != TransferDestination.PLAYER) return false
        if (CombatReconciler.get().isFrozen(order.fleetId)) return false
        val fleet = Fleets.byId(order.fleetId) ?: return false
        if (order.stage != TransferStage.WAITING_FOR_GROUP && !FleetDutyPolicy.canModifyAssignments(fleet)) return false
        val newFee = CommLinks.handoverQuoteToRendezvous(fleet, systemId, hyperX, hyperY).fee
        val delta = HandoverRules.handoverFeeDelta(order.handoverFeePaid, newFee)
        val target = CommLinks.rendezvousTarget(systemId, hyperX, hyperY)
        val loadedFuel = order.manifest
            .filter { it.kind == CargoKind.COMMODITY && it.id == Commodities.FUEL }
            .sumOf { it.quantity.toDouble() }
            .toFloat()
        val src = if (order.stage == TransferStage.PICKING_UP || order.stage == TransferStage.WAITING_FOR_GROUP) storage(order.activeSourceId()) else null
        val (fuelRes, supply) = evaluateFuelRange(fleet, src, order.extraSources, order.lines, order.ships, target, alreadyLoadedFuel = loadedFuel)
        if (!fuelRes.safe) {
            notifyFuelBlocked(order, fuelRes, supply)
            return false
        }
        if (order.stage != TransferStage.WAITING_FOR_GROUP || order.pendingIntent?.kind != PendingIntentKind.START_ORDER) {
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
        if (order.destination != TransferDestination.PLAYER) return CommandResult.Failed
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

    private fun notifyFuelBlocked(order: TransferOrder, result: FuelRangeResult, nearestSupply: MarketAPI?) {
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
        order.destination = TransferDestination.STORAGE
        order.destinationMarketId = market.id
        if (order.stage == TransferStage.WITH_PLAYER) order.stage = TransferStage.DELIVERING
        Fleets.byId(order.fleetId)?.let { if (order.hasGoodsAboard()) chargeTransferInsurance(order, it) }
    }

    fun deliverToStorageOrQueue(orderId: String, market: MarketAPI): CommandResult {
        val order = orders[orderId] ?: return CommandResult.Failed
        if (CombatReconciler.get().isFrozen(order.fleetId)) return CommandResult.Failed
        val fleet = Fleets.byId(order.fleetId)
        if (order.stage == TransferStage.WAITING_FOR_GROUP || CommLinks.isInstant(fleet)) {
            deliverToStorage(orderId, market)
            return CommandResult.Applied
        }
        val delay = CommLinks.delayDays(fleet)
        val (ver, intent) = CommLinks.buildIntent(order.intentVersion, PendingIntentKind.ORDER_REDIRECT_STORAGE, fleet, targetMarketId = market.id)
        order.intentVersion = ver
        order.pendingIntent = intent
        return CommandResult.Queued(delay)
    }

    /** The handover of [orderId]'s cargo, for the dialog the group's comm link opens. */
    fun handover(orderId: String): Handover = object : Handover {
        override val introKey = "xfer.handover.intro"
        override val arrivalKey = "xfer.handover.arrival"

        override fun haul() = orders[orderId]?.takeIf {
            (it.stage == TransferStage.WITH_PLAYER || it.pausedReason == PAUSE_NO_STORAGE) &&
                Hauls.nextToPlayer(Fleets.byId(it.fleetId))
        }

        override fun fleet() = orders[orderId]?.let { Fleets.byId(it.fleetId) }

        override fun takeGoods(items: Map<CargoKey, Float>): Int {
            val order = haul() ?: return 0
            if (CombatReconciler.get().isFrozen(order.fleetId)) return 0
            val fleet = fleet() ?: return 0
            val units = Hauls.handOverGoods(order, fleet, items)
            order.syncCargoBySourceWithManifest()
            finishIfEmpty(order, fleet)
            return units
        }

        override fun takeShips(members: List<FleetMemberAPI>): Int {
            val order = haul() ?: return 0
            if (CombatReconciler.get().isFrozen(order.fleetId)) return 0
            val fleet = fleet() ?: return 0
            val joined = Hauls.handOverShips(order, members, readyShips = false) { order.shipDelivered(it.id) }
            finishIfEmpty(order, fleet)
            return joined
        }

        override fun sendRestToStorage(market: MarketAPI) = deliverToStorage(orderId, market)
    }

    // --- standing transfers --------------------------------------------------------------------

    fun standing(id: String?): StandingTransfer? = id?.let { standing[it] }

    fun standingOf(fleetId: String): List<StandingTransfer> = standing.values.filter { it.fleetId == fleetId }

    /** Sets up [s]; its first cycle starts when its schedule says. */
    fun addStanding(s: StandingTransfer) {
        standing[s.id] = s
        StandingTransferIntel.add(s)
    }

    /** Starts a cycle of [id] once its group is free, whatever the schedule says; resumes it when paused. */
    fun runStandingNow(id: String) {
        val s = standing[id] ?: return
        s.pause = null
        s.runNow = true
        looked().remove(id)
    }

    internal fun transferDraft(fleetId: String): TransferDraft? = transferDrafts?.get(fleetId)

    internal fun keepTransferDraft(fleetId: String, draft: TransferDraft?) {
        val drafts = transferDrafts ?: HashMap<String, TransferDraft>().also { transferDrafts = it }
        if (draft == null || draft.isEmpty) drafts.remove(fleetId) else drafts[fleetId] = draft
    }

    internal fun standingDraft(fleetId: String): StandingDraft? = standingDrafts?.get(fleetId)

    internal fun keepStandingDraft(fleetId: String, draft: StandingDraft) {
        (standingDrafts ?: HashMap<String, StandingDraft>().also { standingDrafts = it })[fleetId] = draft
    }

    internal fun dropStandingDraft(fleetId: String) {
        standingDrafts?.remove(fleetId)
    }

    /**
     * Replaces what [changed] describes in the standing transfer of the same id, keeping its totals and its
     * intel entry. A run under way finishes; the cycle's other sources wait for the next cycle.
     */
    fun changeStanding(changed: StandingTransfer) {
        val s = standing[changed.id] ?: return
        s.sources = ArrayList(changed.sources)
        s.destinationMarketId = changed.destinationMarketId
        s.lines = ArrayList(changed.lines)
        s.everything = changed.everything
        s.ships = changed.ships
        s.intoStockpile = changed.intoStockpile
        s.reorderRatio = changed.reorderRatio
        s.schedule = changed.schedule
        s.endCycle()
        s.runOrderId?.let { orders[it] }?.let { order ->
            order.stopAfterCurrentDelivery()
            if (order.stage == TransferStage.PICKING_UP) {
                if (order.hasGoodsAboard()) {
                    order.stage = TransferStage.DELIVERING
                } else {
                    Fleets.byId(order.fleetId)?.let { release(order, it) }
                    end(order, END_CANCELLED)
                }
            }
        }
        looked().remove(s.id)
    }

    /** True when a run of [s] would find something to move now. */
    fun standingHasWork(s: StandingTransfer): Boolean {
        val destination = when {
            s.kind == StandingKind.CLEAR -> null
            s.intoStockpile -> Stockpiles.market(s.destinationMarketId) ?: return false
            else -> storage(s.destinationMarketId) ?: return false
        }
        return s.sources.mapNotNull { storage(it) }.any { !planRun(s, it, destination).isEmpty }
    }

    /** Pausing lets a run under way finish; the cycle's other sources wait until the player resumes it. */
    fun setStandingPaused(id: String, paused: Boolean) {
        val s = standing[id] ?: return
        if (paused) {
            s.pause = StandingPause.PLAYER
            s.endCycle()
            s.runNow = false
        } else {
            s.pause = null
            looked().remove(id)
        }
    }

    /** Calls off the run under way, as [cancel] does; the cycle ends there. */
    fun callOffStandingRun(id: String) {
        standing[id]?.runOrderId?.let { cancel(it) }
    }

    /** Ends [id]. A run under way finishes as a transfer of its own, with its own intel entry. */
    fun deleteStanding(id: String) {
        val s = standing.remove(id) ?: return
        s.runOrderId?.let { orders[it] }?.let {
            it.standingId = null
            TransferIntel.add(it.id)
        }
        looked().remove(id)
        StandingTransferIntel.end(id, StandingText.title(s))
    }

    /** True when [s] is due but its group is on something it may not leave yet. */
    fun waitsForGroup(s: StandingTransfer): Boolean {
        if (s.paused || s.runOrderId != null) return false
        val fleet = Fleets.byId(s.fleetId) ?: return false
        val clock = Global.getSector().clock
        val due = s.inCycle() || s.isDue(CampaignClock, monthOf(), clock.day)
        return due && !groupFree(fleet)
    }

    private fun looked(): HashMap<String, Long> = lookedAt ?: HashMap<String, Long>().also { lookedAt = it }

    private fun monthOf(): Int = Global.getSector().clock.let { it.cycle * MONTHS + it.month }

    private fun groupFree(fleet: CampaignFleetAPI): Boolean = !Logistics.busy(fleet.id) && NexBridge.mayInterrupt(fleet)

    /** What one run of a standing transfer takes from a source. */
    private class Run(val goods: Map<CargoKey, Float>, val ships: List<TransferShip>) {
        val isEmpty: Boolean get() = goods.isEmpty() && ships.isEmpty()
    }

    private fun stepStanding(s: StandingTransfer) {
        if (s.paused) return
        s.runOrderId?.let { if (orders.containsKey(it)) return else s.runOrderId = null }
        val fleet = Fleets.byId(s.fleetId)
        if (fleet == null || NexBridge.intel(fleet) == null) return stopStanding(s, StandingPause.GROUP_GONE)
        val month = monthOf()
        if (!s.inCycle() && !s.isDue(CampaignClock, month, Global.getSector().clock.day)) return
        if (!groupFree(fleet)) return
        val destination = when {
            s.kind == StandingKind.CLEAR -> null
            s.intoStockpile -> Stockpiles.market(s.destinationMarketId) ?: return stopStanding(s, StandingPause.DESTINATION_GONE)
            else -> storage(s.destinationMarketId) ?: return stopStanding(s, StandingPause.DESTINATION_GONE)
        }
        if (!s.inCycle()) {
            val last = looked()[s.id]
            if (!s.runNow && last != null && CampaignClock.daysSince(last) < 1f) return
            looked()[s.id] = CampaignClock.now()
            val sources = s.sources.mapNotNull { storage(it) }
            if (sources.size < s.sources.size) return stopStanding(s, StandingPause.SOURCE_GONE)
            val runs = sources.associateWith { planRun(s, it, destination) }.filterValues { !it.isEmpty }
            if (runs.isEmpty()) {
                // Run now that finds nothing leaves the schedule as it was.
                if (s.runNow) s.runNow = false else s.skipCycle(CampaignClock.now(), month)
                return
            }
            if ((s.kind == StandingKind.GATHER || s.kind == StandingKind.TOP_UP) && destination != null && runs.size >= 2) {
                val fleetOrigin = "__fleet__"
                val marketById = runs.keys.associateBy { it.id }
                val stockById = runs.keys.associate { m -> m.id to Misc.getStorageCargo(m)?.let { CargoRules.quantities(it) }.orEmpty() }
                val distance: (String, String) -> Float = { a, b ->
                    val ea = if (a == fleetOrigin) fleet else Markets.byId(a)?.primaryEntity
                    val eb = if (b == fleetOrigin) fleet else Markets.byId(b)?.primaryEntity
                    if (ea != null && eb != null) Misc.getDistanceLY(ea, eb) else UNREACHABLE_LY
                }
                val topUpNeed = if (s.kind == StandingKind.TOP_UP) s.topUpNeed(effectiveDestinationHeld(s, destination)) else emptyMap()
                val ordered = if (s.kind == StandingKind.TOP_UP) {
                    MilkRun.planTopUpStops(fleetOrigin, runs.keys.map { it.id }, destination.id, topUpNeed, { stockById[it].orEmpty() }, distance)
                } else {
                    MilkRun.orderStops(fleetOrigin, runs.keys.map { it.id }, destination.id, distance)
                }
                if (ordered.isEmpty()) {
                    if (s.runNow) s.runNow = false else s.skipCycle(CampaignClock.now(), month)
                    return
                }
                val totalGoods = LinkedHashMap<CargoKey, Float>()
                if (s.kind == StandingKind.TOP_UP) {
                    for ((key, missing) in topUpNeed) {
                        val avail = ordered.sumOf { (stockById[it]?.get(key) ?: 0f).toDouble() }.toFloat()
                        val amount = kotlin.math.floor(minOf(missing, avail) + 1e-3f)
                        if (amount >= 1f) totalGoods[key] = amount
                    }
                } else {
                    for (id in ordered) {
                        val run = runs[marketById[id]] ?: continue
                        for ((key, n) in run.goods) totalGoods.merge(key, n) { a, b -> a + b }
                    }
                }
                val totalShips = if (s.kind == StandingKind.GATHER && s.ships) {
                    ordered.flatMap { runs[marketById[it]]?.ships.orEmpty() }
                } else {
                    emptyList()
                }
                if (s.schedule == StandingSchedule.WHEN_HALF_FULL && !s.runNow) {
                    if (StandingTransfer.fill(CargoRules.load(totalGoods), Logistics.roomFor(fleet)) < StandingTransfer.HALF) return
                }
                val firstMarket = marketById[ordered.first()] ?: return stopStanding(s, StandingPause.SOURCE_GONE)
                val lines = totalGoods.map { (key, n) -> TransferLine(key.kind, key.id, key.data, DispatchPricing.displayName(key), n) }
                val to = if (s.intoStockpile) TransferDestination.STOCKPILE else TransferDestination.STORAGE
                val triggeredTargets = if (s.kind == StandingKind.TOP_UP) {
                    s.lines.filter { it.key in totalGoods }.associate { it.key to it.amount }
                } else {
                    null
                }
                s.startCycle(CampaignClock.now(), month, emptyList())
                s.runOrderId = place(
                    fleet, firstMarket, lines, totalShips, to, destination.id, s.id,
                    extraSources = ordered.drop(1), topUpTargets = triggeredTargets,
                )?.id
                return
            }
            if (s.schedule == StandingSchedule.WHEN_HALF_FULL && !s.runNow) {
                val goods = HashMap<CargoKey, Float>()
                for (run in runs.values) for ((key, n) in run.goods) goods.merge(key, n) { a, b -> a + b }
                if (StandingTransfer.fill(CargoRules.load(goods), Logistics.roomFor(fleet)) < StandingTransfer.HALF) return
            }
            s.startCycle(CampaignClock.now(), month, runs.keys.map { it.id })
        }
        while (true) {
            val id = s.nextSource() ?: return
            val market = storage(id) ?: return stopStanding(s, StandingPause.SOURCE_GONE)
            val run = planRun(s, market, destination)
            if (run.isEmpty) continue
            val lines = run.goods.map { (key, n) -> TransferLine(key.kind, key.id, key.data, DispatchPricing.displayName(key), n) }
            val to = when {
                s.kind == StandingKind.CLEAR -> TransferDestination.SELL
                s.intoStockpile -> TransferDestination.STOCKPILE
                else -> TransferDestination.STORAGE
            }
            val triggeredTargets = if (s.kind == StandingKind.TOP_UP) {
                s.lines.filter { it.key in run.goods }.associate { it.key to it.amount }
            } else {
                null
            }
            // A clearance names no market: the best buyer of what was loaded is chosen once the group sets off.
            s.runOrderId = place(fleet, market, lines, run.ships, to, destination?.id, s.id, topUpTargets = triggeredTargets)?.id
            return
        }
    }

    private fun destinationHeld(s: StandingTransfer, destination: MarketAPI?): Map<CargoKey, Float> = when {
        destination == null -> emptyMap()
        s.intoStockpile -> Stockpiles.held(destination)
        else -> Misc.getStorageCargo(destination)?.let { CargoRules.quantities(it) }.orEmpty()
    }

    private fun effectiveDestinationHeld(s: StandingTransfer, destination: MarketAPI?): Map<CargoKey, Float> {
        val held = destinationHeld(s, destination)
        if (destination == null || s.kind != StandingKind.TOP_UP) return held
        val inbound = TransferOrder.inTransitQuantities(orders.values, destination.id, s.intoStockpile)
        return TransferOrder.withInTransit(held, inbound)
    }

    private fun planRun(s: StandingTransfer, market: MarketAPI, destination: MarketAPI?): Run {
        val storage = Misc.getStorageCargo(market) ?: return Run(emptyMap(), emptyList())
        val held = effectiveDestinationHeld(s, destination)
        val rules = DispatchRules(ModSettings.current.dispatch.protectedCommodities)
        val goods = s.plan(CargoRules.quantities(storage), held) { rules.allows(it, DispatchMode.SELL) }
        val ships = if (s.kind == StandingKind.GATHER && s.ships) {
            storage.mothballedShips?.membersListCopy.orEmpty().map { TransferShip(it.id, TransferText.shipLabel(it), it.fuelUse) }
        } else {
            emptyList()
        }
        return Run(goods, ships)
    }

    /** Books a run that ended; a run that did not finish its work pauses the standing transfer. */
    private fun runEnded(s: StandingTransfer, order: TransferOrder, key: String) {
        s.runOrderId = null
        s.record(
            CampaignClock.now(), order.storedUnits + order.handedUnits, order.storedShips + order.handedShips,
            order.unitsSold, order.revenue, order.towFeePaid,
        )
        when (key) {
            END_DELIVERED, END_NOTHING, END_RETURNED -> Unit
            END_CANCELLED -> s.endCycle()
            END_GROUP_GONE -> stopStanding(s, StandingPause.GROUP_GONE)
            else -> stopStanding(s, StandingPause.RUN_STOPPED)
        }
    }

    /** Pauses [s] for [why] and says so once. */
    private fun stopStanding(s: StandingTransfer, why: StandingPause) {
        s.pause = why
        s.endCycle()
        s.runNow = false
        if (!ModSettings.current.notifications.transfer) return
        val message = MessageIntel(Text.get("xfer.standing.notify.pausedTitle"), Misc.getBasePlayerColor())
        Text.line(message, "xfer.standing.notify.paused", listOf(StandingText.title(s) to hl()))
        Text.line(message, "xfer.standing.pause.${why.name}", emptyList())
        message.icon = ICON
        message.sound = "ui_intel_log_update"
        Text.notify(message, StandingTransferIntel.of(s.id))
    }

    // --- the order's run -----------------------------------------------------------------------

    override fun advance(amount: Float) {
        CombatReconciler.get().reconcileIfDirty()
        if (Economy.busy()) return
        val tick = interval ?: IntervalUtil(TICK_MIN_DAYS, TICK_MAX_DAYS).also { interval = it }
        tick.advance(Misc.getDays(amount))
        if (!tick.intervalElapsed()) return
        for (order in orders.values.toList()) {
            try {
                step(order)
            } catch (e: RuntimeException) {
                log.error("Transfer ${order.id} failed in ${order.stage}", e)
                recover(order)
            }
        }
        for (s in standing.values.toList()) {
            try {
                stepStanding(s)
            } catch (e: RuntimeException) {
                log.error("Standing transfer ${s.id} failed", e)
                runCatching { stopStanding(s, StandingPause.RUN_STOPPED) }
            }
        }
    }

    override fun isDone(): Boolean = false

    override fun runWhilePaused(): Boolean = false

    private fun processPendingIntent(order: TransferOrder) {
        val intent = order.pendingIntent ?: return
        if (!CommLinks.shouldDeliver(intent)) return
        if (!CommDelayRules.isFresh(intent, order.intentVersion)) {
            order.pendingIntent = null
            return
        }
        // Keep queued intent intact while fleet is frozen, engaged or fleeing (M07/M14).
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

    /** Re-validates carrier, source/destination access, handover fee cap, and fuel range on START_ORDER arrival (M13). */
    private fun executeQueuedStart(order: TransferOrder, intent: theinvisiblehand.core.logistics.PendingOrderIntent, fleet: CampaignFleetAPI?) {
        if (fleet == null || NexBridge.intel(fleet) == null) {
            order.pendingIntent = null
            order.pendingHandoverFee = 0L
            order.closeAll(TransferShortfall.CANCELLED)
            notify(order, "xfer.notify.stoppedTitle") { Text.line(this, "xfer.notify.droppedWaiting", listOf((fleet?.name ?: "?") to hl())) }
            end(order, END_DROPPED)
            return
        }
        if (Logistics.sellingTradeCargo(fleet)) return
        if (!AutoTradeManager.get().isTrading(fleet.id) && !NexBridge.mayInterrupt(fleet)) {
            order.pendingIntent = null
            order.pendingHandoverFee = 0L
            order.closeAll(TransferShortfall.CANCELLED)
            notify(order, "xfer.notify.stoppedTitle") { Text.line(this, "xfer.notify.droppedWaiting", listOf(fleet.name to hl())) }
            end(order, END_DROPPED)
            return
        }
        val src = storage(order.sourceMarketId)
        if (src == null) {
            order.pendingIntent = null
            order.pendingHandoverFee = 0L
            order.closeAll(TransferShortfall.GONE)
            notify(order, "xfer.notify.sourceGoneTitle") { Text.line(this, "xfer.notify.sourceGone", emptyList()) }
            end(order, END_CANCELLED)
            return
        }
        val destValid = when (order.destination) {
            TransferDestination.STORAGE -> storage(order.destinationMarketId) != null
            TransferDestination.STOCKPILE -> Stockpiles.market(order.destinationMarketId) != null
            else -> true
        }
        if (!destValid) {
            order.pendingIntent = null
            order.pendingHandoverFee = 0L
            order.closeAll(TransferShortfall.CANCELLED)
            notify(order, "dispatch.notify.intentFailedTitle") {
                Text.line(this, "dispatch.notify.intentTargetInvalid", listOf((Markets.byId(order.destinationMarketId)?.name ?: order.destinationMarketId ?: "?") to hl()))
            }
            end(order, END_CANCELLED)
            return
        }
        val actualFee = if (order.destination == TransferDestination.PLAYER) {
            CommLinks.handoverQuoteToRendezvous(fleet, order.rendezvousSystemId, order.rendezvousHyperX, order.rendezvousHyperY).fee
        } else {
            0L
        }
        if (order.destination == TransferDestination.PLAYER && intent.exceedsPriceLimit(actualFee.toFloat(), PRICE_EPSILON)) {
            order.pendingIntent = null
            order.pendingHandoverFee = 0L
            order.closeAll(TransferShortfall.CANCELLED)
            notify(order, "dispatch.notify.intentFailedTitle") {
                Text.line(this, "dispatch.notify.intentPriceExceeded", listOf(fleet.name to hl(), Text.credits(actualFee.toFloat()) to hl()))
            }
            end(order, END_CANCELLED)
            return
        }
        if (order.destination == TransferDestination.PLAYER) {
            val rendezvous = CommLinks.rendezvousTarget(order.rendezvousSystemId, order.rendezvousHyperX, order.rendezvousHyperY)
            val (fuelRes, supply) = evaluateFuelRange(fleet, src, order.extraSources, order.lines, order.ships, rendezvous)
            if (!fuelRes.safe) {
                order.pendingIntent = null
                order.pendingHandoverFee = 0L
                order.closeAll(TransferShortfall.NO_ROOM)
                notifyFuelBlocked(order, fuelRes, supply)
                end(order, END_CANCELLED)
                return
            }
        }
        if (actualFee > 0L && PlayerTreasury.creditsLong() < actualFee) {
            order.pendingIntent = null
            order.pendingHandoverFee = 0L
            order.closeAll(TransferShortfall.CANCELLED)
            notify(order, "dispatch.notify.intentFailedTitle") {
                Text.line(this, "dispatch.notify.intentCannotAfford", listOf(Text.credits(actualFee.toFloat()) to hl()))
            }
            end(order, END_CANCELLED)
            return
        }
        order.pendingIntent = null
        order.pendingHandoverFee = actualFee
        start(order, fleet)
    }

    private fun step(order: TransferOrder) {
        if (order.pausedReason != null) return
        processPendingIntent(order)
        if (!orders.containsKey(order.id)) return
        // Never start an order whose queued START_ORDER intent has not yet been delivered/validated (M13).
        if (order.stage == TransferStage.WAITING_FOR_GROUP && order.pendingIntent?.kind == PendingIntentKind.START_ORDER) return
        val fleet = Fleets.byId(order.fleetId) ?: run {
            CombatReconciler.get().handleMissingFleet(order.fleetId, order.carrierEpoch?.substringBefore('|'), order.carrierEpoch)
            return
        }
        if (CombatReconciler.get().isFrozen(fleet.id)) return
        if (order.stage == TransferStage.WAITING_FOR_GROUP) {
            when {
                Logistics.sellingTradeCargo(fleet) -> Unit
                !FleetDutyPolicy.canModifyAssignments(fleet) -> return
                !AutoTradeManager.get().isTrading(fleet.id) && NexBridge.mayInterrupt(fleet) && order.assignmentEpoch == 0 ->
                    start(order, fleet)
                // The player stopped auto-trading or gave the group other orders while it was still selling.
                !AutoTradeManager.get().isTrading(fleet.id) || !NexBridge.holdsAutoTradeTask(fleet) -> {
                    order.pendingHandoverFee = 0L
                    notify(order, "xfer.notify.stoppedTitle") { Text.line(this, "xfer.notify.droppedWaiting", listOf(fleet.name to hl())) }
                    end(order, END_DROPPED)
                }
                else -> start(order, fleet)
            }
            return
        }
        if (!FleetDutyPolicy.canModifyAssignments(fleet)) return
        if (!CarrierIdentity.matchesFleet(order.carrierEpoch, fleet.id) ||
            !NexBridge.holdsTransferTask(fleet, order.id, order.assignmentEpoch.takeIf { it > 0 })
        ) {
            return reassigned(order, fleet)
        }
        FleetDutyPolicy.reconcile(fleet, dutyModeOf(order), holdsOurTask = true)
        // Delivered once the group reaches the player: following them costs nothing more.
        if (order.stage == TransferStage.WITH_PLAYER) order.trackingHyper = false else Hauls.trackTow(order, fleet)
        when (order.stage) {
            TransferStage.WAITING_FOR_GROUP -> Unit
            TransferStage.PICKING_UP -> pickingUp(order, fleet)
            TransferStage.DELIVERING -> delivering(order, fleet)
            TransferStage.WITH_PLAYER -> withPlayer(order, fleet)
            TransferStage.RETURNING -> returning(order, fleet)
        }
        if (orders.containsKey(order.id)) Hauls.markForPlayer(fleet, comesToPlayer(order))
    }

    private fun comesToPlayer(order: TransferOrder) =
        order.stage == TransferStage.WITH_PLAYER || order.stage == TransferStage.DELIVERING && order.destination == TransferDestination.PLAYER

    private fun start(order: TransferOrder, fleet: CampaignFleetAPI) {
        // Stay WAITING_FOR_GROUP while fleeing, in battle or frozen instead of mistaking guard rejection for groupGone (M07).
        if (CombatReconciler.get().isFrozen(fleet.id) || !FleetDutyPolicy.canModifyAssignments(fleet)) {
            order.stage = TransferStage.WAITING_FOR_GROUP
            return
        }
        if (order.pendingHandoverFee > 0L) {
            if (!PlayerTreasury.withdrawCredits(order.pendingHandoverFee)) {
                order.pendingHandoverFee = 0L
                order.closeAll(TransferShortfall.CANCELLED)
                notify(order, "xfer.notify.stoppedTitle") { Text.line(this, "xfer.notify.droppedWaiting", listOf(fleet.name to hl())) }
                end(order, END_CANCELLED)
                return
            }
            order.handoverFeePaid += order.pendingHandoverFee
            order.pendingHandoverFee = 0L
        }
        val epoch = AutoTradeManager.get().nextEpoch()
        if (!NexBridge.assignTransferTask(fleet, taskTimeLimit(), Text.get("xfer.activity.starting"), order.id, epoch)) {
            if (NexBridge.intel(fleet) != null && !FleetDutyPolicy.canModifyAssignments(fleet)) {
                order.stage = TransferStage.WAITING_FOR_GROUP
                return
            }
            return groupGone(order)
        }
        order.assignmentEpoch = epoch
        order.carrierEpoch = NexBridge.carrierEpoch(fleet, epoch)
        order.unshieldedContract = BalancePolicy.unshieldedFleets() && order.insurancePaid == 0L
        // Record confirmed rendezvous (if unset) and freeze pursuit deadline immediately on departure (M15).
        if (order.destination == TransferDestination.PLAYER) {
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
        order.stage = TransferStage.PICKING_UP
    }

    /** The source storage while the player may still use it. */
    private fun source(order: TransferOrder): MarketAPI? = storage(order.activeSourceId())

    private fun hasAvailableSource(order: TransferOrder): Boolean =
        storage(order.activeSourceId()) != null || order.extraSources.any { storage(it) != null }

    private fun advanceToAvailableSource(order: TransferOrder): MarketAPI? {
        storage(order.activeSourceId())?.let { return it }
        while (order.advanceSource() != null) {
            storage(order.activeSourceId())?.let { return it }
        }
        return null
    }

    private fun storage(marketId: String?): MarketAPI? =
        Markets.byId(marketId)?.takeIf { it.primaryEntity != null && Misc.playerHasStorageAccess(it) }

    // --- picking up ----------------------------------------------------------------------------

    private fun destinationHeld(order: TransferOrder): Map<CargoKey, Float> {
        val base = when (order.destination) {
            TransferDestination.STOCKPILE -> Stockpiles.market(order.destinationMarketId)?.let { Stockpiles.held(it) }.orEmpty()
            TransferDestination.STORAGE -> storage(order.destinationMarketId)?.let { Misc.getStorageCargo(it) }?.let { CargoRules.quantities(it) }.orEmpty()
            else -> return emptyMap()
        }
        val destId = order.destinationMarketId ?: return base
        val intoStockpile = order.destination == TransferDestination.STOCKPILE
        val inbound = TransferOrder.inTransitQuantities(orders.values, destId, intoStockpile, excludeOrderId = order.id)
        return TransferOrder.withInTransit(base, inbound)
    }

    private fun pickingUp(order: TransferOrder, fleet: CampaignFleetAPI) {
        if (order.stopAfterDelivery) {
            if (order.hasGoodsAboard()) order.stage = TransferStage.DELIVERING else finish(order, fleet, if (order.trips > 0) END_DELIVERED else END_CANCELLED)
            return
        }
        val market = advanceToAvailableSource(order)
        if (market == null) {
            order.closeAll(TransferShortfall.GONE)
            notify(order, "xfer.notify.sourceGoneTitle") { Text.line(this, "xfer.notify.sourceGone", emptyList()) }
            if (order.hasGoodsAboard()) {
                if (order.destination == TransferDestination.SELL) afterTrip(order, fleet) else order.stage = TransferStage.DELIVERING
                return
            }
            return finish(order, fleet, END_NOTHING)
        }
        go(fleet, market.primaryEntity, Text.format("xfer.activity.pickingUp", market.name))
        if (!Fleets.arrived(fleet, market.primaryEntity, ARRIVAL_DISTANCE)) return
        val storage = Misc.getStorageCargo(market)
        // Goods a previous sale left behind go back first; milk-run pickups keep cargo loaded at earlier stops.
        val returned = if (order.destination == TransferDestination.SELL) putBack(order, fleet, market) else 0
        if (order.topUpTargets != null) {
            Hauls.reconcile(order, fleet)
            order.syncCargoBySourceWithManifest()
            order.trimTopUpExcess(destinationHeld(order))
            if (!order.hasMoreToMove()) {
                if (order.hasGoodsAboard()) order.stage = TransferStage.DELIVERING
                else finish(order, fleet, if (order.trips > 0) END_DELIVERED else END_NOTHING)
                return
            }
        }
        val before = order.lines.associate { it.key to it.dropped }
        val loaded = order.loadTrip(
            { CargoRules.quantity(storage, it) },
            CargoRules.room(Fleets.cargo(fleet)),
            dropMissing = !order.hasNextSource(),
        ) { CargoRules.load(mapOf(it to 1f)) }
        for ((key, quantity) in loaded) {
            val moved = CargoRules.move(storage, fleet.cargo, key, quantity)
            if (moved > 0f) order.recordLoadedFrom(market.id, key, moved)
            // The storage held less than it reported: the rest is gone.
            if (moved < quantity) shrink(order, key, quantity - moved)
        }
        storage.removeEmptyStacks()
        val towed = ArrayList<String>()
        for (ship in order.ships.filter { it.state == TransferShipState.WAITING }) {
            val mothballed = storage.mothballedShips
            val member = mothballed?.membersListCopy?.firstOrNull { it.id == ship.memberId }
            if (member == null) {
                if (!order.hasNextSource()) order.shipGone(ship.memberId)
                continue
            }
            val removedOk = try {
                mothballed.removeFleetMember(member)
                mothballed.membersListCopy.none { it.id == member.id }
            } catch (e: RuntimeException) {
                false
            }
            if (!removedOk) {
                order.shipGone(ship.memberId)
                continue
            }
            val addedTow = try {
                TowedShips.get().add(order.id, member, market.id, order.carrierEpoch)
            } catch (e: RuntimeException) {
                false
            }
            if (!addedTow) {
                runCatching { mothballed.addFleetMember(member) }
                order.shipGone(ship.memberId)
                continue
            }
            order.shipTowed(member.id, market.id)
            towed += ship.name
        }
        val units = loaded.values.sum().toInt()
        val gone = order.lines.filter { (it.dropped - (before[it.key] ?: 0f)) > 0f && it.shortfall == TransferShortfall.GONE }
        val left = order.lines.filter { (it.dropped - (before[it.key] ?: 0f)) > 0f && it.shortfall == TransferShortfall.NO_ROOM }
        if (units > 0 || towed.isNotEmpty() || gone.isNotEmpty() || returned > 0) {
            notify(order, "xfer.notify.loadedTitle") {
                Text.line(this, "xfer.notify.loadedAt", listOf(market.name to (market.textColorForFactionOrPlanet ?: hl())))
                if (returned > 0) Text.line(this, "xfer.notify.putBack", listOf(Counts.units(returned) to hl()))
                if (units > 0) Text.line(this, "xfer.notify.loadedGoods", listOf(Counts.units(units) to hl()))
                if (towed.isNotEmpty()) Text.line(this, "xfer.notify.loadedShips", listOf(Counts.ships(towed.size) to hl()))
                for (line in gone.take(NOTIFY_LINES)) Text.line(this, "xfer.notify.gone", listOf(line.name to Misc.getNegativeHighlightColor()))
                for (line in left.take(NOTIFY_LINES)) Text.line(this, "xfer.notify.noRoom", listOf(line.name to Misc.getNegativeHighlightColor()))
            }
        }
        if (order.isMultiSource()) {
            val leftAtStop = order.lines.any { it.remaining > 0.01f && CargoRules.quantity(storage, it.key) > 0.01f }
            val aboard = CargoRules.load(order.manifest.associate { it.key to it.quantity })
            val freeAfter = CargoRules.room(Fleets.cargo(fleet))
            val totalRoom = CargoRoom(aboard.cargo + freeAfter.cargo, aboard.fuel + freeAfter.fuel, aboard.personnel + freeAfter.personnel)
            val fill = StandingTransfer.fill(aboard, totalRoom)
            when (order.nextActionAfterPickup(leftAtStop, fill)) {
                PickupAction.NEXT_SOURCE -> {
                    order.stage = TransferStage.PICKING_UP
                    if (order.hasGoodsAboard()) chargeTransferInsurance(order, fleet, destMarketIdOverride = order.activeSourceId())
                }
                PickupAction.DELIVER -> {
                    order.stage = TransferStage.DELIVERING
                    chargeTransferInsurance(order, fleet)
                }
                PickupAction.FINISH -> {
                    order.giveUpRest { CargoRules.quantity(storage, it) }
                    return finish(order, fleet, if (order.trips > 0) END_DELIVERED else END_NOTHING)
                }
            }
            return
        }
        if (!order.hasGoodsAboard()) {
            // Nothing could be loaded: what is left is gone from the source, or does not fit at all.
            order.giveUpRest { CargoRules.quantity(storage, it) }
            return finish(order, fleet, if (order.trips > 0) END_DELIVERED else END_NOTHING)
        }
        order.stage = TransferStage.DELIVERING
        chargeTransferInsurance(order, fleet)
    }

    private fun chargeTransferInsurance(order: TransferOrder, fleet: CampaignFleetAPI, destMarketIdOverride: String? = null) {
        val ships = Hauls.ships(order)
        if (order.manifest.isEmpty() && ships.isEmpty()) return
        val destMarket = when {
            destMarketIdOverride != null -> Markets.byId(destMarketIdOverride)
            order.destination == TransferDestination.PLAYER -> null
            else -> Markets.byId(order.destinationMarketId)
        }
        val destEntity = when {
            destMarketIdOverride != null -> destMarket?.primaryEntity
            order.destination == TransferDestination.PLAYER -> Global.getSector().playerFleet
            else -> destMarket?.primaryEntity
        } ?: return
        val destId = destMarket?.id ?: "player"
        val (insuredValue, space) = FleetEscort.estimateOrderInsuredBase(order.manifest, ships)
        val delta = FleetEscort.chargeIncrementalAt(
            fleet = fleet,
            destEntity = destEntity,
            destId = destId,
            disrupted = FleetEscort.isDisrupted(destMarket),
            knownHostileThreat = FleetEscort.hasKnownHostileThreat(destMarket, fleet.faction),
            insuredValue = insuredValue,
            cargoSpace = space,
            alreadyPaid = order.insurancePaid,
            unshielded = order.unshieldedContract,
            label = "transfer:${order.id}",
        )
        if (delta > 0L) order.insurancePaid += delta
    }

    /** The source storage handed over less of [key] than it held a moment ago: take the difference off. */
    private fun shrink(order: TransferOrder, key: CargoKey, missing: Float) {
        val line = order.line(key) ?: return
        line.taken -= missing
        line.drop(missing, TransferShortfall.GONE)
        order.manifest.firstOrNull { it.key == key }?.let { it.quantity -= missing }
        order.manifest.removeAll { it.quantity <= 0f }
    }

    /** Puts what the group carries back into the source storage; returns the units. */
    private fun putBack(order: TransferOrder, fleet: CampaignFleetAPI, market: MarketAPI): Int {
        Hauls.reconcile(order, fleet)
        val storage = Misc.getStorageCargo(market)
        val before = order.manifestUnits()
        CargoRules.moveManifest(order.manifest, fleet.cargo, storage)
        val units = before - order.manifestUnits()
        order.manifest.clear()
        order.clearCargoBySource()
        val ships = Hauls.ships(order)
        if (ships.isNotEmpty() && storage.mothballedShips == null) storage.initMothballedShips(Global.getSector().playerFaction.id)
        val existingIds = storage.mothballedShips?.membersListCopy?.map { it.id }?.toMutableSet() ?: HashSet()
        for (member in ships) {
            if (!Hauls.canAddShipToStorage(existingIds, member.id)) continue
            if (!TowedShips.get().remove(order.id, member, TowDisposition.RETURNED)) continue
            storage.mothballedShips.addFleetMember(member)
            existingIds += member.id
            order.shipReturned(member.id)
        }
        if (units > 0 || ships.isNotEmpty()) order.recordReturnedTo(market.name)
        order.returnedUnits += units
        return units
    }

    /** Returns only cargo and towed ships belonging to [market] (plus orphaned ones when no other source is accessible). */
    private fun putBackAt(
        order: TransferOrder,
        fleet: CampaignFleetAPI,
        market: MarketAPI,
        includeOrphaned: Boolean,
        isAccessible: (String) -> Boolean,
    ): Pair<Int, Int> {
        Hauls.reconcile(order, fleet)
        order.syncCargoBySourceWithManifest()
        val storage = Misc.getStorageCargo(market)
        val batch = order.cargoToReturnAt(market.id, includeOrphaned, isAccessible)
        var units = 0f
        for (line in batch) {
            val manifestLine = order.manifest.firstOrNull { it.key == line.key } ?: continue
            val wanted = minOf(line.quantity, manifestLine.quantity)
            if (wanted <= 0f) continue
            val moved = CargoRules.move(fleet.cargo, storage, line.key, wanted)
            manifestLine.quantity -= moved
            order.consumeCargo(line.key, moved, preferredMarketId = market.id)
            units += moved
        }
        order.clearReturnedCargoAt(market.id, includeOrphaned, isAccessible)
        if (includeOrphaned) {
            // Drain any leftover manifest entries not accounted for in cargoBySource (e.g., older saves).
            val before = order.manifestUnits()
            if (before > 0) {
                CargoRules.moveManifest(order.manifest, fleet.cargo, storage)
                units += (before - order.manifestUnits()).toFloat()
            }
            order.manifest.clear()
            order.clearCargoBySource()
        } else {
            order.manifest.removeAll { it.quantity <= 0.01f }
            order.syncCargoBySourceWithManifest()
        }
        fleet.cargo.removeEmptyStacks()
        val shipIds = order.shipsToReturnAt(market.id, includeOrphaned, isAccessible)
        val ships = Hauls.ships(order).filter { it.id in shipIds }
        if (ships.isNotEmpty() && storage.mothballedShips == null) storage.initMothballedShips(Global.getSector().playerFaction.id)
        val existingIds = storage.mothballedShips?.membersListCopy?.map { it.id }?.toMutableSet() ?: HashSet()
        for (member in ships) {
            if (!Hauls.canAddShipToStorage(existingIds, member.id)) continue
            if (!TowedShips.get().remove(order.id, member, TowDisposition.RETURNED)) continue
            storage.mothballedShips.addFleetMember(member)
            existingIds += member.id
            order.shipReturned(member.id)
        }
        val movedUnits = units.toInt()
        if (movedUnits > 0 || ships.isNotEmpty()) order.recordReturnedTo(market.name)
        order.returnedUnits += movedUnits
        return movedUnits to ships.size
    }

    // --- delivering ----------------------------------------------------------------------------

    private fun delivering(order: TransferOrder, fleet: CampaignFleetAPI) {
        when (order.destination) {
            TransferDestination.PLAYER -> toPlayer(order, fleet)
            TransferDestination.STORAGE -> toStorage(order, fleet)
            TransferDestination.SELL -> toMarket(order, fleet)
            TransferDestination.STOCKPILE -> toStockpile(order, fleet)
        }
    }

    /** Into the colony's stockpile; a colony the player lost sends the cargo to the nearest storage instead. */
    private fun toStockpile(order: TransferOrder, fleet: CampaignFleetAPI) {
        val market = Stockpiles.market(order.destinationMarketId)
        if (market == null) {
            rerouteDestination(order, fleet)
            return
        }
        go(fleet, market.primaryEntity, Text.format("xfer.activity.toStockpile", market.name))
        if (!Fleets.arrived(fleet, market.primaryEntity, ARRIVAL_DISTANCE)) return
        if (Stockpiles.awaitingUpdate(market)) return
        val fee = Hauls.chargeTow(order)
        Hauls.reconcile(order, fleet)
        val outcome = Stockpiles.deliver(order.manifest, fleet, market)
        val units = outcome.units
        order.syncCargoBySourceWithManifest()
        if (outcome.status != DepositResult.DELIVERED) {
            order.pausedReason = "ltv_deposit_unknown:${market.id}"
            log.error("Transfer ${order.id}: stockpile deposit status=${outcome.status} at ${market.id}; pausing to avoid duplicate deposit.")
            notify(order, "xfer.notify.pausedTitle") { Text.line(this, "xfer.notify.paused", emptyList()) }
            return
        }
        if (units == 0 && order.hasGoodsAboard()) {
            order.closeAll(TransferShortfall.UNSOLD)
            order.returnAboard(TransferShortfall.UNSOLD)
            order.stage = TransferStage.RETURNING
            notify(order, "xfer.notify.stoppedTitle") {
                Text.line(this, "xfer.notify.unsold", listOf(Counts.units(order.manifestUnits()) to Misc.getNegativeHighlightColor()))
            }
            return
        }
        order.storedUnits += units
        order.storedAtName = market.name
        order.trips++
        val more = !order.stopAfterDelivery && order.hasMoreToMove() && hasAvailableSource(order)
        notify(order, if (more) "xfer.notify.tripTitle" else "xfer.notify.doneTitle") {
            Text.line(this, "xfer.notify.stockpiledAt", listOf(market.name to (market.textColorForFactionOrPlanet ?: hl())))
            if (units > 0) Text.line(this, "xfer.notify.storedGoods", listOf(Counts.units(units) to hl()))
            if (fee > 0f) Text.line(this, "xfer.notify.towFee", listOf(Text.credits(fee) to hl()))
            if (more) Text.line(this, "xfer.notify.nextTrip", emptyList())
        }
        afterTrip(order, fleet)
    }

    private fun toStorage(order: TransferOrder, fleet: CampaignFleetAPI) {
        val market = storage(order.destinationMarketId)
        if (market == null) {
            rerouteDestination(order, fleet)
            return
        }
        go(fleet, market.primaryEntity, Text.format("xfer.activity.toStorage", market.name))
        if (!Fleets.arrived(fleet, market.primaryEntity, ARRIVAL_DISTANCE)) return
        val fee = Hauls.chargeTow(order)
        val unloaded = Hauls.unload(order, fleet, market, readyShips = false) { order.shipDelivered(it.id) }
        order.syncCargoBySourceWithManifest()
        order.trips++
        val more = !order.stopAfterDelivery && order.hasMoreToMove() && hasAvailableSource(order)
        notify(order, if (more) "xfer.notify.tripTitle" else "xfer.notify.doneTitle") {
            Text.line(this, "xfer.notify.storedAt", listOf(market.name to (market.textColorForFactionOrPlanet ?: hl())))
            if (unloaded.units > 0) Text.line(this, "xfer.notify.storedGoods", listOf(Counts.units(unloaded.units) to hl()))
            if (unloaded.ships.isNotEmpty()) Text.line(this, "xfer.notify.storedShips", listOf(Counts.ships(unloaded.ships.size) to hl()))
            if (fee > 0f) Text.line(this, "xfer.notify.towFee", listOf(Text.credits(fee) to hl()))
            if (more) Text.line(this, "xfer.notify.nextTrip", emptyList())
        }
        afterTrip(order, fleet)
    }

    private fun rerouteDestination(order: TransferOrder, fleet: CampaignFleetAPI) {
        val excluded = order.allSourceIds()
        val other = DispatchPricing.storageMarkets()
            .filter { it.id !in excluded }
            .minByOrNull { Misc.getDistanceLY(fleet, it.primaryEntity) }
        if (other == null) {
            order.stopAfterCurrentDelivery()
            order.destination = TransferDestination.PLAYER
        } else {
            order.destination = TransferDestination.STORAGE
            order.destinationMarketId = other.id
            chargeTransferInsurance(order, fleet)
            notify(order, "xfer.notify.reroutedTitle") { Text.line(this, "xfer.notify.rerouted", listOf(other.name to hl())) }
        }
    }

    private fun toMarket(order: TransferOrder, fleet: CampaignFleetAPI) {
        val candidate = Markets.byId(order.destinationMarketId)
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
        var market = if (block == null) candidate else null
        if (market == null) {
            market = DispatchPricing.bestBuyer(fleet, DispatchPricing.sellable(order.manifest))
            if (market == null) {
                order.markUnsold()
                order.closeAll(TransferShortfall.UNSOLD)
                order.stage = TransferStage.RETURNING
                return
            }
            order.destinationMarketId = market.id
            chargeTransferInsurance(order, fleet)
            notify(order, "xfer.notify.reroutedTitle") { Text.line(this, "xfer.notify.reroutedSale", listOf(market.name to hl())) }
            return
        }
        go(fleet, market.primaryEntity, Text.format("xfer.activity.toMarket", market.name))
        if (!Fleets.arrived(fleet, market.primaryEntity, ARRIVAL_DISTANCE)) return
        Hauls.reconcile(order, fleet)
        val sale = DispatchPricing.sell(fleet, market, order.manifest, 0f, TradeOrigin.TRANSFER)
        order.manifest.removeAll { it.quantity <= 0f }
        order.syncCargoBySourceWithManifest()
        order.revenue += sale.revenue
        order.unitsSold += sale.units
        order.trips++
        if (sale.reportUnknown) {
            order.pausedReason = "external_unknown:sell:${market.id}"
            notify(order, "xfer.notify.pausedTitle") { Text.line(this, "xfer.notify.paused", emptyList()) }
            return
        }
        if (order.manifest.isNotEmpty()) order.markUnsold()
        val more = !order.stopAfterDelivery && order.hasMoreToMove() && hasAvailableSource(order)
        notify(order, if (more) "xfer.notify.soldTripTitle" else "xfer.notify.soldTitle") {
            Text.line(this, "xfer.notify.soldAt", listOf(market.name to (market.textColorForFactionOrPlanet ?: hl())))
            Text.line(this, "xfer.notify.sold", listOf(Counts.units(sale.units) to hl(), Text.credits(sale.revenue) to Misc.getPositiveHighlightColor()))
            if (order.manifest.isNotEmpty()) Text.line(this, "xfer.notify.unsold", listOf(Counts.units(order.manifestUnits()) to Misc.getNegativeHighlightColor()))
            if (more) Text.line(this, "xfer.notify.nextTrip", emptyList())
        }
        afterTrip(order, fleet)
    }

    /** After a delivery or sale: the next trip (resetting per-trip insurance exposure — M05), returning unsold goods, or done. */
    private fun afterTrip(order: TransferOrder, fleet: CampaignFleetAPI) {
        when {
            !order.stopAfterDelivery && order.hasMoreToMove() -> {
                if (advanceToAvailableSource(order) != null) {
                    // Start a fresh loaded trip with zero paid insurance exposure.
                    order.insurancePaid = 0L
                    order.stage = TransferStage.PICKING_UP
                } else {
                    order.closeAll(TransferShortfall.GONE)
                    notify(order, "xfer.notify.sourceGoneTitle") { Text.line(this, "xfer.notify.sourceGone", emptyList()) }
                    if (order.hasGoodsAboard()) order.stage = TransferStage.RETURNING else finish(order, fleet, END_DELIVERED)
                }
            }
            order.hasGoodsAboard() -> order.stage = TransferStage.RETURNING
            else -> finish(order, fleet, END_DELIVERED)
        }
    }

    private fun toPlayer(order: TransferOrder, fleet: CampaignFleetAPI) {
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
                order.stage = TransferStage.WITH_PLAYER
                order.trips++
                val (started, deadline) = HandoverRules.lockFollowWindow(order.followStartedAt, order.followDeadlineAt, now, CommLinks.followWindowDays())
                order.followStartedAt = started
                order.followDeadlineAt = deadline
                // The group hails the player next, and the handover names the towing fee.
                Hauls.chargeTow(order)
            }
            HandoverRules.PursuitStep.EXPIRE -> expireHandoverToStorage(order, fleet, "xfer.notify.pursuitExpired")
            HandoverRules.PursuitStep.CONTINUE -> go(fleet, navTarget, Text.get("xfer.activity.toPlayer"))
        }
    }

    /**
     * Hails the player once with the handover, then keeps close to the player until everything is taken
     * or the fixed follow window expires (never reset by partial handovers or reloads).
     */
    private fun withPlayer(order: TransferOrder, fleet: CampaignFleetAPI) {
        Hauls.reconcile(order, fleet)
        if (!order.hasGoodsAboard()) return finish(order, fleet, END_DELIVERED)
        val now = CampaignClock.now()
        val (started, deadline) = HandoverRules.lockFollowWindow(order.followStartedAt, order.followDeadlineAt, now, CommLinks.followWindowDays())
        order.followStartedAt = started
        order.followDeadlineAt = deadline
        if (HandoverRules.isFollowExpired(now, order.followDeadlineAt)) {
            expireHandoverToStorage(order, fleet, "xfer.notify.followExpired")
            return
        }
        if (!order.hailed && Hauls.hail(handover(order.id))) order.hailed = true
        val player = Global.getSector().playerFleet ?: return
        val text = Text.get("xfer.activity.withPlayer")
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
    private fun expireHandoverToStorage(order: TransferOrder, fleet: CampaignFleetAPI, msgKey: String) {
        val pending = order.pendingReturnSources()
        val target = pending.mapNotNull { storage(it) }.minByOrNull { Misc.getDistanceLY(fleet, it.primaryEntity) }
            ?: storage(order.sourceMarketId)
            ?: DispatchPricing.nearestStorage(fleet)
        if (target != null) {
            order.stage = TransferStage.RETURNING
            notify(order, "xfer.notify.handoverExpiredTitle") {
                Text.line(this, msgKey, listOf(fleet.name to hl(), target.name to hl()))
            }
            return
        }
        val safePort = Markets.nearest(fleet)
        order.pausedReason = PAUSE_NO_STORAGE
        order.retreatMarketId = safePort?.id
        safePort?.primaryEntity?.let { go(fleet, it, Text.format("xfer.activity.returning", safePort.name)) }
        notify(order, "xfer.notify.handoverExpiredTitle") {
            Text.line(this, "xfer.notify.handoverExpiredNoStorage", listOf(fleet.name to hl(), (safePort?.name ?: "?") to hl()))
        }
    }

    private fun finishIfEmpty(order: TransferOrder, fleet: CampaignFleetAPI) {
        if (order.hasGoodsAboard()) return
        order.pausedReason = null
        order.retreatMarketId = null
        finish(order, fleet, END_DELIVERED)
    }

    // --- bringing it back ----------------------------------------------------------------------

    private fun returning(order: TransferOrder, fleet: CampaignFleetAPI) {
        val isAccessible: (String) -> Boolean = { storage(it) != null }
        val pending = order.pendingReturnSources()
        val market = pending.mapNotNull { storage(it) }.minByOrNull { Misc.getDistanceLY(fleet, it.primaryEntity) }
            ?: storage(order.sourceMarketId)
            ?: DispatchPricing.nearestStorage(fleet)
        if (market == null) {
            // M12: Never teleport cargo away via putAway when a flyable fleet loses all authorized storage.
            if (Hauls.canFly(fleet)) {
                val safePort = Markets.nearest(fleet)
                order.pausedReason = PAUSE_NO_STORAGE
                order.retreatMarketId = safePort?.id
                safePort?.primaryEntity?.let { go(fleet, it, Text.format("xfer.activity.returning", safePort.name)) }
                notify(order, "xfer.notify.handoverExpiredTitle") {
                    Text.line(this, "xfer.notify.handoverExpiredNoStorage", listOf(fleet.name to hl(), (safePort?.name ?: "?") to hl()))
                }
                return
            }
            val put = Hauls.putAway(order, fleet, readyShips = false) { order.shipReturned(it.id) }
            order.clearCargoBySource()
            put?.storage?.let { order.recordReturnedTo(it) }
            notify(order, "xfer.notify.returnedTitle") { put?.let { putAway(it) } }
            if ((put?.retainedShips ?: 0) > 0 || Hauls.ships(order).isNotEmpty()) {
                order.pausedReason = PAUSE_NO_STORAGE
                return
            }
            return finish(order, fleet, END_RETURNED)
        }
        go(fleet, market.primaryEntity, Text.format("xfer.activity.returning", market.name))
        if (!Fleets.arrived(fleet, market.primaryEntity, ARRIVAL_DISTANCE)) return
        val fee = Hauls.chargeTow(order)
        val hasOtherAccessible = pending.any { it != market.id && isAccessible(it) }
        val (units, ships) = putBackAt(order, fleet, market, includeOrphaned = !hasOtherAccessible, isAccessible = isAccessible)
        notify(order, "xfer.notify.returnedTitle") {
            Text.line(this, "xfer.notify.returnedTo", listOf(market.name to (market.textColorForFactionOrPlanet ?: hl())))
            if (units > 0) Text.line(this, "xfer.notify.storedGoods", listOf(Counts.units(units) to hl()))
            if (ships > 0) Text.line(this, "xfer.notify.storedShips", listOf(Counts.ships(ships) to hl()))
            if (fee > 0f) Text.line(this, "xfer.notify.towFee", listOf(Text.credits(fee) to hl()))
        }
        if (order.hasGoodsAboard() && order.pendingReturnSources().any(isAccessible) && (units > 0 || ships > 0)) {
            order.stage = TransferStage.RETURNING
            return
        }
        if (order.hasGoodsAboard()) {
            if (Hauls.canFly(fleet)) {
                val safePort = Markets.nearest(fleet)
                order.pausedReason = PAUSE_NO_STORAGE
                order.retreatMarketId = safePort?.id
                return
            }
            val put = Hauls.putAway(order, fleet, readyShips = false) { order.shipReturned(it.id) }
            order.clearCargoBySource()
            put?.storage?.let { order.recordReturnedTo(it) }
            if ((put?.retainedShips ?: 0) > 0 || Hauls.ships(order).isNotEmpty()) {
                order.pausedReason = PAUSE_NO_STORAGE
                return
            }
        }
        finish(order, fleet, END_RETURNED)
    }

    // --- endings -------------------------------------------------------------------------------

    /**
     * The player gave the group other orders: when alive, controllable and carrying cargo, fly back to
     * source/authorized storage ([TransferStage.RETURNING]) instead of teleporting cargo.
     */
    private fun reassigned(order: TransferOrder, fleet: CampaignFleetAPI) {
        NexBridge.logTaskReplacement(fleet, "TransferTask", order.id, order.assignmentEpoch, order.carrierEpoch)
        if (CombatReconciler.get().isFrozen(fleet.id) || !FleetDutyPolicy.canModifyAssignments(fleet)) return
        order.closeAll(TransferShortfall.CANCELLED)
        val hasCustody = hasUndeliveredCustody(order)
        if (!order.returnReassigned && hasCustody && Hauls.canFly(fleet)) {
            val pending = order.pendingReturnSources()
            val target = pending.mapNotNull { storage(it) }.minByOrNull { Misc.getDistanceLY(fleet, it.primaryEntity) }
                ?: storage(order.sourceMarketId)
                ?: DispatchPricing.nearestStorage(fleet)
            val epoch = AutoTradeManager.get().nextEpoch()
            if (target != null && NexBridge.assignTransferTask(fleet, taskTimeLimit(), Text.format("xfer.activity.returning", target.name), order.id, epoch)) {
                order.returnReassigned = true
                order.assignmentEpoch = epoch
                order.carrierEpoch = NexBridge.carrierEpoch(fleet, epoch)
                order.stage = TransferStage.RETURNING
                FleetDutyPolicy.reconcile(fleet, dutyModeOf(order), holdsOurTask = true)
                target.primaryEntity?.let { go(fleet, it, Text.format("xfer.activity.returning", target.name)) }
                notify(order, "xfer.notify.stoppedTitle") {
                    Text.line(this, "xfer.notify.returningReassigned", listOf(fleet.name to hl()))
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
            notify(order, "xfer.notify.handoverExpiredTitle") {
                Text.line(this, "xfer.notify.handoverExpiredNoStorage", listOf(fleet.name to hl(), (safePort?.name ?: "?") to hl()))
            }
            return
        }
        val put = if (Hauls.canFly(fleet)) null else Hauls.putAway(order, fleet, readyShips = false) { order.shipDelivered(it.id) }
        if (!Hauls.canFly(fleet)) order.clearCargoBySource()
        if ((put?.retainedShips ?: 0) > 0 || Hauls.ships(order).isNotEmpty()) {
            order.pausedReason = PAUSE_NO_STORAGE
            notify(order, "xfer.notify.stoppedTitle") {
                Text.line(this, "xfer.notify.reassigned", listOf(fleet.name to hl()))
                put?.let { putAway(it) }
            }
            return
        }
        notify(order, "xfer.notify.stoppedTitle") {
            Text.line(this, "xfer.notify.reassigned", listOf(fleet.name to hl()))
            put?.let { putAway(it) }
        }
        end(order, END_REASSIGNED)
    }

    private fun groupGone(order: TransferOrder) {
        order.closeAll(TransferShortfall.CANCELLED)
        val put = Hauls.putAway(order, null, readyShips = false) { order.shipDelivered(it.id) }
        order.clearCargoBySource()
        notify(order, "xfer.notify.stoppedTitle") {
            Text.line(this, "xfer.notify.groupGone", emptyList())
            put?.let { putAway(it) }
        }
        if ((put?.retainedShips ?: 0) > 0 || Hauls.ships(order).isNotEmpty()) {
            order.pausedReason = PAUSE_NO_STORAGE
            return
        }
        end(order, END_GROUP_GONE)
    }

    private fun hasUndeliveredCustody(order: TransferOrder): Boolean =
        order.manifest.any { it.quantity > 0.01f } || Hauls.ships(order).isNotEmpty()

    private fun MessageIntel.putAway(put: Hauls.PutAway) {
        if (put.storage != null || put.units > 0 || put.ships > 0) {
            Text.line(this, "xfer.notify.putAwayAt", listOf((put.storage ?: Text.get("proc.intel.toYou")) to hl()))
        }
        if (put.retainedShips > 0) Text.line(this, "proc.notify.retainedShips", listOf(put.retainedShips to hl()))
        if (put.fee > 0f) Text.line(this, "proc.notify.putAwayFee", listOf(Text.credits(put.fee) to hl()))
    }

    /**
     * After an error: a group carrying something brings it back to the source; otherwise the transfer ends,
     * with anything aboard put away only when unflyable.
     */
    private fun recover(order: TransferOrder) {
        val fleet = Fleets.byId(order.fleetId)
        try {
            order.closeAll(TransferShortfall.CANCELLED)
            if (order.stage == TransferStage.DELIVERING || (order.stage == TransferStage.PICKING_UP && order.destination != TransferDestination.SELL)) {
                order.returnAboard(TransferShortfall.CANCELLED)
            }
            if (Hauls.canFly(fleet) && order.hasGoodsAboard() && order.stage != TransferStage.RETURNING) {
                order.stage = TransferStage.RETURNING
                return
            }
            Hauls.putAway(order, fleet, readyShips = false) { order.shipDelivered(it.id) }
            // A group still selling its trade cargo never left auto-trade.
            if (order.stage != TransferStage.WAITING_FOR_GROUP) fleet?.let { release(order, it) }
            end(order, END_FAILED)
        } catch (e: RuntimeException) {
            log.error("Transfer ${order.id} could not be recovered; pausing order.", e)
            order.pausedReason = "recovery_failed"
            runCatching { Hauls.markForPlayer(fleet, false) }
            runCatching { notify(order, "xfer.notify.pausedTitle") { Text.line(this, "xfer.notify.paused", emptyList()) } }
        }
    }

    private fun finish(order: TransferOrder, fleet: CampaignFleetAPI, key: String) {
        release(order, fleet)
        end(order, key)
    }

    private fun end(order: TransferOrder, key: String, allowCustodyRelease: Boolean = false) {
        if (!allowCustodyRelease && !mayDeleteOrder(0f, Hauls.ships(order).size)) {
            log.error("Refused deleting transfer order ${order.id} while towed ships remain in custody.")
            order.pausedReason = PAUSE_NO_STORAGE
            return
        }
        orders.remove(order.id)
        Hauls.markForPlayer(Fleets.byId(order.fleetId), false)
        TransferIntel.end(order, key)
        standing(order.standingId)?.let { runEnded(it, order, key) }
    }

    /** The group's work is done: it resumes auto-trading, or its previous order, or waits at a market. */
    private fun release(order: TransferOrder, fleet: CampaignFleetAPI) {
        if (!NexBridge.holdsTransferTask(fleet, order.id, order.assignmentEpoch.takeIf { it > 0 })) {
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
            if (it.pausedReason?.startsWith(EXTERNAL_UNKNOWN_PREFIX) == true ||
                it.pausedReason?.startsWith(LTV_DEPOSIT_UNKNOWN_PREFIX) == true
            ) return
            it.pausedReason = null
            it.retreatMarketId = null
        }
    }

    /** Acknowledges an external_unknown sale or ltv_deposit_unknown write without re-selling or re-depositing (M11). */
    fun acknowledgeExternalUnknown(orderId: String) {
        val order = orders[orderId] ?: return
        val reason = order.pausedReason ?: return
        if (!reason.startsWith(EXTERNAL_UNKNOWN_PREFIX) && !reason.startsWith(LTV_DEPOSIT_UNKNOWN_PREFIX)) return
        order.pausedReason = null
        val fleet = Fleets.byId(order.fleetId)
        if (order.manifest.isNotEmpty()) {
            // Never replay an uncertain sale or stockpile deposit; return remaining aboard cargo to storage.
            order.markUnsold()
            order.stage = TransferStage.RETURNING
        } else if (fleet != null) {
            afterTrip(order, fleet)
        }
    }

    /** Writes off only the net shortfall of loaded manifest cargo after surviving combat. */
    fun applySurvivingLoss(fleet: CampaignFleetAPI, incidentId: String, combatLedger: CombatIncidentLedger): Boolean {
        val order = orderOf(fleet.id) ?: return false
        val cargo = Fleets.cargo(fleet)
        var anyLoss = false
        for (line in order.manifest.toList()) {
            val lineKey = "xfer:${order.id}:${line.kind}:${line.id}:${line.data.orEmpty()}"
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
        order.syncCargoBySourceWithManifest()
        return anyLoss
    }

    /**
     * Confirmed destruction: pauses standing transfers for this group, writes off cargo aboard idempotently,
     * and under Extended new contracts permanently removes towed ships from [TowedShips] with loss vouchers.
     * Normal / legacy contracts still route towed ships through [Hauls.putAway].
     */
    fun settleConfirmedDestroyed(fleetId: String, incidentId: String, combatLedger: CombatIncidentLedger) {
        for (s in standingOf(fleetId)) {
            if (!s.paused) stopStanding(s, StandingPause.GROUP_GONE)
        }
        val order = orderOf(fleetId) ?: return
        order.closeAll(TransferShortfall.CANCELLED)
        for (line in order.manifest) {
            val lineKey = "xfer:${order.id}:${line.kind}:${line.id}:${line.data.orEmpty()}"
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
                val shipKey = "xfer:${order.id}:ship:${member.id}"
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
            order.clearCargoBySource()
            notify(order, "xfer.notify.stoppedTitle") {
                Text.line(this, "combat.notify.towedShipsLost", listOf(ships.size to Misc.getNegativeHighlightColor()))
            }
            end(order, END_GROUP_GONE)
        } else {
            groupGone(order)
        }
    }

    /** Nex `disband()` already copied cargo to the player; avoid duplicating cargo while safeguarding towed ships. */
    fun settleNexDisbanded(fleetId: String) {
        for (s in standingOf(fleetId)) {
            if (!s.paused) stopStanding(s, StandingPause.GROUP_GONE)
        }
        val order = orderOf(fleetId) ?: return
        groupGone(order)
    }

    fun settleEntityReplaced(fleetId: String, incidentId: String, combatLedger: CombatIncidentLedger) {
        for (s in standingOf(fleetId)) {
            if (!s.paused) stopStanding(s, StandingPause.GROUP_GONE)
        }
        val order = orderOf(fleetId) ?: return
        groupGone(order)
    }

    fun settleMissingExpired(fleetId: String, incidentId: String, combatLedger: CombatIncidentLedger) {
        for (s in standingOf(fleetId)) {
            if (!s.paused) stopStanding(s, StandingPause.GROUP_GONE)
        }
        val order = orderOf(fleetId) ?: return
        log.warn("Transfer order ${order.id} fleet $fleetId remained missing past grace window (incident=$incidentId).")
        groupGone(order)
    }

    // --- helpers -------------------------------------------------------------------------------

    private fun go(fleet: CampaignFleetAPI, target: SectorEntityToken, text: String) {
        Fleets.goTo(fleet, target, text)
        NexBridge.showActivity(fleet, text, null, target, taskTimeLimit())
    }

    private fun taskTimeLimit() = ModSettings.current.behavior.taskTimeLimitDays

    /**
     * Shows a message about [order]; clicking it opens the order's intel entry. Runs of a standing transfer
     * stay quiet: its intel entry shows them, and it says so itself when one goes wrong.
     */
    private fun notify(order: TransferOrder, titleKey: String, lines: MessageIntel.() -> Unit) {
        if (order.standingId != null || !ModSettings.current.notifications.transfer) return
        val message = MessageIntel(Text.get(titleKey), Misc.getBasePlayerColor())
        message.lines()
        message.icon = ICON
        message.sound = "ui_intel_log_update"
        Text.notify(message, TransferIntel.of(order.id))
    }

    private fun hl() = Misc.getHighlightColor()

    @Suppress("SENSELESS_COMPARISON")
    private fun readResolve(): Any {
        if (orders == null) orders = LinkedHashMap()
        if (standing == null) standing = LinkedHashMap()
        return this
    }

    companion object {
        private const val serialVersionUID = 1L
        private const val PERSIST_KEY = "tih_transfer_manager"
        const val ICON = "graphics/icons/intel/tradefleet_other.png"

        const val END_DELIVERED = "xfer.intel.end.delivered"
        const val END_CANCELLED = "xfer.intel.end.cancelled"
        const val END_RETURNED = "xfer.intel.end.returned"
        const val END_NOTHING = "xfer.intel.end.nothing"
        const val END_REASSIGNED = "xfer.intel.end.reassigned"
        const val END_DROPPED = "xfer.intel.end.dropped"
        const val END_GROUP_GONE = "xfer.intel.end.groupGone"
        const val END_FAILED = "xfer.intel.end.failed"
        const val PAUSE_NO_STORAGE = "handover_expired_no_storage"
        const val EXTERNAL_UNKNOWN_PREFIX = "external_unknown:"
        const val LTV_DEPOSIT_UNKNOWN_PREFIX = "ltv_deposit_unknown:"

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
        private const val MONTHS = 12
        private const val PRICE_EPSILON = 0.5f
        private const val UNREACHABLE_LY = 1000f
        private val log = Global.getLogger(TransferManager::class.java)

        fun get(): TransferManager {
            val data = Global.getSector().persistentData
            return data[PERSIST_KEY] as? TransferManager ?: TransferManager().also { data[PERSIST_KEY] = it }
        }

        /** Makes sure the manager runs; call once per game load. */
        fun install() {
            val sector = Global.getSector()
            if (!sector.hasScript(TransferManager::class.java)) sector.addScript(get())
        }
    }
}
