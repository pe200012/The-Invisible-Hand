package theinvisiblehand.core.autotrade

import theinvisiblehand.core.settings.TIHSettings
import theinvisiblehand.core.time.GameClock
import theinvisiblehand.core.time.NEVER
import theinvisiblehand.core.time.daysSinceOrInfinity
import theinvisiblehand.core.trade.CachingPriceModel
import theinvisiblehand.core.trade.Commitment
import theinvisiblehand.core.trade.FlowUsage
import theinvisiblehand.core.trade.PriceModel
import theinvisiblehand.core.trade.Relocation
import theinvisiblehand.core.trade.RouteInsurance
import theinvisiblehand.core.trade.RouteSearch
import theinvisiblehand.core.trade.SearchDiagnostics
import theinvisiblehand.core.trade.SearchOrigin
import theinvisiblehand.core.trade.TradePlan
import theinvisiblehand.core.trade.TradePlanner
import theinvisiblehand.core.trade.TravelModel
import java.io.Serializable
import kotlin.math.max
import kotlin.math.min

/** Everything an agent needs besides its fleet. */
class AgentContext(
    val clock: GameClock,
    val settings: TIHSettings,
    val markets: TradeMarkets,
    val ledger: Ledger,
    val coordinator: CoordinatorView,
    val events: AgentEventSink,
    /** Receives search diagnostics when planning fails; the game layer logs them. */
    val diagnosticsLog: (TradeFleet, SearchDiagnostics) -> Unit = { _, _ -> },
    /**
     * Another order waits for the fleet's holds: it finishes the leg it carries and then plans, relocates
     * and starts queued legs no more, so the holds are empty when the order looks.
     */
    val windDown: Boolean = false,
    val allowBlackMarkets: Boolean = false,
)

/** How an agent sees the other fleets. */
interface CoordinatorView {
    /** The credits fleets plan with: [Ledger.credits] less the price of cargo bought on account and not yet sold. */
    fun credits(): Float

    fun budgetFor(fleetId: String): Float

    /** Budget a fleet would have if no other fleet held capital in transit or reserved. */
    fun unconstrainedBudget(): Float

    /** Soft budget share for a fleet's first planning pass; equals [budgetFor] when no other fleet is waiting on budget. */
    fun planningBudgetFor(fleetId: String): Float = budgetFor(fleetId)

    /** Daily capital opportunity cost (per credit-day) applied while the shared budget is tight across multiple fleets. */
    fun budgetShadowPrice(fleetId: String): Float = 0f

    fun flowFor(fleetId: String): FlowUsage

    /** False while another fleet holds the planning slot or this fleet planned too recently. */
    fun mayPlan(agent: AutoTradeAgent): Boolean

    /** The markets each fleet other than [fleetId] trades between or moves to, one set per fleet. */
    fun marketsWorkedByOthers(fleetId: String): List<Set<String>>
}

/**
 * The trading state of one fleet, and the state machine that advances it.
 * Persisted; PersistenceContractTest guards its fields.
 */
class AutoTradeAgent(
    val fleetId: String,
    phase: AgentPhase,
    startedAt: Long,
    stagingMarketId: String? = null,
) : Serializable {

    var phase: AgentPhase = phase
        private set

    /** The leg being executed; set in [AgentPhase.TO_SOURCE] and [AgentPhase.TO_DEST]. */
    var leg: PlannedLeg? = null
        private set

    /** Planned legs after [leg]; each starts where the previous one ends. */
    private var queued: MutableList<PlannedLeg> = ArrayList()

    /** Price of the cargo of [leg], all lots together; zero until the purchase. */
    var cargoCost: Float = 0f
        private set

    /**
     * True when [cargoCost] is still owed: the sale books only its profit or loss. False for cargo paid
     * from the player's credits when it was bought: legs carried over from v1, and legs in saves from
     * before v2.1.0, where the field is missing and reads as false.
     */
    private var costOnAccount: Boolean = false

    /** The part of [cargoCost] still tracked on legacy account fields rather than [LotLedger]. */
    val unsettledCost: Float get() = if (!usesLotLedger && costOnAccount) cargoCost else 0f

    /** True once this agent's purchases and migrated in-transit cargo are tracked in [LotLedger]. */
    var usesLotLedger: Boolean = false

    /** True when the agent still owes legacy on-account principal on its current leg (pre-migration). */
    val legacyCostOnAccount: Boolean get() = costOnAccount

    /** Marks this agent as migrated into [LotLedger] without altering its saved legacy fields. */
    fun markLotLedgerMigrated() {
        usesLotLedger = true
    }

    /** Destination of [AgentPhase.STAGING], [AgentPhase.OFFLOADING] or [AgentPhase.RELOCATING]. */
    var targetMarketId: String? = stagingMarketId
        private set

    var idleReason: IdleReason? = null
        private set
    var idleSince: Long = NEVER
        private set
    var lastPlanned: Long = NEVER
        private set
    private var lastReroute: Long = NEVER

    @Transient
    private var lastOpportunityCheck: Long = NEVER

    @Transient
    private var opportunityDropChecked: Boolean = false

    /** Latest search diagnostics when planning failed; cleared once a new plan succeeds. */
    @Transient
    var lastDiagnostics: SearchDiagnostics? = null
        private set

    /** Relocation target while executing an en-route backhaul leg; null for normal legs and older saves. */
    var backhaulTargetId: String? = null
        private set

    /** Trades of the last few days, which still count as claims; see [RECENT_TRADE_DAYS]. */
    private var recentTrades: MutableList<RecentTrade> = ArrayList()

    /** When the fleet set off on [leg]; NEVER when unknown, e.g. for a leg carried over from v1. */
    private var legStartedAt: Long = NEVER
    /** When the fleet announced its idle spell; NEVER once it has bought something since. */
    private var lastIdleNotice: Long = NEVER
    private var recentRelocations: MutableList<String> = ArrayList()

    var startedAt: Long = startedAt
        private set
    var totalProfit: Double = 0.0
        private set
    /** Gross proceeds, including leftover cargo. History alone drops older sales. */
    var blackMarketSales: Double = 0.0
        private set
    var tradesCompleted: Int = 0
        private set
    var bestTrade: TradeHistoryEntry? = null
        private set
    private var madeFirstPurchase: Boolean = false
    private var history: MutableList<TradeHistoryEntry> = ArrayList()

    /** Stable token id for the active auto-trade assignment; null on legacy saves until resumed/started. */
    var orderId: String? = null
    /** Monotonic assignment epoch paired with [orderId] on Nexerelin's AutoTradeTask. */
    var assignmentEpoch: Int = 0
    /** Entity generation token (`groupId|fleetId|epoch`) distinguishing rebuilt task groups. */
    var carrierEpoch: String? = null
    /** Monotonic per-agent trade transaction id used to reject duplicate or re-entrant commits. */
    var nextTxId: Long = 0L
    /** Non-null once an external plugin/write failure leaves outcome unknown; stops auto-retrying. */
    var pausedReason: String? = null

    /** True when this fleet's active auto-trade contract runs unshielded under Extended Mode. */
    var unshieldedContract: Boolean = false

    /** Safe friendly market chosen for post-battle retreat/repair when paused. */
    var retreatMarketId: String? = null

    @Transient
    private var inFlightTxIds: MutableSet<Long>? = null

    @Transient
    private var rejectedDests: MutableMap<String, Long>? = null

    val isPaused: Boolean get() = pausedReason != null

    val tradeHistory: List<TradeHistoryEntry> get() = history

    /**
     * Profit per day over the last [AVERAGE_DAYS] days, or since the fleet started trading when that is
     * more recent. Null in the first [MIN_AVERAGE_DAYS] days and while nothing sold in that time.
     */
    fun averageProfit(clock: GameClock): ProfitRate? {
        // History carried over from v1 can be older than the agent itself.
        val since = minOf(startedAt, history.firstOrNull()?.timestamp ?: startedAt)
        val days = minOf(clock.daysSince(since), AVERAGE_DAYS)
        if (days < MIN_AVERAGE_DAYS) return null
        val counted = history.filter { clock.daysSince(it.timestamp) <= days }
        if (counted.isEmpty()) return null
        return ProfitRate(counted.sumOf { it.profit.toDouble() }.toFloat() / days, Math.round(days))
    }

    /**
     * True when the current leg has taken more than twice its estimate plus [OVERDUE_GRACE_DAYS]:
     * the fleet is probably stuck rather than slow. Legs with no estimate are never overdue.
     */
    fun isOverdue(clock: GameClock): Boolean {
        val l = leg ?: return false
        if (phase != AgentPhase.TO_SOURCE && phase != AgentPhase.TO_DEST) return false
        if (l.estimatedDays <= 0f || legStartedAt == NEVER) return false
        return clock.daysSince(legStartedAt) > l.estimatedDays * 2f + OVERDUE_GRACE_DAYS
    }

    /**
     * Market flow this agent's current leg claims, so other fleets planning now account for its stock
     * and price impact. Queued legs are left unclaimed: they are farther out and may be replanned
     * before the fleet reaches them.
     */
    fun flowClaims(): List<Commitment> = listOfNotNull(commitment())

    /** This fleet's trades whose market impact the game's prices may not show yet. */
    fun recentTrades(clock: GameClock): List<RecentTrade> =
        recentTrades.filter { clock.daysSince(it.timestamp) < RECENT_TRADE_DAYS }

    /** The markets the fleet trades between on its current leg, or moves to; null while it does neither. */
    fun workedMarkets(): Set<String>? = when (phase) {
        AgentPhase.TO_SOURCE, AgentPhase.TO_DEST -> leg?.let { setOf(it.sourceId, it.destId) }
        AgentPhase.RELOCATING -> targetMarketId?.let { setOf(it) }
        else -> null
    }

    /** Budget and market flow this agent's current leg ties up, for coordinating with other fleets. */
    fun commitment(): Commitment? {
        val l = leg ?: return null
        if (phase != AgentPhase.TO_SOURCE && phase != AgentPhase.TO_DEST) return null
        val paid = if (phase == AgentPhase.TO_DEST || cargoCost > 0f) max(cargoCost, 0f) else 0f
        val planned = max(l.buyCost + l.estimatedInsurance.toFloat(), 0f)
        return Commitment(fleetId, l.sourceId, l.destId, l.goods(), planned, paid)
    }

    fun tick(fleet: TradeFleet, ctx: AgentContext) {
        if (fleet.isFleeingOrInBattle()) return
        val paused = pausedReason
        if (paused != null) {
            if (isAutoRecoverablePause(paused) && canResumeFromPause(paused, fleet, ctx)) {
                pausedReason = null
            } else {
                if (!shouldSuppressHold(paused)) {
                    fleet.hold(ctx.markets.nearestAccessible(fleet), Activity.WaitingToPlan)
                }
                return
            }
        }
        when (phase) {
            AgentPhase.STAGING -> stage(fleet, ctx)
            AgentPhase.OFFLOADING -> offload(fleet, ctx)
            AgentPhase.EVALUATING, AgentPhase.IDLE -> evaluate(fleet, ctx)
            AgentPhase.RELOCATING -> relocate(fleet, ctx)
            AgentPhase.TO_SOURCE -> toSource(fleet, ctx)
            AgentPhase.TO_DEST -> toDest(fleet, ctx)
        }
    }

    /** Clears an external-unknown, retreat/repair or stuck-hold pause after player review. */
    fun clearPause() {
        pausedReason = null
        retreatMarketId = null
    }

    /** Acknowledges an external_unknown write without replaying the trade (M11). */
    fun acknowledgeExternalUnknown() {
        if (pausedReason?.startsWith("external_unknown:") == true) {
            pausedReason = null
            if (phase == AgentPhase.TO_DEST && leg == null) {
                phase = AgentPhase.EVALUATING
            }
        }
    }

    /** Synchronizes in-transit leg lots and cargoCost after a surviving-combat write-off (M10). */
    fun applySurvivingCargoLoss(commodityId: String, lostQty: Int, lostCost: Float) {
        if (lostQty <= 0) return
        val current = leg
        if (current != null && phase == AgentPhase.TO_DEST) {
            current.shrinkLot(commodityId, lostQty, lostCost)
            cargoCost = (cargoCost - lostCost.coerceAtLeast(0f)).coerceAtLeast(0f)
            if (current.lots.isEmpty()) {
                leg = null
                queued.clear()
                cargoCost = 0f
                costOnAccount = false
                phase = AgentPhase.EVALUATING
            }
        }
    }

    /** Sets a combat/rebuild/retreat pause managed by the game layer's CombatReconciler. */
    fun setManagedPause(reason: String, retreatMarket: String? = null) {
        pausedReason = reason
        retreatMarketId = retreatMarket
    }

    private fun shouldSuppressHold(reason: String): Boolean =
        reason.startsWith(PAUSE_RETREAT_PREFIX) ||
            reason == PAUSE_NEX_REBUILD ||
            reason == PAUSE_NEX_DISBAND ||
            reason == PAUSE_STOP_PENDING ||
            reason == PAUSE_MISSING_GRACE ||
            reason == PAUSE_IN_BATTLE

    private fun isAutoRecoverablePause(reason: String): Boolean =
        reason == PAUSE_NO_MARKET_FULL_HOLD ||
            reason.startsWith(PAUSE_UNSELLABLE_FULL_HOLD_PREFIX) ||
            reason.startsWith(PAUSE_NO_ACCESSIBLE_DEST_PREFIX) ||
            reason.startsWith(PAUSE_DEST_REJECTED_PREFIX)

    private fun canResumeFromPause(reason: String, fleet: TradeFleet, ctx: AgentContext): Boolean = when {
        reason == PAUSE_NO_MARKET_FULL_HOLD ->
            !fleet.cargoFull() || !hasOffloadableOrTrackedFuel(fleet, ctx) || ctx.markets.nearestAccessible(fleet) != null
        reason.startsWith(PAUSE_UNSELLABLE_FULL_HOLD_PREFIX) -> {
            val pausedMarket = reason.removePrefix(PAUSE_UNSELLABLE_FULL_HOLD_PREFIX).substringBefore('|')
            val pausedBlack = reason.substringAfter("|bm=", missingDelimiterValue = "") == "1"
            !fleet.cargoFull() ||
                !hasOffloadableOrTrackedFuel(fleet, ctx) ||
                ctx.allowBlackMarkets != pausedBlack ||
                ctx.markets.nearestAccessible(fleet).let { it != null && it != pausedMarket }
        }
        reason.startsWith(PAUSE_NO_ACCESSIBLE_DEST_PREFIX) || reason.startsWith(PAUSE_DEST_REJECTED_PREFIX) -> {
            val prefix = if (reason.startsWith(PAUSE_DEST_REJECTED_PREFIX)) PAUSE_DEST_REJECTED_PREFIX else PAUSE_NO_ACCESSIBLE_DEST_PREFIX
            val rest = reason.removePrefix(prefix)
            val destId = rest.substringBefore('|')
            val pausedBlack = rest.substringAfter("|bm=", missingDelimiterValue = "") == "1"
            val pausedCount = rest.substringAfter("|n=", missingDelimiterValue = "-1").toIntOrNull() ?: -1
            (prefix == PAUSE_NO_ACCESSIBLE_DEST_PREFIX && ctx.markets.isAccessible(destId) && !ctx.markets.isBlockaded(destId)) ||
                ctx.allowBlackMarkets != pausedBlack ||
                (pausedCount >= 0 && ctx.markets.snapshot().size != pausedCount) ||
                (prefix == PAUSE_DEST_REJECTED_PREFIX && activeRejectedDests(ctx.clock).none { it == destId })
        }
        else -> false
    }

    private fun allocateTxId(): Long {
        nextTxId += 1L
        return nextTxId
    }

    /** Order-, entity-generation- and sequence-scoped deduplication key (M03). */
    private fun formatTxKey(txId: Long): String {
        val oid = orderId ?: "trade_$fleetId"
        val epoch = carrierEpoch ?: fleetId
        return "$oid|$epoch|$txId"
    }

    private fun activeRejectedDests(clock: GameClock): Set<String> {
        val map = rejectedDests ?: return emptySet()
        map.entries.removeAll { clock.daysSinceOrInfinity(it.value) >= REJECTED_DEST_COOLDOWN_DAYS }
        return map.keys.toSet()
    }

    private fun markDestRejected(marketId: String, clock: GameClock) {
        val map = rejectedDests ?: HashMap<String, Long>().also { rejectedDests = it }
        map[marketId] = clock.now()
    }

    private fun trackedFuelLots(fleet: TradeFleet, ctx: AgentContext): Map<String, Int> {
        val lotBook = ctx.ledger.lotLedger() ?: return emptyMap()
        val openLots = lotBook.openFor(fleetId)
        if (openLots.isEmpty()) return emptyMap()
        val fuelIds = ctx.markets.commodities().filter { it.storedAsFuel }.map { it.id }.toSet()
        if (fuelIds.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, Int>()
        for (lot in openLots) {
            if (lot.commodityId !in fuelIds) continue
            val aboard = fleet.quantityOf(lot.commodityId).toInt().coerceAtLeast(0)
            if (aboard <= 0) continue
            val used = out[lot.commodityId] ?: 0
            val take = min(lot.qtyOpen, (aboard - used).coerceAtLeast(0))
            if (take > 0) out[lot.commodityId] = used + take
        }
        return out
    }

    private fun hasOffloadableOrTrackedFuel(fleet: TradeFleet, ctx: AgentContext): Boolean =
        fleet.hasCargoToOffload() || trackedFuelLots(fleet, ctx).isNotEmpty()

    private fun activeTxIds(): MutableSet<Long> = inFlightTxIds ?: LinkedHashSet<Long>().also { inFlightTxIds = it }

    private fun pause(fleet: TradeFleet, ctx: AgentContext, reason: String) {
        if (pausedReason == reason) return
        pausedReason = reason
        runCatching { ctx.events.emit(fleet, AgentEvent.Paused(reason)) }
    }

    // --- Phases --------------------------------------------------------------------------------

    private fun stage(fleet: TradeFleet, ctx: AgentContext) {
        val target = targetMarketId
        if (target == null || !ctx.markets.isAccessible(target)) {
            enter(AgentPhase.OFFLOADING, target = null)
            return
        }
        if (fleet.isAt(target)) {
            enter(AgentPhase.OFFLOADING, target = null)
            offload(fleet, ctx)
        } else {
            fleet.travelTo(target, Activity.Staging(target))
        }
    }

    private fun offload(fleet: TradeFleet, ctx: AgentContext) {
        val fuelLots = trackedFuelLots(fleet, ctx)
        if (!fleet.hasCargoToOffload() && fuelLots.isEmpty()) {
            enter(AgentPhase.EVALUATING, target = null)
            return
        }
        val market = targetMarketId?.takeIf { ctx.markets.isAccessible(it) && !ctx.markets.isBlockaded(it) }
            ?: ctx.markets.nearestAccessible(fleet)?.takeIf { !ctx.markets.isBlockaded(it) }
        if (market == null) {
            if (fleet.cargoFull()) {
                pause(fleet, ctx, PAUSE_NO_MARKET_FULL_HOLD)
                return
            }
            enter(AgentPhase.EVALUATING, target = null)
            return
        }
        targetMarketId = market
        if (!fleet.isAt(market)) {
            fleet.travelTo(market, Activity.Offloading(market))
            return
        }
        val txId = allocateTxId()
        val txKey = formatTxKey(txId)
        val periodId = ctx.ledger.currentPeriodId()
        val lotBook = ctx.ledger.lotLedger()
        var committed = false
        var committedSales: List<CommodityTrade> = emptyList()
        val result = ctx.markets.offloadResultWithKey(
            fleet = fleet,
            marketId = market,
            allowBlackMarkets = ctx.allowBlackMarkets,
            txId = txId,
            txKey = txKey,
            trackedFuelLots = fuelLots,
        ) { offloaded ->
            val lotSnap = lotBook?.snapshotOpenState()
            val prevBlack = blackMarketSales
            val prevPhase = phase
            val prevTarget = targetMarketId
            val prevPause = pausedReason
            try {
                val sales = offloaded.sales
                if (sales.isNotEmpty()) {
                    var unmatchedRev = 0L
                    var unmatchedBlack = 0L
                    val grouped = LinkedHashMap<LotGroupKey, Pair<Long, Long>>()
                    val blackGrouped = HashMap<LotGroupKey, Long>()
                    for (sale in sales) {
                        val saleRev = Math.round(sale.credits).toLong().coerceAtLeast(0L)
                        val qtyInt = Math.round(sale.quantity).toAtLeastZero()
                        if (lotBook != null && qtyInt > 0 && lotBook.hasOpenFor(fleetId)) {
                            val slices = lotBook.consume(fleetId, sale.commodityId, qtyInt)
                            val matchedQty = slices.sumOf { it.quantity }
                            if (matchedQty > 0) {
                                val matchedRev = if (matchedQty >= qtyInt) saleRev else Math.round(saleRev.toDouble() * matchedQty / qtyInt).coerceIn(0L, saleRev)
                                val revShares = LotBasis.allocateCosts(slices.map { it.quantity.toDouble() }, matchedRev)
                                slices.forEachIndexed { idx, slice ->
                                    val key = LotGroupKey(slice.basis.orderId, slice.basis.fundingKind, sale.blackMarket, periodId)
                                    val prev = grouped[key] ?: (0L to 0L)
                                    grouped[key] = (prev.first + slice.cost) to (prev.second + revShares[idx])
                                    if (sale.blackMarket) blackGrouped.merge(key, revShares[idx]) { a, b -> a + b }
                                }
                                val extraRev = saleRev - matchedRev
                                if (extraRev > 0L) {
                                    unmatchedRev += extraRev
                                    if (sale.blackMarket) unmatchedBlack += extraRev
                                }
                                continue
                            }
                        }
                        unmatchedRev += saleRev
                        if (sale.blackMarket) unmatchedBlack += saleRev
                    }
                    for ((key, totals) in grouped) {
                        ctx.ledger.settleSaleGroup(fleetId, key, totals.first, totals.second, blackGrouped[key] ?: 0L)
                    }
                    if (unmatchedRev > 0L) {
                        ctx.ledger.bookOffload(fleetId, unmatchedRev.toFloat(), unmatchedBlack.toFloat())
                    }
                    blackMarketSales += sales.filter { it.blackMarket }.sumOf { Math.round(it.credits).toLong() }.toFloat()
                    committedSales = sales
                }
                // Cargo transferred into authorized local storage exits auto-trade accounting (M02).
                for ((commodityId, qty) in offloaded.stored) {
                    val qtyInt = Math.round(qty).toAtLeastZero()
                    if (qtyInt > 0 && lotBook != null && lotBook.hasOpenFor(fleetId)) {
                        ctx.ledger.transferCargoOut(fleetId, commodityId, qtyInt)
                    }
                }
                if (offloaded.submitResult == TradeSubmitResult.EXTERNAL_UNKNOWN) {
                    pausedReason = "external_unknown:offload:tx=$txKey:market=$market"
                } else if (offloaded.submitResult == TradeSubmitResult.REJECTED) {
                    // Keep phase in OFFLOADING when sales failed (stored cargo already exited LotLedger).
                } else if (sales.isEmpty() && offloaded.stored.isEmpty() && fleet.cargoFull() && hasOffloadableOrTrackedFuel(fleet, ctx)) {
                    pausedReason = "$PAUSE_UNSELLABLE_FULL_HOLD_PREFIX$market|bm=${if (ctx.allowBlackMarkets) 1 else 0}"
                } else {
                    enter(AgentPhase.EVALUATING, target = null)
                }
                committed = true
            } catch (t: Throwable) {
                if (lotSnap != null) lotBook.restoreOpenState(lotSnap)
                blackMarketSales = prevBlack
                phase = prevPhase
                targetMarketId = prevTarget
                pausedReason = prevPause
                throw t
            }
        }
        if (!committed) return
        if (committedSales.isNotEmpty()) {
            val black = committedSales.filter { it.blackMarket }
            val revenue = committedSales.sumOf { Math.round(it.credits).toLong() }.toFloat()
            runCatching { ctx.events.emit(fleet, AgentEvent.Offloaded(market, revenue, black.map { it.commodityId })) }
        }
        if (result.submitResult == TradeSubmitResult.EXTERNAL_UNKNOWN) {
            runCatching { ctx.events.emit(fleet, AgentEvent.Paused("external_unknown:offload:tx=$txKey:market=$market")) }
        } else if (pausedReason?.startsWith(PAUSE_UNSELLABLE_FULL_HOLD_PREFIX) == true) {
            runCatching { ctx.events.emit(fleet, AgentEvent.Paused(pausedReason!!)) }
        }
    }

    private fun Int.toAtLeastZero(): Int = if (this < 0) 0 else this

    private fun evaluate(fleet: TradeFleet, ctx: AgentContext) {
        if (fleet.cargoFull() && fleet.hasCargoToOffload()) {
            enter(AgentPhase.OFFLOADING, target = null)
            return
        }
        if (ctx.windDown) {
            fleet.hold(ctx.markets.nearestAccessible(fleet), Activity.WaitingToPlan)
            return
        }
        if (phase == AgentPhase.IDLE && shouldRelocate(fleet, ctx)) {
            startRelocation(fleet, ctx)
            return
        }
        if (!ctx.coordinator.mayPlan(this)) {
            if (phase == AgentPhase.EVALUATING) fleet.hold(ctx.markets.nearestAccessible(fleet), Activity.WaitingToPlan)
            return
        }
        lastPlanned = ctx.clock.now()
        lastDiagnostics = null

        val markets = ctx.markets.snapshot()
        if (markets.size < 2) {
            becomeIdle(fleet, ctx, IdleReason.NO_MARKETS)
            return
        }
        val budget = ctx.coordinator.budgetFor(fleetId)
        val share = ctx.coordinator.planningBudgetFor(fleetId)
        val shadowPrice = ctx.coordinator.budgetShadowPrice(fleetId)
        val flow = ctx.coordinator.flowFor(fleetId)
        val cachedPrices = CachingPriceModel(ctx.markets.prices())
        val travel = ctx.markets.travelFor(fleet)
        val baseSearch = newSearch(fleet, ctx, prices = cachedPrices, travel = travel)
        val firstHopSearch = if (shadowPrice > 0f) newSearch(fleet, ctx, shadowPrice, cachedPrices, travel) else baseSearch
        // Three-step ladder: drop the shadow price before widening the soft fair-share, so a low-ROI
        // route that fits the share does not take the whole pool away from waiting fleets.
        var lastAttemptDiag = SearchDiagnostics()
        val plan = plan(firstHopSearch, baseSearch, ctx, share, flow, lastAttemptDiag)
            ?: (if (shadowPrice > 0f) {
                SearchDiagnostics().also { lastAttemptDiag = it }.let { diag ->
                    plan(baseSearch, baseSearch, ctx, share, flow, diag)
                }
            } else null)
            ?: (if (share < budget) {
                SearchDiagnostics().also { lastAttemptDiag = it }.let { diag ->
                    plan(baseSearch, baseSearch, ctx, budget, flow, diag)
                }
            } else null)
        if (plan != null) {
            lastDiagnostics = null
            startPlan(fleet, ctx, plan)
            return
        }
        lastDiagnostics = lastAttemptDiag
        ctx.diagnosticsLog(fleet, lastAttemptDiag)
        val unconstrained = ctx.coordinator.unconstrainedBudget()
        becomeIdle(fleet, ctx, diagnoseIdle(baseSearch, ctx, budget, unconstrained, flow))
    }

    private fun diagnoseIdle(
        search: RouteSearch,
        ctx: AgentContext,
        budget: Float,
        unconstrained: Float,
        flow: FlowUsage,
    ): IdleReason {
        val budgetTight = budget < unconstrained
        val flowTight = flow.hasClaims()
        if (!budgetTight && !flowTight) return IdleReason.NO_ROUTE
        val planning = ctx.settings.planning
        val width = max(planning.beamWidth.coerceAtLeast(1) * planning.candidatesPerHop.coerceAtLeast(1), planning.candidatesPerHop.coerceAtLeast(1))
        val withoutBudgetLimit = budgetTight && search.hasCandidate(SearchOrigin.Fleet, unconstrained, flow, width)
        val withoutFlowClaims = flowTight && search.hasCandidate(SearchOrigin.Fleet, budget, FlowUsage(), width)
        return when {
            withoutBudgetLimit && withoutFlowClaims -> IdleReason.CLAIMED_BY_OTHERS
            withoutBudgetLimit -> IdleReason.BUDGET_CLAIMED
            withoutFlowClaims -> IdleReason.MARKET_CLAIMED
            budgetTight && flowTight && search.hasCandidate(SearchOrigin.Fleet, unconstrained, FlowUsage(), width) ->
                IdleReason.CLAIMED_BY_OTHERS
            else -> IdleReason.NO_ROUTE
        }
    }

    private fun relocate(fleet: TradeFleet, ctx: AgentContext) {
        val target = targetMarketId
        if (target == null || !ctx.markets.isAccessible(target) || fleet.isAt(target)) {
            idleSince = NEVER
            enter(AgentPhase.EVALUATING, target = null)
            return
        }
        fleet.travelTo(target, Activity.Relocating(target))
    }

    /**
     * Checks the leg on the way to its source and buys on arrival. Lots whose live remaining profit no longer
     * clears the relaxed execution guard are dropped; the fleet replans when no viable cargo remains.
     */
    private fun toSource(fleet: TradeFleet, ctx: AgentContext) {
        val l = leg ?: return enter(AgentPhase.EVALUATING, target = null)
        val m = ctx.markets
        val sourceBlock = theinvisiblehand.core.logistics.FleetDutyRules.preFlightBlock(
            tradeable = m.isAccessible(l.sourceId),
            blockaded = m.isBlockaded(l.sourceId),
            inBattle = false,
            isFleeing = false,
            canFit = true,
        )
        val destBlock = theinvisiblehand.core.logistics.FleetDutyRules.preFlightBlock(
            tradeable = m.isAccessible(l.destId),
            blockaded = m.isBlockaded(l.destId),
            inBattle = false,
            isFleeing = false,
            canFit = true,
        )
        if (sourceBlock != null || destBlock != null) {
            val why = if (sourceBlock == theinvisiblehand.core.logistics.PreFlightBlock.BLOCKADED ||
                destBlock == theinvisiblehand.core.logistics.PreFlightBlock.BLOCKADED
            ) "market blockaded" else "market became inaccessible"
            return replan(fleet, ctx, why)
        }
        val arrived = fleet.isAt(l.sourceId)
        if (arrived) m.refresh(l.sourceId, l.commodities(), ctx.allowBlackMarkets)
        val offered = l.lots.mapNotNull { stillOffered(ctx, l, it, arrived) }
        if (offered.isEmpty()) return replan(fleet, ctx, "goods no longer offered or wanted")

        val travel = m.travelFor(fleet)
        val toSourceDays = if (arrived) 0f else travel.daysFromFleet(l.sourceId)
        val toSourceLy = if (arrived) 0f else travel.lyFromFleet(l.sourceId)
        val remainingDays = max(travel.days(l.sourceId, l.destId) + toSourceDays, 1f)
        val remainingLy = travel.ly(l.sourceId, l.destId) + toSourceLy
        val remainingFuel = fleet.logistics().fuelPerLy * remainingLy * m.unitCosts().fuel

        val searchSettings = ctx.settings.search
        val minMarginShare = searchSettings.minMarginPerDay * remainingDays * EXECUTION_MARGIN_FACTOR
        val minPriceMargin = searchSettings.priceTradeMinMargin * EXECUTION_MARGIN_FACTOR
        val prices = m.prices()
        val surviving = offered.mapNotNull { entry ->
            val lot = entry.lot
            val buyPrice = prices.buyTotal(l.sourceId, lot.commodityId, lot.quantity)
            val sellRev = prices.sellTotal(l.destId, lot.commodityId, lot.quantity)
            val margin = sellRev - buyPrice
            if (margin <= 0f) return@mapNotNull null
            if (margin < buyPrice * minMarginShare) return@mapNotNull null
            if (entry.isPriceTrade && margin < buyPrice * minPriceMargin) return@mapNotNull null
            Triple(lot, buyPrice, sellRev)
        }
        val totalBuy = surviving.sumOf { it.second.toDouble() }.toFloat()
        val totalSell = surviving.sumOf { it.third.toDouble() }.toFloat()
        val insurancePremium = quoteLegInsurance(
            fleet = fleet,
            ctx = ctx,
            destId = l.destId,
            insuredValue = totalBuy.toDouble(),
            lots = surviving.map { it.first },
            ly = travel.ly(l.sourceId, l.destId),
        )
        val liveNet = totalSell - totalBuy - remainingFuel - insurancePremium.toFloat()
        val backhaulTarget = backhaulTargetId
        val liveOk = if (backhaulTarget != null) {
            val directLy = if (m.isAccessible(backhaulTarget)) travel.lyFromFleet(backhaulTarget) else Float.POSITIVE_INFINITY
            if (directLy.isFinite() && directLy < RouteSearch.UNREACHABLE_LY) {
                val directFuel = fleet.logistics().fuelPerLy * directLy * m.unitCosts().fuel
                totalSell - totalBuy - insurancePremium.toFloat() - (remainingFuel - directFuel) > 0f
            } else {
                liveNet > 0f
            }
        } else {
            val minLivePerDay = searchSettings.minProfitPerDay * EXECUTION_MARGIN_FACTOR
            liveNet > 0f && (minLivePerDay <= 0f || liveNet / remainingDays >= minLivePerDay)
        }
        if (surviving.isEmpty() || !liveOk) {
            return replan(fleet, ctx, "buy price rose above plan")
        }
        if (totalBuy + insurancePremium.toFloat() > ctx.coordinator.budgetFor(fleetId)) {
            return replan(fleet, ctx, "purchase exceeds trade budget")
        }
        val purchases = surviving.map { it.first to it.second }

        if (!arrived) return fleet.travelTo(l.sourceId, Activity.Buying(l.commodities(), l.sourceId))
        // Less room than planned, e.g. after losing a ship: the game dumps whatever does not fit.
        if (!fits(fleet, ctx, purchases.map { it.first })) return replan(fleet, ctx, "less room in the hold than planned")
        buy(fleet, ctx, l, purchases, insurancePremium)
    }

    /** Buys each lot of [purchases] at its price using prepaid integer credits and opens [LotBasis] entries. */
    private fun buy(
        fleet: TradeFleet,
        ctx: AgentContext,
        l: PlannedLeg,
        purchases: List<Pair<PlannedLot, Float>>,
        insurancePremium: Long,
    ) {
        if (purchases.any { !it.second.isFinite() || it.second < 0f }) {
            return replan(fleet, ctx, "invalid purchase price")
        }
        val now = ctx.clock.now()
        val txId = allocateTxId()
        val txKey = formatTxKey(txId)
        val active = activeTxIds()
        if (!active.add(txId)) return
        val rawTotal = purchases.sumOf { it.second.toDouble() }
        if (!rawTotal.isFinite() || rawTotal < 0.0) {
            active.remove(txId)
            return replan(fleet, ctx, "invalid purchase price")
        }
        val totalCostLong = Math.round(rawTotal)
        val premium = if (ctx.markets.isExtendedMode()) 0L else insurancePremium.coerceAtLeast(0L)
        val allocatedLongs = LotBasis.allocateCosts(purchases.map { it.second.toDouble() }, totalCostLong)
        val lotBook = ctx.ledger.lotLedger()
        val useLots = lotBook != null
        val prepayTotal = if (useLots) (totalCostLong + premium).toFloat() else 0f
        val trades = purchases.mapIndexed { idx, (lot, _) ->
            CommodityTrade(l.sourceId, lot.commodityId, lot.quantity.toFloat(), allocatedLongs[idx].toFloat(), sale = false, blackMarket = lot.blackMarketBuy)
        }
        var committedCurrent: PlannedLeg? = null
        var committedCost = 0f
        var committedGoods: List<Goods> = emptyList()
        var firstOfRun = false
        val result = try {
            ctx.markets.tradeResultWithKey(fleet, trades, txId, txKey, prepayAmount = prepayTotal) {
                val prevUnshielded = unshieldedContract
                val prevUsesLots = usesLotLedger
                val prevCostOnAccount = costOnAccount
                val prevLeg = leg
                val prevCargoCost = cargoCost
                val prevLastIdleNotice = lastIdleNotice
                val prevOppChecked = opportunityDropChecked
                val prevMadeFirst = madeFirstPurchase
                val prevBackhaul = backhaulTargetId
                val prevPhase = phase
                val prevRecent = ArrayList(recentTrades)
                val lotSnap = lotBook?.snapshotOpenState()
                try {
                    val bought = purchases.mapIndexed { idx, (lot, _) ->
                        remember(ctx, RecentTrade(l.sourceId, lot.commodityId, lot.quantity, sale = false, timestamp = now))
                        lot.copy(buyCost = allocatedLongs[idx].toFloat())
                    }
                    val expectedRevenue = runCatching {
                        val prices = ctx.markets.prices()
                        bought.sumOf { prices.sellTotal(l.destId, it.commodityId, it.quantity).toDouble() }.toFloat()
                    }.getOrDefault(l.expectedRevenue)
                    val current = l.withLots(bought, expectedRevenue = expectedRevenue).also {
                        it.insurancePaid = premium
                        it.estimatedInsurance = 0L
                        it.insuranceValueBase = totalCostLong.toDouble()
                        it.unshieldedContract = ctx.markets.isExtendedMode()
                    }
                    unshieldedContract = current.unshieldedContract
                    if (lotBook != null) {
                        val serial = lotBook.nextLegSerial()
                        val stableOrderId = orderId ?: "trade_$fleetId"
                        val stableGroupId = carrierEpoch?.substringBefore('|')
                        val receiptId = "tx_$txKey"
                        lotBook.add(
                            bought.mapIndexed { idx, lot ->
                                LotBasis(
                                    orderId = stableOrderId,
                                    legSerial = serial,
                                    receiptId = receiptId,
                                    commodityId = lot.commodityId,
                                    qtyOriginal = lot.quantity,
                                    costOriginal = allocatedLongs[idx],
                                    fundingKind = FundingKind.PREPAID_MONTHLY,
                                    carrierEpoch = carrierEpoch,
                                    fleetId = fleetId,
                                    groupId = stableGroupId,
                                )
                            },
                        )
                        usesLotLedger = true
                        costOnAccount = false
                    } else {
                        costOnAccount = true
                    }
                    if (premium > 0L) ctx.ledger.recordFeePaid(fleetId, premium)
                    leg = current
                    cargoCost = totalCostLong.toFloat()
                    lastIdleNotice = NEVER
                    opportunityDropChecked = false
                    firstOfRun = !madeFirstPurchase
                    madeFirstPurchase = true
                    backhaulTargetId = null
                    phase = AgentPhase.TO_DEST
                    committedCurrent = current
                    committedCost = totalCostLong.toFloat()
                    committedGoods = bought.map { Goods(it.commodityId, it.quantity, it.blackMarketBuy) }
                } catch (t: Throwable) {
                    if (lotSnap != null) lotBook.restoreOpenState(lotSnap)
                    unshieldedContract = prevUnshielded
                    usesLotLedger = prevUsesLots
                    costOnAccount = prevCostOnAccount
                    leg = prevLeg
                    cargoCost = prevCargoCost
                    lastIdleNotice = prevLastIdleNotice
                    opportunityDropChecked = prevOppChecked
                    madeFirstPurchase = prevMadeFirst
                    backhaulTargetId = prevBackhaul
                    phase = prevPhase
                    recentTrades = prevRecent
                    committedCurrent = null
                    throw t
                }
            }
        } finally {
            active.remove(txId)
        }
        when (result) {
            TradeSubmitResult.REJECTED -> return replan(fleet, ctx, "stock changed during purchase")
            TradeSubmitResult.EXTERNAL_UNKNOWN -> {
                pause(fleet, ctx, "external_unknown:buy:tx=$txKey:market=${l.sourceId}:amount=$totalCostLong")
                return
            }
            TradeSubmitResult.COMMITTED -> Unit
        }
        val current = committedCurrent ?: return
        runCatching { ctx.events.emit(fleet, AgentEvent.Bought(l.sourceId, committedGoods, committedCost, firstOfRun = firstOfRun)) }
        runCatching { fleet.travelTo(l.destId, Activity.Selling(current.commodities(), l.sourceId, l.destId)) }
    }

    private fun toDest(fleet: TradeFleet, ctx: AgentContext) {
        val l = leg ?: return enter(AgentPhase.EVALUATING, target = null)
        val held = heldGoods(fleet, l)
        if (held.isEmpty()) return cargoLost(fleet, ctx)

        if (!ctx.markets.isAccessible(l.destId) || ctx.markets.isBlockaded(l.destId)) {
            if (!reroute(fleet, ctx, if (ctx.markets.isBlockaded(l.destId)) "destination blockaded" else "destination became inaccessible")) {
                return replan(fleet, ctx, "no market to sell at")
            }
            return
        }
        val arrived = fleet.isAt(l.destId)
        if (arrived) ctx.markets.refresh(l.destId, held.keys.toList(), ctx.allowBlackMarkets || l.lots.any { it.blackMarketSale })
        val prices = ctx.markets.prices()
        val sales = l.lots.mapNotNull { lot ->
            val quantity = held[lot.commodityId] ?: return@mapNotNull null
            val quote = ctx.markets.liveQuoteFor(l.destId, lot.commodityId, ctx.allowBlackMarkets || lot.blackMarketSale, forSale = true)
                ?: return@mapNotNull null
            val revenue = prices.sellTotal(l.destId, lot.commodityId, quantity)
            if (revenue > 0f) Sale(lot, quantity, revenue, costOf(l, lot, quantity), quote.blackMarket) else null
        }
        val revenue = sales.sumOf { it.revenue.toDouble() }.toFloat()
        if (isSignificantLoss(revenue, heldCost(l, held)) && reroute(fleet, ctx, "sale would lose money", currentRevenue = revenue)) return
        if (!arrived && shouldCheckOpportunity(ctx, l, revenue)) {
            lastOpportunityCheck = ctx.clock.now()
            if (reroute(fleet, ctx, "better market found", currentRevenue = revenue, opportunistic = true)) return
        }

        if (arrived) sell(fleet, ctx, l, sales, revenue)
        else fleet.travelTo(l.destId, Activity.Selling(l.commodities(), l.sourceId, l.destId))
    }

    private fun shouldCheckOpportunity(ctx: AgentContext, l: PlannedLeg, currentRevenue: Float): Boolean {
        if (ctx.clock.daysSinceOrInfinity(lastReroute) < REROUTE_COOLDOWN_DAYS) return false
        val dropped = l.expectedRevenue > 0f && currentRevenue < l.expectedRevenue * OPPORTUNITY_DROP_RATIO
        if (dropped && !opportunityDropChecked) {
            opportunityDropChecked = true
            return true
        }
        return ctx.clock.daysSinceOrInfinity(lastOpportunityCheck) >= OPPORTUNITY_CHECK_DAYS
    }

    /**
     * Sells every lot the destination buys. Goods missing from the hold are charged as lost, at their share of
     * the lot's cost. A lot that does not sell at all stays aboard as the player's, charged at its cost.
     */
    private fun sell(fleet: TradeFleet, ctx: AgentContext, l: PlannedLeg, sales: List<Sale>, revenue: Float) {
        val now = ctx.clock.now()
        val held = heldGoods(fleet, l)
        if (sales.isEmpty()) {
            markDestRejected(l.destId, ctx.clock)
            val excluded = activeRejectedDests(ctx.clock) + l.destId
            if (!reroute(fleet, ctx, "destination buys none of the cargo", excludeExtra = excluded)) {
                val count = ctx.markets.snapshot().size
                pause(fleet, ctx, "$PAUSE_DEST_REJECTED_PREFIX${l.destId}|bm=${if (ctx.allowBlackMarkets) 1 else 0}|n=$count")
            }
            return
        }
        val allowBlack = ctx.allowBlackMarkets || l.lots.any { it.blackMarketSale }
        val attempt = submitSellAttempt(fleet, ctx, l, held, sales, now)
        if (attempt.result == TradeSubmitResult.REJECTED) {
            // Re-validate channel legality and retry only a strictly changed legal subset once; otherwise reroute/pause (M06).
            ctx.markets.refresh(l.destId, held.keys.toList(), allowBlack)
            val prices = ctx.markets.prices()
            val refreshedSales = l.lots.mapNotNull { lot ->
                val qty = held[lot.commodityId] ?: return@mapNotNull null
                val quote = ctx.markets.liveQuoteFor(l.destId, lot.commodityId, allowBlack, forSale = true)
                    ?: return@mapNotNull null
                val rev = prices.sellTotal(l.destId, lot.commodityId, qty)
                if (rev > 0f) Sale(lot, qty, rev, costOf(l, lot, qty), quote.blackMarket) else null
            }
            val origSig = sales.map { Triple(it.lot.commodityId, it.quantity, it.blackMarket) }.toSet()
            val newSig = refreshedSales.map { Triple(it.lot.commodityId, it.quantity, it.blackMarket) }.toSet()
            if (refreshedSales.isNotEmpty() && newSig != origSig) {
                val retry = submitSellAttempt(fleet, ctx, l, held, refreshedSales, now)
                if (retry.result != TradeSubmitResult.REJECTED) {
                    finishSell(fleet, ctx, l, retry)
                    return
                }
            }
            markDestRejected(l.destId, ctx.clock)
            val excluded = activeRejectedDests(ctx.clock) + l.destId
            if (!reroute(fleet, ctx, "destination rejected sale", excludeExtra = excluded)) {
                val count = ctx.markets.snapshot().size
                pause(fleet, ctx, "$PAUSE_DEST_REJECTED_PREFIX${l.destId}|bm=${if (ctx.allowBlackMarkets) 1 else 0}|n=$count")
            }
            return
        }
        finishSell(fleet, ctx, l, attempt)
    }

    private class SellAttemptOutcome(
        val txKey: String,
        val result: TradeSubmitResult,
        val committed: Boolean,
        val sales: List<Sale>,
        val lost: List<Pair<PlannedLot, Int>>,
        val totalRevLong: Long,
        val eventSoldCost: Float,
        val eventLostCost: Float,
        val eventRefunded: Float,
        val eventAbsorbedLoss: Float,
        val eventBooked: Boolean,
        val eventPrepaid: Boolean,
        val eventLostBooked: Boolean,
        val eventLostPrepaid: Boolean,
        val priorCargoCost: Float,
        val nextQueued: PlannedLeg?,
    )

    private fun submitSellAttempt(
        fleet: TradeFleet,
        ctx: AgentContext,
        l: PlannedLeg,
        held: Map<String, Int>,
        sales: List<Sale>,
        now: Long,
    ): SellAttemptOutcome {
        val txId = allocateTxId()
        val txKey = formatTxKey(txId)
        val active = activeTxIds()
        if (!active.add(txId)) {
            return SellAttemptOutcome(txKey, TradeSubmitResult.REJECTED, false, sales, emptyList(), 0L, 0f, 0f, 0f, 0f, false, false, false, false, cargoCost, null)
        }
        val trades = sales.map {
            CommodityTrade(l.destId, it.lot.commodityId, it.quantity.toFloat(), Math.round(it.revenue).toFloat(), sale = true, blackMarket = it.blackMarket)
        }
        val blackSales = sales.filter { it.blackMarket }.sumOf { Math.round(it.revenue).toLong() }.toFloat()
        val soldCost = sales.sumOf { it.cost.toDouble() }.toFloat()
        val unsold = l.lots.filter { lot -> sales.none { it.lot === lot } }
        val unsoldCost = unsold.sumOf { costOf(l, it, held[it.commodityId] ?: 0).toDouble() }.toFloat()
        val lost = l.lots.mapNotNull { lot -> (lot.quantity - (held[lot.commodityId] ?: 0)).takeIf { it > 0 }?.let { lot to it } }
        val lostCost = lost.sumOf { (lot, quantity) -> costOf(l, lot, quantity).toDouble() }.toFloat()
        val booked = costOnAccount
        val priorCargoCost = cargoCost
        val lotBook = ctx.ledger.lotLedger()
        val useLots = usesLotLedger && lotBook != null
        val nextQueued = queued.firstOrNull()?.takeIf { it.sourceId == l.destId && !ctx.windDown }
        var committed = false
        var eventSoldCost = soldCost
        var eventLostCost = lostCost
        var eventRefunded = 0f
        var eventAbsorbedLoss = 0f
        var eventBooked = booked
        var eventPrepaid = false
        var eventLostBooked = booked
        var eventLostPrepaid = false
        val totalRevLong = sales.sumOf { Math.round(it.revenue).toLong() }
        val result = try {
            ctx.markets.tradeResultWithKey(fleet, trades, txId, txKey) {
                val lotSnap = lotBook?.snapshotOpenState()
                val prevBlack = blackMarketSales
                val prevCargoCost = cargoCost
                val prevCostOnAccount = costOnAccount
                val prevOppChecked = opportunityDropChecked
                val prevLeg = leg
                val prevQueued = ArrayList(queued)
                val prevPhase = phase
                val prevRecent = ArrayList(recentTrades)
                val prevHistory = ArrayList(history)
                val prevTradesCompleted = tradesCompleted
                val prevTotalProfit = totalProfit
                val prevBestTrade = bestTrade
                try {
                    // Keep history on the same posted credits and FIFO costs as the monthly report.
                    val postedCosts = if (useLots) LongArray(sales.size) else null
                    if (postedCosts != null) {
                        val periodId = ctx.ledger.currentPeriodId()
                        val grouped = LinkedHashMap<LotGroupKey, Pair<Long, Long>>()
                        val blackGrouped = HashMap<LotGroupKey, Long>()
                        var unmatchedRev = 0L
                        var unmatchedBlack = 0L
                        var consumedSoldCost = 0L
                        for ((index, sale) in sales.withIndex()) {
                            val saleRev = Math.round(sale.revenue).toLong().coerceAtLeast(0L)
                            val slices = lotBook!!.consume(fleetId, sale.lot.commodityId, sale.quantity)
                            val matchedQty = slices.sumOf { it.quantity }
                            if (matchedQty > 0) {
                                val matchedRev = if (matchedQty >= sale.quantity) saleRev else Math.round(saleRev.toDouble() * matchedQty / sale.quantity).coerceIn(0L, saleRev)
                                val revShares = LotBasis.allocateCosts(slices.map { it.quantity.toDouble() }, matchedRev)
                                slices.forEachIndexed { idx, slice ->
                                    postedCosts[index] += slice.cost
                                    consumedSoldCost += slice.cost
                                    val key = LotGroupKey(slice.basis.orderId, slice.basis.fundingKind, sale.blackMarket, periodId)
                                    val prev = grouped[key] ?: (0L to 0L)
                                    grouped[key] = (prev.first + slice.cost) to (prev.second + revShares[idx])
                                    if (sale.blackMarket) blackGrouped.merge(key, revShares[idx]) { a, b -> a + b }
                                }
                                val extraRev = saleRev - matchedRev
                                if (extraRev > 0L) {
                                    unmatchedRev += extraRev
                                    if (sale.blackMarket) unmatchedBlack += extraRev
                                }
                            } else {
                                unmatchedRev += saleRev
                                if (sale.blackMarket) unmatchedBlack += saleRev
                            }
                        }
                        var anyMonthly = false
                        var anyPrepaid = false
                        var refundedSum = 0L
                        var absorbedSum = 0L
                        for ((key, totals) in grouped) {
                            val settlement = ctx.ledger.settleSaleGroup(fleetId, key, totals.first, totals.second, blackGrouped[key] ?: 0L)
                            refundedSum += settlement.immediateWallet
                            absorbedSum += settlement.absorbedLoss
                            if (key.fundingKind == FundingKind.PREPAID_MONTHLY) {
                                anyMonthly = true
                                anyPrepaid = true
                            } else if (key.fundingKind == FundingKind.LEGACY_ACCOUNT) {
                                anyMonthly = true
                            }
                        }
                        if (unmatchedRev > 0L) {
                            ctx.ledger.bookOffload(fleetId, unmatchedRev.toFloat(), unmatchedBlack.toFloat())
                            anyMonthly = true
                        }
                        var consumedLostCost = 0L
                        var lostAccountCost = 0L
                        var lostPrepaidCost = 0L
                        for ((lot, qty) in lost) {
                            val slices = lotBook!!.consume(fleetId, lot.commodityId, qty)
                            for (slice in slices) {
                                consumedLostCost += slice.cost
                                when (slice.basis.fundingKind) {
                                    FundingKind.PREPAID_MONTHLY -> lostPrepaidCost += slice.cost
                                    FundingKind.LEGACY_ACCOUNT -> lostAccountCost += slice.cost
                                    FundingKind.LEGACY_CASH -> Unit
                                }
                            }
                        }
                        if (lostPrepaidCost > 0L) ctx.ledger.recordPrepaidLoss(fleetId, lostPrepaidCost)
                        if (lostAccountCost > 0L) ctx.ledger.recordLegacyAccountLoss(fleetId, lostAccountCost)
                        // Unsold lots remain open in LotLedger so restarting or offloading cannot wash their cost basis.
                        eventSoldCost = consumedSoldCost.toFloat()
                        eventLostCost = consumedLostCost.toFloat()
                        eventRefunded = refundedSum.toFloat()
                        eventAbsorbedLoss = absorbedSum.toFloat()
                        eventBooked = anyMonthly
                        eventPrepaid = anyPrepaid
                        eventLostBooked = lostAccountCost > 0L
                        eventLostPrepaid = lostPrepaidCost > 0L
                    } else if (booked) {
                        ctx.ledger.bookSale(fleetId, totalRevLong.toFloat(), soldCost, blackSales)
                        if (unsoldCost > 0f) ctx.ledger.bookUnsold(fleetId, unsoldCost)
                        if (lostCost > 0f) ctx.ledger.bookUnsold(fleetId, lostCost)
                    } else {
                        ctx.ledger.deposit(totalRevLong.toFloat())
                    }
                    blackMarketSales += blackSales
                    for ((index, sale) in sales.withIndex()) {
                        remember(ctx, RecentTrade(l.destId, sale.lot.commodityId, sale.quantity, sale = true, timestamp = now))
                        record(ctx, l, sale, postedCosts?.get(index))
                    }
                    cargoCost = 0f
                    costOnAccount = false
                    opportunityDropChecked = false
                    leg = null
                    if (nextQueued == null) queued.clear()
                    phase = AgentPhase.EVALUATING
                    committed = true
                } catch (t: Throwable) {
                    if (lotSnap != null) lotBook.restoreOpenState(lotSnap)
                    blackMarketSales = prevBlack
                    cargoCost = prevCargoCost
                    costOnAccount = prevCostOnAccount
                    opportunityDropChecked = prevOppChecked
                    leg = prevLeg
                    queued = prevQueued
                    phase = prevPhase
                    recentTrades = prevRecent
                    history = prevHistory
                    tradesCompleted = prevTradesCompleted
                    totalProfit = prevTotalProfit
                    bestTrade = prevBestTrade
                    committed = false
                    throw t
                }
            }
        } finally {
            active.remove(txId)
        }
        return SellAttemptOutcome(
            txKey, result, committed, sales, lost, totalRevLong,
            eventSoldCost, eventLostCost, eventRefunded, eventAbsorbedLoss,
            eventBooked, eventPrepaid, eventLostBooked, eventLostPrepaid, priorCargoCost, nextQueued,
        )
    }

    private fun finishSell(fleet: TradeFleet, ctx: AgentContext, l: PlannedLeg, attempt: SellAttemptOutcome) {
        if (!attempt.committed) return
        val useLots = usesLotLedger && ctx.ledger.lotLedger() != null
        val revenue = attempt.sales.sumOf { it.revenue.toDouble() }.toFloat()
        if (attempt.lost.isNotEmpty() && attempt.eventLostCost > 0f) {
            runCatching {
                ctx.events.emit(
                    fleet,
                    AgentEvent.CargoLost(
                        attempt.lost.map { (lot, n) -> Goods(lot.commodityId, n) },
                        attempt.eventLostCost,
                        attempt.eventLostBooked,
                        attempt.eventLostPrepaid,
                    ),
                )
            }
        }
        val goods = attempt.sales.map { Goods(it.lot.commodityId, it.quantity, it.blackMarket) }
        val reportedProfit = if (useLots) attempt.totalRevLong.toFloat() - attempt.eventSoldCost else revenue - (attempt.priorCargoCost - attempt.eventLostCost)
        runCatching {
            ctx.events.emit(
                fleet,
                AgentEvent.Sold(
                    l.destId, goods, attempt.totalRevLong.toFloat(), reportedProfit,
                    attempt.eventBooked, attempt.eventRefunded, attempt.eventAbsorbedLoss, attempt.eventPrepaid,
                ),
            )
        }
        if (attempt.result == TradeSubmitResult.EXTERNAL_UNKNOWN) {
            pause(fleet, ctx, "external_unknown:sell:tx=${attempt.txKey}:market=${l.destId}")
            return
        }
        val nextQueued = attempt.nextQueued
        if (nextQueued != null) {
            queued.removeAt(0)
            val verified = verifyQueuedLeg(fleet, ctx, nextQueued)
            if (verified != null) {
                leg = verified
                legStartedAt = ctx.clock.now()
                phase = AgentPhase.TO_SOURCE
                toSource(fleet, ctx)
                return
            }
        }
        queued.clear()
        phase = AgentPhase.EVALUATING
    }

    /**
     * Re-checks a queued hop against current stock, other fleets' claims and budget sharing before
     * committing to it, since queued hops do not reserve stock ahead of time.
     */
    private fun verifyQueuedLeg(fleet: TradeFleet, ctx: AgentContext, next: PlannedLeg): PlannedLeg? {
        if (!ctx.markets.isAccessible(next.sourceId) || !ctx.markets.isAccessible(next.destId)) return null
        if (ctx.markets.isBlockaded(next.sourceId) || ctx.markets.isBlockaded(next.destId)) return null
        ctx.markets.refresh(next.sourceId, next.commodities(), ctx.allowBlackMarkets)
        val budget = ctx.coordinator.budgetFor(fleetId)
        val share = ctx.coordinator.planningBudgetFor(fleetId)
        val shadowPrice = ctx.coordinator.budgetShadowPrice(fleetId)
        val flow = ctx.coordinator.flowFor(fleetId)
        val cachedPrices = CachingPriceModel(ctx.markets.prices())
        val travel = ctx.markets.travelFor(fleet)
        val baseSearch = newSearch(fleet, ctx, prices = cachedPrices, travel = travel)
        val firstHopSearch = if (shadowPrice > 0f) newSearch(fleet, ctx, shadowPrice, cachedPrices, travel) else baseSearch
        val candidate = firstHopSearch.evaluateLeg(next.sourceId, next.destId, share, flow)
            ?: (if (shadowPrice > 0f) baseSearch.evaluateLeg(next.sourceId, next.destId, share, flow) else null)
            ?: (if (share < budget) baseSearch.evaluateLeg(next.sourceId, next.destId, budget, flow) else null)
            ?: return null
        return PlannedLeg.of(candidate.leg)
    }

    private class Sale(val lot: PlannedLot, val quantity: Int, val revenue: Float, val cost: Float, val blackMarket: Boolean)

    // --- Helpers -------------------------------------------------------------------------------

    private fun newSearch(
        fleet: TradeFleet,
        ctx: AgentContext,
        budgetShadowPrice: Float = 0f,
        prices: PriceModel = ctx.markets.prices(),
        travel: TravelModel = ctx.markets.travelFor(fleet),
    ): RouteSearch {
        val insuranceFn: ((String, Float, Float, Float) -> Long)? = if (ctx.markets.isExtendedMode()) {
            null
        } else {
            { destId, buyCost, cargoSpace, ly ->
                RouteInsurance.quote(
                    extendedMode = false,
                    settings = ctx.settings.insurance,
                    insuredValue = buyCost.toDouble(),
                    effectiveDp = fleet.effectiveCombatDp(),
                    cargoSpace = cargoSpace,
                    ly = ly,
                    disrupted = ctx.markets.marketDisrupted(destId),
                    knownHostileThreat = ctx.markets.marketHostileThreat(destId),
                )
            }
        }
        return RouteSearch(
            markets = ctx.markets.snapshot(),
            commodities = ctx.markets.commodities(),
            travel = travel,
            prices = prices,
            logistics = fleet.logistics(),
            fuelUnitCost = ctx.markets.unitCosts().fuel,
            settings = ctx.settings.search,
            allowBlackMarkets = ctx.allowBlackMarkets,
            budgetShadowPricePerDay = budgetShadowPrice,
            insuranceCost = insuranceFn,
        )
    }

    /** What [quantity] units of [lot] cost: the leg's actual cost shared by planned cost, which for lots this version bought is each lot's own price. */
    private fun costOf(l: PlannedLeg, lot: PlannedLot, quantity: Int): Float {
        if (lot.quantity <= 0) return 0f
        val lotCost = if (l.buyCost > 0f) cargoCost * lot.buyCost / l.buyCost else cargoCost / l.lots.size
        return lotCost * quantity / lot.quantity
    }

    /** What the goods of [l] still aboard cost; [held] as [heldGoods] gives it. */
    private fun heldCost(l: PlannedLeg, held: Map<String, Int>): Float =
        l.lots.sumOf { costOf(l, it, held[it.commodityId] ?: 0).toDouble() }.toFloat()

    /** Whether [lots] fit into the fleet's free hold and tanks together. */
    private fun fits(fleet: TradeFleet, ctx: AgentContext, lots: List<PlannedLot>): Boolean {
        val room = fleet.logistics()
        val info = ctx.markets.commodities().associateBy { it.id }
        var cargo = 0f
        var fuel = 0f
        for (lot in lots) {
            val commodity = info[lot.commodityId]
            if (commodity?.storedAsFuel == true) fuel += lot.quantity else cargo += lot.quantity * (commodity?.cargoSpacePerUnit ?: 1f)
        }
        return cargo <= room.cargoSpaceLeft + ROOM_EPSILON && fuel <= room.fuelSpaceLeft + ROOM_EPSILON
    }

    /** Total cargo/tank units occupied by [lots] for route-insurance escort demand `D = 8 + S / 150`. */
    private fun cargoSpaceOf(ctx: AgentContext, lots: List<PlannedLot>): Float {
        val info = ctx.markets.commodities().associateBy { it.id }
        var space = 0f
        for (lot in lots) {
            if (lot.quantity <= 0) continue
            val commodity = info[lot.commodityId]
            space += if (commodity?.storedAsFuel == true) lot.quantity.toFloat() else lot.quantity * (commodity?.cargoSpacePerUnit ?: 1f)
        }
        return space
    }

    private fun quoteLegInsurance(
        fleet: TradeFleet,
        ctx: AgentContext,
        destId: String,
        insuredValue: Double,
        lots: List<PlannedLot>,
        ly: Float,
        unshielded: Boolean = ctx.markets.isExtendedMode(),
    ): Long {
        if (unshielded || insuredValue <= 0.0) return 0L
        return RouteInsurance.quote(
            extendedMode = false,
            settings = ctx.settings.insurance,
            insuredValue = insuredValue,
            effectiveDp = fleet.effectiveCombatDp(),
            cargoSpace = cargoSpaceOf(ctx, lots),
            ly = ly,
            disrupted = ctx.markets.marketDisrupted(destId),
            knownHostileThreat = ctx.markets.marketHostileThreat(destId),
        )
    }

    /** Non-quarantined units of each of [l]'s commodities in the hold, up to its lot (M10). */
    private fun heldGoods(fleet: TradeFleet, l: PlannedLeg): Map<String, Int> =
        l.lots.associate { lot ->
            val available = (fleet.quantityOf(lot.commodityId) - fleet.quarantinedQuantityOf(lot.commodityId)).coerceAtLeast(0f)
            lot.commodityId to min(available, lot.quantity.toFloat()).toInt()
        }.filterValues { it > 0 }

    private fun plan(
        firstHopSearch: RouteSearch,
        continuationSearch: RouteSearch,
        ctx: AgentContext,
        budget: Float,
        flow: FlowUsage,
        diagnostics: SearchDiagnostics?,
    ): TradePlan? = TradePlanner(ctx.settings.planning).plan(
        search = firstHopSearch,
        credits = ctx.coordinator.credits(),
        creditsFraction = ctx.settings.search.creditsUsageFraction,
        firstLegBudget = budget,
        flow = flow,
        diagnostics = diagnostics,
        continuationSearch = continuationSearch,
    )

    private fun startPlan(fleet: TradeFleet, ctx: AgentContext, plan: TradePlan, backhaulTarget: String? = null) {
        val legs = plan.legs.map(PlannedLeg::of)
        leg = legs.first()
        legStartedAt = ctx.clock.now()
        queued = ArrayList(legs.drop(1))
        backhaulTargetId = backhaulTarget
        opportunityDropChecked = false
        giveUpCargo(ctx.ledger)
        idleReason = null
        idleSince = NEVER
        targetMarketId = null
        phase = AgentPhase.TO_SOURCE
        toSource(fleet, ctx)
    }

    private fun becomeIdle(fleet: TradeFleet, ctx: AgentContext, reason: IdleReason) {
        val now = ctx.clock.now()
        if (phase != AgentPhase.IDLE) idleSince = now
        phase = AgentPhase.IDLE
        idleReason = reason
        val home = idleMarket(fleet, ctx)
        if (home != null && !fleet.isAt(home)) {
            fleet.travelTo(home, Activity.Idle(reason))
        } else {
            fleet.hold(home ?: ctx.markets.nearestAccessible(fleet), Activity.Idle(reason))
        }
        if (lastIdleNotice == NEVER) {
            lastIdleNotice = now
            ctx.events.emit(fleet, AgentEvent.Idle(reason))
        }
    }

    private fun idleMarket(fleet: TradeFleet, ctx: AgentContext): String? = fleet.idleMarketId()?.takeIf { ctx.markets.isAccessible(it) }

    /** A fleet with an idle market waits there rather than looking for trade elsewhere. */
    private fun shouldRelocate(fleet: TradeFleet, ctx: AgentContext): Boolean {
        val idle = ctx.settings.idle
        return idle.relocationEnabled &&
            idleMarket(fleet, ctx) == null &&
            (idleReason == IdleReason.NO_ROUTE || idleReason == IdleReason.MARKET_CLAIMED) &&
            ctx.clock.daysSinceOrInfinity(idleSince) >= idle.relocateAfterDays
    }

    private fun startRelocation(fleet: TradeFleet, ctx: AgentContext) {
        val (x, y) = fleet.hyperspacePositionLy()
        val target = Relocation.pickTarget(
            markets = ctx.markets.snapshot(),
            fleetSystemId = fleet.systemId(),
            fleetHyperX = x,
            fleetHyperY = y,
            radiusLy = ctx.settings.idle.relocationRadiusLy,
            recentTargets = recentRelocations,
            otherFleets = ctx.coordinator.marketsWorkedByOthers(fleetId),
        )
        if (target == null) {
            idleSince = ctx.clock.now() // nothing better nearby; wait another full period
            return
        }
        recentRelocations.add(target.id)
        while (recentRelocations.size > RECENT_RELOCATIONS) recentRelocations.removeAt(0)
        val budget = ctx.coordinator.budgetFor(fleetId)
        if (budget > 0f) {
            val flow = ctx.coordinator.flowFor(fleetId)
            val backhaul = newSearch(fleet, ctx).backhaulToward(target.id, ctx.settings.idle.relocationRadiusLy, budget, flow)
            if (backhaul != null) {
                lastDiagnostics = null
                startPlan(fleet, ctx, TradePlan(listOf(backhaul.leg), backhaul.riskScorePerDay), backhaulTarget = target.id)
                return
            }
        }
        enter(AgentPhase.RELOCATING, target = target.id)
        ctx.events.emit(fleet, AgentEvent.Relocating(target.id))
        fleet.travelTo(target.id, Activity.Relocating(target.id))
    }

    /**
     * When the fleet still has a buyer, a defensive detour must improve on [currentRevenue] after travel
     * costs by at least [REROUTE_MIN_GAIN] of the cargo cost. An [opportunistic] diversion ignores sunk
     * purchase cost and requires both an absolute residual gain and a rate-per-day jump to avoid thrashing.
     */
    private fun reroute(
        fleet: TradeFleet,
        ctx: AgentContext,
        reason: String,
        currentRevenue: Float = 0f,
        opportunistic: Boolean = false,
        excludeExtra: Set<String> = emptySet(),
    ): Boolean {
        val l = leg ?: return false
        val forced = !opportunistic && (!ctx.markets.isAccessible(l.destId) || ctx.markets.isBlockaded(l.destId) || currentRevenue <= 0f)
        if (!forced && ctx.clock.daysSinceOrInfinity(lastReroute) < REROUTE_COOLDOWN_DAYS) return false
        val held = heldGoods(fleet, l)
        val cost = heldCost(l, held)
        val search = newSearch(fleet, ctx)
        val isAccessible: (String) -> Boolean = { ctx.markets.isAccessible(it) && !ctx.markets.isBlockaded(it) }
        val liveQuote: (String, String) -> theinvisiblehand.core.trade.CommodityQuote? =
            { marketId, commodityId -> ctx.markets.liveQuoteFor(marketId, commodityId, ctx.allowBlackMarkets, forSale = true) }
        val excluded = activeRejectedDests(ctx.clock) + excludeExtra
        val best = if (opportunistic) {
            val rawDaysToCurrent = ctx.markets.travelFor(fleet).daysFromFleet(l.destId)
            if (rawDaysToCurrent <= OPPORTUNITY_MIN_DAYS_LEFT) return false
            val daysToCurrent = max(rawDaysToCurrent, 1f)
            val curResidual = search.saleProfit(l.destId, currentRevenue, cargoCost = 0f)
            val curRate = curResidual / daysToCurrent
            val minGain = max(cost * OPPORTUNITY_MIN_GAIN_FRACTION, ctx.settings.search.minProfitPerDay * OPPORTUNITY_CHECK_DAYS)
            val flow = ctx.coordinator.flowFor(fleetId)
            val alt = search.bestDiversionFor(
                held,
                exclude = excluded + l.destId,
                minResidual = curResidual + minGain,
                flow = flow,
                isAccessible = isAccessible,
                liveQuote = liveQuote,
            ) ?: return false
            if (curRate > 0f && alt.profitPerDay < curRate * OPPORTUNITY_MIN_RATE_RATIO) {
                return false
            }
            alt
        } else {
            val candidate = search.bestSaleFor(
                held,
                cost,
                exclude = excluded,
                isAccessible = isAccessible,
                liveQuote = liveQuote,
            ) ?: return false
            if (candidate.marketId == l.destId) return false
            if (currentRevenue > 0f) {
                val current = search.saleProfit(l.destId, currentRevenue, cost)
                if (candidate.netProfit < current + cost * REROUTE_MIN_GAIN) return false
            }
            candidate
        }
        lastReroute = ctx.clock.now()
        opportunityDropChecked = false
        val lots = l.lots.map {
            it.copy(blackMarketSale = ctx.allowBlackMarkets && liveQuote(best.marketId, it.commodityId)?.blackMarket == true)
        }
        val expectedNet = if (opportunistic) best.netProfit - cost else best.netProfit
        val insuredValueBase = maxOf(l.insuranceValueBase, cost.toDouble())
        val rerouteLy = ctx.markets.travelFor(fleet).lyFromFleet(best.marketId)
        val rerouteQuote = quoteLegInsurance(
            fleet = fleet,
            ctx = ctx,
            destId = best.marketId,
            insuredValue = insuredValueBase,
            lots = lots.mapNotNull { lot -> held[lot.commodityId]?.let { q -> lot.copy(quantity = q) } },
            ly = rerouteLy,
            unshielded = unshieldedContract,
        )
        val surcharge = RouteInsurance.incrementalPremium(rerouteQuote, l.insurancePaid)
        var paidExposure = l.insurancePaid
        if (surcharge > 0L) {
            // Never block a defensive reroute or escape if the player cannot afford the surcharge.
            if (ctx.markets.chargeInsurance(fleet, surcharge)) {
                paidExposure += surcharge
                ctx.ledger.recordFeePaid(fleetId, surcharge)
            }
        }
        leg = PlannedLeg(l.sourceId, best.marketId, lots, best.revenue, expectedNet, best.days).also {
            it.insurancePaid = paidExposure
            it.unshieldedContract = unshieldedContract
            it.insuranceValueBase = insuredValueBase
        }
        legStartedAt = lastReroute
        queued.clear()
        ctx.events.emit(fleet, AgentEvent.Rerouted(l.destId, best.marketId, reason))
        fleet.travelTo(best.marketId, Activity.Selling(l.commodities(), l.sourceId, best.marketId))
        return true
    }

    /** Abandons the plan. Cargo already bought is never dropped: it is rerouted instead. */
    private fun replan(fleet: TradeFleet, ctx: AgentContext, reason: String) {
        val l = leg
        if (l != null && cargoCost > 0f && heldGoods(fleet, l).isNotEmpty()) {
            if (!reroute(fleet, ctx, reason) && !ctx.markets.isAccessible(l.destId)) {
                val count = ctx.markets.snapshot().size
                pause(fleet, ctx, "$PAUSE_NO_ACCESSIBLE_DEST_PREFIX${l.destId}|bm=${if (ctx.allowBlackMarkets) 1 else 0}|n=$count")
            }
            return
        }
        val resumeRelocation = backhaulTargetId?.takeIf { ctx.markets.isAccessible(it) }
        ctx.events.emit(fleet, AgentEvent.Replanned(reason))
        ctx.markets.invalidateSnapshot()
        leg = null
        queued.clear()
        backhaulTargetId = null
        opportunityDropChecked = false
        giveUpCargo(ctx.ledger)
        if (resumeRelocation != null) {
            idleReason = null
            idleSince = NEVER
            enter(AgentPhase.RELOCATING, target = resumeRelocation)
            ctx.events.emit(fleet, AgentEvent.Relocating(resumeRelocation))
            fleet.travelTo(resumeRelocation, Activity.Relocating(resumeRelocation))
        } else {
            enter(AgentPhase.EVALUATING, target = null)
        }
    }

    private fun cargoLost(fleet: TradeFleet, ctx: AgentContext) {
        val l = leg
        val lotBook = ctx.ledger.lotLedger()
        if (usesLotLedger && lotBook != null && l != null) {
            var consumedTotal = 0L
            var prepaidLoss = 0L
            var accountLoss = 0L
            for (lot in l.lots) {
                for (slice in lotBook.consume(fleetId, lot.commodityId, lot.quantity)) {
                    consumedTotal += slice.cost
                    when (slice.basis.fundingKind) {
                        FundingKind.PREPAID_MONTHLY -> prepaidLoss += slice.cost
                        FundingKind.LEGACY_ACCOUNT -> accountLoss += slice.cost
                        FundingKind.LEGACY_CASH -> Unit
                    }
                }
            }
            if (prepaidLoss > 0L) ctx.ledger.recordPrepaidLoss(fleetId, prepaidLoss)
            if (accountLoss > 0L) ctx.ledger.recordLegacyAccountLoss(fleetId, accountLoss)
            runCatching {
                ctx.events.emit(
                    fleet,
                    AgentEvent.CargoLost(
                        l.lots.map { Goods(it.commodityId, it.quantity) },
                        consumedTotal.toFloat(),
                        booked = accountLoss > 0L,
                        prepaid = prepaidLoss > 0L,
                    ),
                )
            }
        } else {
            l?.let { runCatching { ctx.events.emit(fleet, AgentEvent.CargoLost(it.lots.map { g -> Goods(g.commodityId, g.quantity) }, cargoCost, costOnAccount)) } }
        }
        leg = null
        queued.clear()
        backhaulTargetId = null
        opportunityDropChecked = false
        giveUpCargo(ctx.ledger)
        enter(AgentPhase.EVALUATING, target = null)
    }

    /**
     * Ends trading for good. Open [LotBasis] entries of ALL funding kinds stay preserved in [LotLedger]
     * so stopping or pausing never closes legacy account debt early or washes prepaid/legacy cargo;
     * each lot settles according to its [FundingKind] upon actual sale, handover, storage transfer, or loss.
     */
    fun stop(ledger: Ledger) {
        leg = null
        queued.clear()
        backhaulTargetId = null
        opportunityDropChecked = false
        if (ledger.lotLedger() != null && usesLotLedger) {
            cargoCost = 0f
            costOnAccount = false
            return
        }
        giveUpCargo(ledger)
    }

    /** Forgets the current leg's cargo without selling it, settling legacy on-account principal only when not using [LotLedger]. */
    private fun giveUpCargo(ledger: Ledger) {
        if (!usesLotLedger && costOnAccount && cargoCost > 0f) ledger.bookUnsold(fleetId, cargoCost)
        cargoCost = 0f
        costOnAccount = false
    }

    private class OfferedLot(val lot: PlannedLot, val isPriceTrade: Boolean)

    /** Recheck both ends before buying. Even a large shortage can be off limits after a change of faction. */
    private fun stillOffered(ctx: AgentContext, leg: PlannedLeg, lot: PlannedLot, arrived: Boolean): OfferedLot? {
        val source = ctx.markets.liveQuoteFor(leg.sourceId, lot.commodityId, ctx.allowBlackMarkets, forSale = false) ?: return null
        val dest = ctx.markets.liveQuoteFor(leg.destId, lot.commodityId, ctx.allowBlackMarkets, forSale = true) ?: return null
        val strict = ctx.settings.search.imbalancesOnly
        if (!source.hasSupply(strict) || !dest.hasDemand(strict)) return null
        // Before docking, the shelf can still be empty even though a restock is due.
        val units = if (arrived) min(lot.quantity, source.shelf) else lot.quantity
        if (units <= 0) return null
        val plannedCost = if (units == lot.quantity) lot.buyCost else lot.buyCost * units / lot.quantity
        val isPriceTrade = source.excess < units || dest.deficit < units
        return OfferedLot(
            lot.copy(quantity = units, buyCost = plannedCost, blackMarketBuy = source.blackMarket, blackMarketSale = dest.blackMarket),
            isPriceTrade,
        )
    }

    private fun remember(ctx: AgentContext, trade: RecentTrade) {
        recentTrades.removeAll { ctx.clock.daysSince(it.timestamp) >= RECENT_TRADE_DAYS }
        recentTrades.add(trade)
    }

    private fun isSignificantLoss(revenue: Float, cost: Float): Boolean =
        cost > 0f && revenue - cost < -cost * LOSS_TOLERANCE

    /** Adds one commodity's sale to the history and statistics; each commodity sold counts as a trade. */
    private fun record(ctx: AgentContext, l: PlannedLeg, sale: Sale, postedCost: Long?) {
        val revenue = if (postedCost == null) sale.revenue else Math.round(sale.revenue).toFloat()
        val profit = revenue - (postedCost?.toFloat() ?: sale.cost)
        val entry = TradeHistoryEntry(
            timestamp = ctx.clock.now(),
            commodityId = sale.lot.commodityId,
            sourceName = ctx.markets.marketName(l.sourceId),
            destName = ctx.markets.marketName(l.destId),
            quantity = sale.quantity,
            revenue = revenue,
            profit = profit,
            blackMarketBuy = sale.lot.blackMarketBuy,
            blackMarketSale = sale.blackMarket,
        )
        history.add(entry)
        trim(history, ctx.settings.behavior.historyMaxSize, ctx.clock)
        tradesCompleted++
        totalProfit += profit
        if (profit > (bestTrade?.profit ?: Float.NEGATIVE_INFINITY)) bestTrade = entry
    }

    private fun enter(next: AgentPhase, target: String?) {
        phase = next
        targetMarketId = target
    }

    /** Fills fields that are missing from older saves. Called by XStream after reading. */
    @Suppress("SENSELESS_COMPARISON", "USELESS_ELVIS")
    private fun readResolve(): Any {
        if (phase == null) phase = AgentPhase.EVALUATING
        if (queued == null) queued = ArrayList()
        if (recentRelocations == null) recentRelocations = ArrayList()
        if (history == null) history = ArrayList()
        if (recentTrades == null) recentTrades = ArrayList()
        if (legStartedAt == 0L) legStartedAt = NEVER // absent from saves made before the field existed
        if (lastOpportunityCheck == 0L) lastOpportunityCheck = NEVER
        return this
    }

    /** Carries over the trade in progress and the statistics of a fleet that was auto-trading under v1. */
    fun restoreFromLegacy(
        legacyLeg: PlannedLeg?,
        legacyCargoCost: Float,
        legacyProfit: Double,
        legacyTrades: Int,
        legacyHistory: List<TradeHistoryEntry>,
    ) {
        leg = legacyLeg
        cargoCost = if (legacyLeg != null) legacyCargoCost else 0f
        totalProfit = legacyProfit
        tradesCompleted = legacyTrades
        history = ArrayList(legacyHistory)
        bestTrade = legacyHistory.maxByOrNull { it.profit }
        madeFirstPurchase = true // the fleet was already trading before the upgrade
        if (legacyLeg == null && (phase == AgentPhase.TO_SOURCE || phase == AgentPhase.TO_DEST)) phase = AgentPhase.EVALUATING
    }

    override fun toString(): String = "AutoTradeAgent($fleetId, $phase, leg=$leg)"

    companion object {
        private const val serialVersionUID = 1L

        /** Days [averageProfit] covers at most. */
        const val AVERAGE_DAYS = 90f

        /** Days a fleet trades before [averageProfit] gives a figure. */
        const val MIN_AVERAGE_DAYS = 7f

        /** Drops the oldest trades beyond [max], keeping those [averageProfit] still counts. */
        internal fun trim(history: MutableList<TradeHistoryEntry>, max: Int, clock: GameClock) {
            while (history.size > max && clock.daysSince(history[0].timestamp) > AVERAGE_DAYS) history.removeAt(0)
        }

        /** Relaxes planning margin hurdles during execution so a committed fleet does not abort on small dips. */
        const val EXECUTION_MARGIN_FACTOR = RouteSearch.EXECUTION_MARGIN_FACTOR

        /** A sale losing more than this fraction of the purchase price triggers a reroute. */
        const val LOSS_TOLERANCE = 0.1f

        const val REROUTE_COOLDOWN_DAYS = 2f
        const val REJECTED_DEST_COOLDOWN_DAYS = 2f
        const val OPPORTUNITY_DROP_RATIO = 0.85f
        const val OPPORTUNITY_CHECK_DAYS = 2f
        const val OPPORTUNITY_MIN_GAIN_FRACTION = 0.10f
        const val OPPORTUNITY_MIN_RATE_RATIO = 1.25f
        const val OPPORTUNITY_MIN_DAYS_LEFT = 0.5f

        /** Rounding slack when checking that a purchase fits the hold. */
        private const val ROOM_EPSILON = 0.01f

        /** A detour must improve on the current destination by this share of the cargo cost. */
        const val REROUTE_MIN_GAIN = 0.05f
        const val OVERDUE_GRACE_DAYS = 10f

        /**
         * How long a trade keeps counting as a claim on its market. The game folds trade impact into
         * prices at each economy update, 10 per month by default (`economyIterPerMonth`), so a market's
         * prices can be this stale right after a trade.
         */
        const val RECENT_TRADE_DAYS = 3f
        const val RECENT_RELOCATIONS = 3

        internal const val PAUSE_NO_MARKET_FULL_HOLD = "no_accessible_market_full_hold"
        internal const val PAUSE_UNSELLABLE_FULL_HOLD_PREFIX = "unsellable_cargo_full_hold:"
        internal const val PAUSE_NO_ACCESSIBLE_DEST_PREFIX = "no_accessible_dest:"
        internal const val PAUSE_DEST_REJECTED_PREFIX = "dest_rejected:"
        const val PAUSE_RETREAT_PREFIX = "retreat_repair:"
        const val PAUSE_NEX_REBUILD = "nex_rebuild_paused"
        const val PAUSE_NEX_DISBAND = "nex_disband_pending"
        const val PAUSE_STOP_PENDING = "stop_pending"
        const val PAUSE_MISSING_GRACE = "missing_grace"
        const val PAUSE_IN_BATTLE = "in_battle"
    }
}

/** Average profit per day over the last [days] days. */
data class ProfitRate(val perDay: Float, val days: Int)
