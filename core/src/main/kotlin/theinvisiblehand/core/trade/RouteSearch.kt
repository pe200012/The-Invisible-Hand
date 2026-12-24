package theinvisiblehand.core.trade

import theinvisiblehand.core.settings.SearchSettings
import kotlin.math.max
import kotlin.math.min

/** One commodity of a leg, with the game's total prices for its quantity. */
data class Lot(
    val commodityId: String,
    val quantity: Int,
    val buyCost: Float,
    val sellRevenue: Float,
    val blackMarketBuy: Boolean = false,
    val blackMarketSale: Boolean = false,
) {
    val margin: Float get() = sellRevenue - buyCost
}

/** One trip: buy every lot at the source, sell them all at the destination. No commodity has two lots. */
data class TradeLeg(
    val sourceId: String,
    val destId: String,
    val lots: List<Lot>,
    /** Trade margin minus fuel and estimated normal-mode route insurance for the trip. */
    val netProfit: Float,
    val days: Float,
    /** Normal-mode route insurance estimated at planning time (always 0 in Extended Mode). */
    val estimatedInsurance: Long = 0L,
) {
    init {
        require(lots.isNotEmpty())
    }

    val buyCost: Float get() = lots.sumOf { it.buyCost.toDouble() }.toFloat()
    val sellRevenue: Float get() = lots.sumOf { it.sellRevenue.toDouble() }.toFloat()
    val margin: Float get() = sellRevenue - buyCost
}

data class LegCandidate(
    val leg: TradeLeg,
    /** Net profit per day with the economy bonuses applied; compared against the minimum. */
    val adjustedProfitPerDay: Float,
    /** [adjustedProfitPerDay] discounted for travel-time uncertainty; used for ranking. */
    val riskScorePerDay: Float,
)

/** A market to sell already-bought cargo at, used to salvage a trade that went bad. */
data class SaleCandidate(
    val marketId: String,
    val revenue: Float,
    val netProfit: Float,
    val profitPerDay: Float,
    val days: Float,
)

/** Where a leg starts: the fleet's position (travel to the source first) or a market the fleet is at. */
sealed interface SearchOrigin {
    data object Fleet : SearchOrigin
    data class AtMarket(val marketId: String) : SearchOrigin
}

/** Why candidate pairs were rejected; logged when a fleet finds nothing to do. */
class SearchDiagnostics {
    val rejections: MutableMap<String, Int> = LinkedHashMap()
    private val checkedPairs: MutableSet<Pair<String, String>> = HashSet()
    var pairsChecked: Int = 0
        private set

    internal fun recordPair(sourceId: String, destId: String) {
        if (checkedPairs.add(sourceId to destId)) pairsChecked++
    }

    internal fun reject(reason: String) {
        rejections.merge(reason, 1) { a, b -> a + b }
    }

    override fun toString(): String = "checked=$pairsChecked rejected=$rejections"
}

/**
 * Finds profitable legs among [markets].
 *
 * A purchase cannot exceed the unreserved stock on its venue's shelf. Within that limit the fleet
 * can trade against excess and shortage, or up to the market-size cap on price differences when
 * [SearchSettings.imbalancesOnly] is off. A lot is the quantity with the largest margin. Buying more
 * raises the price paid and selling more lowers the price received, so a full hold can earn less than part of one.
 *
 * Pairs of markets are ranked by their best single lot. For the best pairs, the room in the holds and fuel
 * tanks then goes to every commodity the source sells and the destination buys, most margin per unit of room
 * first, so one trip can carry several commodities. A lot earning under [MIN_LOT_SHARE] of the trip's margin is left out.
 *
 * Trading beyond excess or shortage relies on prices that only the game's next economy update corrects,
 * so quantities already claimed or recently traded count toward the cap and shift the marginal buy and
 * sell curves, and the trade margin must clear [SearchSettings.priceTradeMinMargin] of the purchase cost.
 *
 * Every leg's net profit must also reach [SearchSettings.minMarginPerDay] of its purchase cost for each day
 * of the trip, counted from where the search started.
 *
 * The only trip cost is fuel: Nexerelin charges a task group for the fuel it burns in hyperspace, while its
 * maintenance is charged every month whether it trades or not.
 */
class RouteSearch(
    markets: List<MarketView>,
    private val commodities: Collection<CommodityInfo>,
    private val travel: TravelModel,
    prices: PriceModel,
    private val logistics: FleetLogistics,
    private val fuelUnitCost: Float,
    private val settings: SearchSettings,
    private val allowBlackMarkets: Boolean = false,
    private val budgetShadowPricePerDay: Float = 0f,
    private val insuranceCost: ((destId: String, buyCost: Float, cargoSpace: Float, ly: Float) -> Long)? = null,
) {
    private val commodityById: Map<String, CommodityInfo> = commodities.associateBy { it.id }
    private val prices: PriceModel = if (prices is CachingPriceModel) prices else CachingPriceModel(prices)
    private val markets: List<MarketView> = markets.filter { it.id !in settings.marketBlacklist }
    private val marketsById: Map<String, MarketView> = this.markets.associateBy { it.id }
    private val tradeable: List<CommodityInfo> = commodities.filter { c ->
        (if (c.storedAsFuel) settings.tradeFuel else c.cargoSpacePerUnit > 0f) &&
            c.id !in settings.commodityBlacklist
    }

    fun market(id: String): MarketView? = marketsById[id]

    private fun MarketView.allowedQuote(id: String) = quote(id)?.takeIf { allowBlackMarkets || !it.blackMarket }

    /**
     * Returns up to [limit] legs ranked by risk-adjusted profit per day.
     * [budget] caps the purchase price of a leg's cargo.
     */
    fun candidates(
        origin: SearchOrigin,
        budget: Float,
        flow: FlowUsage,
        limit: Int,
        diagnostics: SearchDiagnostics? = null,
    ): List<LegCandidate> {
        if (budget <= 0f || limit <= 0) return emptyList()
        return rankedOpenings(origin, budget, flow, diagnostics)
            .take(limit * PAIRS_PER_CANDIDATE)
            .mapNotNull { legFor(it.trip, budget, flow, diagnostics) }
            .sortedByDescending { it.riskScorePerDay }
            .take(limit)
    }

    /** Whether any profitable leg exists within the same first-hop search width as [candidates]. */
    fun hasCandidate(origin: SearchOrigin, budget: Float, flow: FlowUsage, limit: Int): Boolean {
        if (budget <= 0f || limit <= 0) return false
        return rankedOpenings(origin, budget, flow, diagnostics = null)
            .take(limit * PAIRS_PER_CANDIDATE)
            .any { legFor(it.trip, budget, flow, diagnostics = null) != null }
    }

    /** Evaluates a specific source-to-destination leg for a fleet already docked at [sourceId]. */
    fun evaluateLeg(sourceId: String, destId: String, budget: Float, flow: FlowUsage): LegCandidate? {
        if (budget <= 0f || sourceId == destId) return null
        val source = marketsById[sourceId] ?: return null
        val dest = marketsById[destId] ?: return null
        return legFor(Trip(source, dest, 0f, 0f), budget, flow, diagnostics = null)
    }

    /**
     * Finds a cargo run heading toward [targetId] (landing within [radiusLy] of it) that pays more than
     * the extra fuel over flying there empty, with relaxed margin protection.
     */
    fun backhaulToward(targetId: String, radiusLy: Float, budget: Float, flow: FlowUsage): LegCandidate? {
        if (budget <= 0f) return null
        val target = marketsById[targetId] ?: return null
        val directLy = travel.lyFromFleet(targetId)
        if (!directLy.isFinite() || directLy >= UNREACHABLE_LY) return null
        val directFuel = travelCost(directLy)
        val maxDetourLy = directLy * BACKHAUL_DETOUR_FACTOR + BACKHAUL_DETOUR_SLACK_LY
        val nearest = markets.sortedBy { travel.lyFromFleet(it.id) }
        val sourceLimit = max(radiusLy, BACKHAUL_MIN_SOURCE_LY)
        val sources = LinkedHashSet<MarketView>()
        nearest.filterTo(sources) { travel.lyFromFleet(it.id) <= sourceLimit }
        nearest.take(BACKHAUL_NEAREST_SOURCES).forEach { sources += it }
        val dests = markets.filter { it.lyTo(target) <= radiusLy }
        if (sources.isEmpty() || dests.isEmpty()) return null

        var best: LegCandidate? = null
        var bestGain = 0f
        for (source in sources) {
            val lyToSource = travel.lyFromFleet(source.id)
            if (!lyToSource.isFinite() || lyToSource >= UNREACHABLE_LY) continue
            val daysToSource = travel.daysFromFleet(source.id)
            for (dest in dests) {
                if (dest.id == source.id) continue
                val lyLeg = travel.ly(source.id, dest.id)
                if (!lyLeg.isFinite() || lyLeg >= UNREACHABLE_LY) continue
                if (lyToSource + lyLeg > maxDetourLy) continue
                val trip = Trip(source, dest, daysToSource, lyToSource)
                for (lots in packLotCandidates(trip, budget, flow, capitalRate = 0f)) {
                    val margin = lots.sumOf { it.margin.toDouble() }.toFloat()
                    val cost = lots.sumOf { it.buyCost.toDouble() }.toFloat()
                    val insurance = estimateInsurance(dest.id, cost, lots, travel.ly(source.id, dest.id))
                    if (cost + insurance.toFloat() > budget) continue
                    val tripFuel = travelCost(trip.ly)
                    val incrementalNet = margin - insurance.toFloat() - (tripFuel - directFuel)
                    if (incrementalNet <= 0f) continue
                    if (margin < cost * settings.minMarginPerDay * trip.days * BACKHAUL_MARGIN_FACTOR) continue
                    if (incrementalNet > bestGain) {
                        bestGain = incrementalNet
                        val net = margin - tripFuel - insurance.toFloat()
                        best = LegCandidate(
                            leg = TradeLeg(source.id, dest.id, lots, net, trip.days, estimatedInsurance = insurance),
                            adjustedProfitPerDay = incrementalNet / max(trip.days, 1f),
                            riskScorePerDay = incrementalNet,
                        )
                    }
                }
            }
        }
        return best
    }

    private fun rankedOpenings(
        origin: SearchOrigin,
        budget: Float,
        flow: FlowUsage,
        diagnostics: SearchDiagnostics?,
    ): List<Opening> {
        val originMarket = (origin as? SearchOrigin.AtMarket)?.let { marketsById[it.marketId] ?: return emptyList() }
        val openings = HashMap<Pair<String, String>, Opening>()

        val nearestToOrigin: List<MarketView> by lazy {
            if (originMarket == null) markets.sortedBy { travel.lyFromFleet(it.id) }
            else markets.filter { it.id != originMarket.id }.sortedBy { travel.ly(originMarket.id, it.id) }
        }

        for (commodity in tradeable) {
            val c = commodity.id
            val sources: Collection<MarketView>
            val dests: Collection<MarketView>
            if (originMarket == null) {
                val sellers = markets.filter { m -> m.allowedQuote(c)?.let { it.unitBuyPrice > 0f } == true && sourceLeft(m, c, flow) > 0 }
                if (sellers.isEmpty()) continue
                sources = cheapestPlusNearest(sellers, c, nearestToOrigin, settings.maxSourcesPerCommodity, flow) { m ->
                    m.allowedQuote(c)?.let { it.unitBuyPrice > 0f } == true && sourceLeft(m, c, flow) > 0
                }
                dests = topDestinations(markets, c, flow).take(settings.maxDestsPerCommodity)
            } else {
                val q = originMarket.allowedQuote(c) ?: continue
                if (q.unitBuyPrice <= 0f || sourceLeft(originMarket, c, flow) <= 0) continue
                sources = listOf(originMarket)
                val candidatesDests = topDestinations(markets.filter { it.id != originMarket.id }, c, flow)
                dests = topPlusNearest(candidatesDests, settings.maxDestsPerCommodity, nearestToOrigin) { m ->
                    effectiveUnitSellPrice(m, c, flow) > 0f && destLeft(m, c, flow) > 0
                }
            }
            if (dests.isEmpty()) continue

            for (source in sources) {
                val toSourceDays = if (originMarket == null) travel.daysFromFleet(source.id) else 0f
                val toSourceLy = if (originMarket == null) travel.lyFromFleet(source.id) else 0f
                for (dest in dests) {
                    diagnostics?.recordPair(source.id, dest.id)
                    if (source.id == dest.id) {
                        diagnostics?.reject("same_market")
                        continue
                    }
                    val trip = Trip(source, dest, toSourceDays, toSourceLy)
                    val lot = lotFor(commodity, source, dest, budget, flow, trip.days, diagnostics) ?: continue
                    val capitalCharge = budgetShadowPricePerDay * lot.buyCost * trip.days
                    val opening = Opening(trip, (lot.margin - travelCost(trip.ly) - capitalCharge) / trip.days)
                    openings.merge(source.id to dest.id, opening) { a, b -> if (b.score > a.score) b else a }
                }
            }
        }
        return openings.values.sortedByDescending { it.score }
    }

    /**
     * The best market to sell the fleet's [cargo], units by commodity, bought for [cargoCost] in all.
     * Profitable sales are ranked by net profit per day. When every sale loses money the smallest loss wins
     * regardless of distance: dividing a loss by travel days would make far markets look better, and a fleet
     * chasing them would turn around as soon as the other market became the far one.
     */
    fun bestSaleFor(
        cargo: Map<String, Int>,
        cargoCost: Float,
        exclude: Set<String> = emptySet(),
        isAccessible: ((String) -> Boolean)? = null,
        liveQuote: ((String, String) -> CommodityQuote?)? = null,
    ): SaleCandidate? {
        var best: SaleCandidate? = null
        for (market in markets) {
            if (market.id in exclude) continue
            val sale = saleAt(
                market.id,
                cargo,
                cargoCost,
                isAccessible = isAccessible,
                liveQuote = liveQuote,
            ) ?: continue
            if (best == null || saleScore(sale) > saleScore(best)) best = sale
        }
        return best
    }

    /**
     * Best alternative market to divert already-bought [cargo] to, ignoring sunk purchase cost.
     * Ranks positive residual values (`revenue - travelCost`) by rate per day; when every market
     * has non-positive residual, picks the highest residual so the fleet does not chase distant buyers.
     * When [minResidual] is set, candidates below that residual are skipped before ranking by rate.
     */
    fun bestDiversionFor(
        cargo: Map<String, Int>,
        exclude: Set<String> = emptySet(),
        minResidual: Float = Float.NEGATIVE_INFINITY,
        flow: FlowUsage? = null,
        isAccessible: ((String) -> Boolean)? = null,
        liveQuote: ((String, String) -> CommodityQuote?)? = null,
    ): SaleCandidate? {
        var best: SaleCandidate? = null
        for (market in markets) {
            if (market.id in exclude) continue
            val sale = saleAt(
                market.id,
                cargo,
                cargoCost = 0f,
                requireImbalance = settings.imbalancesOnly,
                flow = flow,
                isAccessible = isAccessible,
                liveQuote = liveQuote,
            ) ?: continue
            if (sale.netProfit < minResidual) continue
            if (best == null || saleScore(sale) > saleScore(best)) best = sale
        }
        return best
    }

    /** What selling [cargo] at [marketId] would earn after the trip there, from the commodities it buys; null if it buys none. */
    fun saleAt(
        marketId: String,
        cargo: Map<String, Int>,
        cargoCost: Float,
        requireImbalance: Boolean = false,
        flow: FlowUsage? = null,
        isAccessible: ((String) -> Boolean)? = null,
        liveQuote: ((String, String) -> CommodityQuote?)? = null,
    ): SaleCandidate? {
        val market = marketsById[marketId] ?: return null
        if (isAccessible != null && !isAccessible(marketId)) return null
        var revenue = 0f
        for ((c, quantity) in cargo) {
            if (quantity <= 0) continue
            val quote = if (liveQuote != null) liveQuote(marketId, c) else market.allowedQuote(c)
            if (quote == null || quote.unitSellPrice <= 0f) continue
            if (requireImbalance) {
                val deficit = (quote.deficit - (flow?.deficitUsed(marketId, c) ?: 0)).coerceAtLeast(0)
                if (deficit <= 0) continue
            }
            revenue += prices.sellTotal(market.id, c, quantity)
        }
        if (revenue <= 0f) return null
        val days = travel.daysFromFleet(market.id)
        val net = saleProfit(market.id, revenue, cargoCost)
        return SaleCandidate(market.id, revenue, net, net / max(days, 1f), max(days, 1f))
    }

    /** An existing leg can still sell its cargo at a black market closed to new routes. */
    fun saleProfit(marketId: String, revenue: Float, cargoCost: Float): Float =
        revenue - cargoCost - travelCost(travel.lyFromFleet(marketId))

    private fun saleScore(sale: SaleCandidate): Float = if (sale.netProfit >= 0f) sale.profitPerDay else sale.netProfit

    /** A source and destination, reached from where the search started. */
    private inner class Trip(val source: MarketView, val dest: MarketView, toSourceDays: Float, toSourceLy: Float) {
        val days: Float = max(toSourceDays + travel.days(source.id, dest.id), 1f)
        val ly: Float = toSourceLy + travel.ly(source.id, dest.id)
    }

    /** A trip and its best single lot's profit per day, by which trips are picked for [legFor]. */
    private class Opening(val trip: Trip, val score: Float)

    /** A single commodity prepared for multi-dimensional allocation on a specific [Trip]. */
    private class ItemSpec(
        val commodity: CommodityInfo,
        val cap: Int,
        val openingQty: Int,
        val imbalance: Int,
        val blackMarketBuy: Boolean,
        val blackMarketSale: Boolean,
        val buyAt: (Int) -> Float,
        val sellAt: (Int) -> Float,
    ) {
        val spacePerUnit: Float = if (commodity.storedAsFuel) 1f else commodity.cargoSpacePerUnit

        fun buy(q: Int): Float = if (q <= 0) 0f else buyAt(q)
        fun sell(q: Int): Float = if (q <= 0) 0f else sellAt(q)
        fun margin(q: Int): Float = if (q <= 0) 0f else sell(q) - buy(q)
        fun clearsPriceMargin(q: Int, minMargin: Float): Boolean = q <= 0 || margin(q) >= buy(q) * minMargin
        fun toLot(q: Int): Lot = Lot(commodity.id, q, buy(q), sell(q), blackMarketBuy, blackMarketSale)
    }

    /** The leg that fills the fleet's room and budget with the most profitable mix of commodities for [trip], if it pays. */
    private fun legFor(trip: Trip, budget: Float, flow: FlowUsage, diagnostics: SearchDiagnostics?): LegCandidate? {
        val capitalRate = budgetShadowPricePerDay * trip.days
        val candidates = packLotCandidates(trip, budget, flow, capitalRate)
        if (candidates.isEmpty()) return null

        var best: LegCandidate? = null
        var bestObjective = Float.NEGATIVE_INFINITY
        var firstRejection: String? = null
        var overBudgetInsurance = 0L
        var overBudgetCost = 0f
        for (lots in candidates) {
            val candidate = buildLegCandidate(trip, lots, budget, flow) { reason ->
                if (firstRejection == null) firstRejection = reason
            } ?: run {
                val c = lots.sumOf { it.buyCost.toDouble() }.toFloat()
                val ins = estimateInsurance(trip.dest.id, c, lots, travel.ly(trip.source.id, trip.dest.id))
                if (ins > 0L && c + ins.toFloat() > budget) {
                    overBudgetCost = c
                    overBudgetInsurance = ins
                }
                null
            } ?: continue
            val objective = lotObjective(lots, capitalRate)
            if (best == null ||
                candidate.riskScorePerDay > best.riskScorePerDay ||
                (candidate.riskScorePerDay == best.riskScorePerDay && objective > bestObjective)
            ) {
                best = candidate
                bestObjective = objective
            }
        }
        // When a near-limit leg only missed budget because of normal-mode insurance, retry with scaled cash.
        if (best == null && overBudgetInsurance > 0L && overBudgetCost > 0f) {
            val scaledBudget = (budget * (budget / (overBudgetCost + overBudgetInsurance.toFloat()))).coerceAtLeast(0f)
            if (scaledBudget in 1f..<budget) {
                for (lots in packLotCandidates(trip, scaledBudget, flow, capitalRate)) {
                    val candidate = buildLegCandidate(trip, lots, budget, flow) {} ?: continue
                    val objective = lotObjective(lots, capitalRate)
                    if (best == null ||
                        candidate.riskScorePerDay > best.riskScorePerDay ||
                        (candidate.riskScorePerDay == best.riskScorePerDay && objective > bestObjective)
                    ) {
                        best = candidate
                        bestObjective = objective
                    }
                }
            }
        }
        if (best == null) firstRejection?.let { diagnostics?.reject(it) }
        return best
    }

    private fun buildLegCandidate(
        trip: Trip,
        lots: List<Lot>,
        budget: Float,
        flow: FlowUsage,
        reject: (String) -> Unit,
    ): LegCandidate? {
        val margin = lots.sumOf { it.margin.toDouble() }.toFloat()
        val cost = lots.sumOf { it.buyCost.toDouble() }.toFloat()
        val insurance = estimateInsurance(trip.dest.id, cost, lots, travel.ly(trip.source.id, trip.dest.id))
        if (cost + insurance.toFloat() > budget) {
            reject("over_budget")
            return null
        }
        val net = margin - travelCost(trip.ly) - insurance.toFloat()
        if (net <= 0f) {
            reject("negative_net_profit")
            return null
        }
        // Prices drift while the cargo is under way: a thin margin on a long trip often ends in a loss.
        if (net < cost * settings.minMarginPerDay * trip.days) {
            reject("thin_for_trip_length")
            return null
        }
        // Enforce the execution floor on raw profit per day so bonuses cannot pick a leg that aborts on departure.
        val rawPerDay = net / trip.days
        val minRawPerDay = settings.minProfitPerDay * EXECUTION_MARGIN_FACTOR
        if (minRawPerDay > 0f && rawPerDay < minRawPerDay) {
            reject("below_min_profit")
            return null
        }
        // Each lot's bonus for easing an imbalance, weighted by what the lot earns.
        var economyMultiplier = lots.sumOf { (it.margin * economyBonus(it.commodityId, trip, flow)).toDouble() }.toFloat() / margin
        if (trip.dest.disrupted) economyMultiplier += settings.disruptionBonus
        val adjustedPerDay = rawPerDay * economyMultiplier
        if (adjustedPerDay <= settings.minProfitPerDay) {
            reject("below_min_profit")
            return null
        }

        val effectivePerDay = adjustedPerDay - budgetShadowPricePerDay * cost
        if (budgetShadowPricePerDay > 0f && effectivePerDay <= 0f) {
            reject("capital_cost")
            return null
        }

        val risk = riskMultiplier(trip.days, trip.source.disrupted || trip.dest.disrupted)
        return LegCandidate(
            leg = TradeLeg(trip.source.id, trip.dest.id, lots, net, trip.days, estimatedInsurance = insurance),
            adjustedProfitPerDay = adjustedPerDay,
            riskScorePerDay = effectivePerDay * risk,
        )
    }

    private fun estimateInsurance(destId: String, buyCost: Float, lots: List<Lot>, legLy: Float): Long {
        val fn = insuranceCost ?: return 0L
        if (buyCost <= 0f) return 0L
        var space = 0f
        for (lot in lots) {
            val info = commodityById[lot.commodityId]
            space += if (info?.storedAsFuel == true) lot.quantity.toFloat() else lot.quantity * (info?.cargoSpacePerUnit ?: 1f)
        }
        return fn(destId, buyCost, space, legLy).coerceAtLeast(0L)
    }

    /** Returns both the greedy and Lagrangian lot mixes so callers validate whole-trip constraints before choosing. */
    private fun packLotCandidates(trip: Trip, budget: Float, flow: FlowUsage, capitalRate: Float): List<List<Lot>> {
        val openingLots = ArrayList<Pair<CommodityInfo, Lot>>()
        var totalCargo = 0f
        var totalFuel = 0f
        var totalCost = 0f
        for (c in tradeable) {
            val lot = lotFor(c, trip.source, trip.dest, budget, flow, trip.days, null) ?: continue
            openingLots += c to lot
            if (c.storedAsFuel) totalFuel += lot.quantity else totalCargo += roomFor(c, lot.quantity)
            totalCost += lot.buyCost
        }
        if (openingLots.isEmpty()) return emptyList()

        val greedyLots = packGreedy(openingLots, trip, budget, flow, capitalRate)
        val anyBinding = totalCargo > logistics.cargoSpaceLeft || totalFuel > logistics.fuelSpaceLeft || totalCost > budget
        if (openingLots.size <= 1 || !anyBinding) {
            return if (greedyLots.isNotEmpty()) listOf(greedyLots) else emptyList()
        }

        val specs = openingLots.mapNotNull { (c, lot) -> specFor(c, lot.quantity, trip, budget, flow) }
        val dualLots = if (specs.size > 1) packLagrangian(specs, budget, capitalRate) else emptyList()
        return buildList(2) {
            if (dualLots.isNotEmpty()) add(dualLots)
            if (greedyLots.isNotEmpty()) add(greedyLots)
        }
    }

    private fun packGreedy(
        openingLots: List<Pair<CommodityInfo, Lot>>,
        trip: Trip,
        budget: Float,
        flow: FlowUsage,
        capitalRate: Float,
    ): List<Lot> {
        val options = openingLots.sortedByDescending { (c, lot) -> (lot.margin - capitalRate * lot.buyCost) / roomFor(c, lot.quantity) }
        var cargoLeft = logistics.cargoSpaceLeft
        var fuelLeft = logistics.fuelSpaceLeft
        var budgetLeft = budget
        val lots = ArrayList<Lot>()
        for ((commodity, best) in options) {
            val room = if (commodity.storedAsFuel) fuelLeft else cargoLeft
            val lot = shrink(commodity, trip, best, unitsIn(commodity, room), budgetLeft, flow) ?: continue
            lots += lot
            if (commodity.storedAsFuel) fuelLeft -= lot.quantity else cargoLeft -= roomFor(commodity, lot.quantity)
            budgetLeft -= lot.buyCost
        }
        return pruneSmallLots(lots)
    }

    private fun specFor(commodity: CommodityInfo, openingQty: Int, trip: Trip, budget: Float, flow: FlowUsage): ItemSpec? {
        val c = commodity.id
        val sourceQuote = trip.source.allowedQuote(c) ?: return null
        val destQuote = trip.dest.allowedQuote(c) ?: return null
        val maxByCapacity = logistics.unitsFor(commodity)
        val maxForMarketSize = sizeCap(min(trip.source.size, trip.dest.size))
        val capWithoutBudget = minOf(maxByCapacity, maxForMarketSize, sourceLeft(trip.source, c, flow), destLeft(trip.dest, c, flow))
        if (capWithoutBudget <= 0) return null
        val priorBuy = flow.pendingBuy(trip.source.id, c)
        val priorSell = flow.pendingSell(trip.dest.id, c)
        val buyFn = { q: Int -> prices.buyTotal(trip.source.id, c, q, priorBuy) }
        val sellFn = { q: Int -> prices.sellTotal(trip.dest.id, c, q, priorSell) }
        val cap = if (buyFn(capWithoutBudget) <= budget) capWithoutBudget else QuantitySearch.largest(capWithoutBudget) { buyFn(it) <= budget }
        if (cap <= 0) return null
        val imbalance = min(excessLeft(trip.source, c, flow), deficitLeft(trip.dest, c, flow))
        return ItemSpec(commodity, cap, min(openingQty, cap), imbalance, sourceQuote.blackMarket, destQuote.blackMarket, buyFn, sellFn)
    }

    /**
     * Decouples the cargo, fuel, and budget constraints via Lagrangian relaxation:
     * an outer bisection prices the shared budget, while inner bisections price each hold pool.
     */
    private fun packLagrangian(specs: List<ItemSpec>, budget: Float, capitalRate: Float): List<Lot> {
        val cargoSpecs = specs.filter { !it.commodity.storedAsFuel }
        val fuelSpecs = specs.filter { it.commodity.storedAsFuel }
        val cargoOpening = IntArray(cargoSpecs.size) { cargoSpecs[it].openingQty }
        val fuelOpening = IntArray(fuelSpecs.size) { fuelSpecs[it].openingQty }

        fun solveForMu(
            mu: Float,
            fillRemainder: Boolean,
            cargoLower: IntArray?,
            cargoUpper: IntArray?,
            fuelLower: IntArray?,
            fuelUpper: IntArray?,
            reuseOpening: Boolean = false,
        ): Triple<Map<ItemSpec, Int>, IntArray, IntArray> {
            val totalMu = capitalRate + mu
            val out = LinkedHashMap<ItemSpec, Int>()
            val (cargoSol, cargoUnconstrained) = solvePool(
                cargoSpecs, logistics.cargoSpaceLeft, totalMu, fillRemainder,
                cargoLower, cargoUpper, if (reuseOpening) cargoOpening else null,
            )
            val (fuelSol, fuelUnconstrained) = solvePool(
                fuelSpecs, logistics.fuelSpaceLeft, totalMu, fillRemainder,
                fuelLower, fuelUpper, if (reuseOpening) fuelOpening else null,
            )
            for ((spec, q) in cargoSol) out[spec] = q
            for ((spec, q) in fuelSol) out[spec] = q
            return Triple(out, cargoUnconstrained, fuelUnconstrained)
        }

        fun totalCost(alloc: Map<ItemSpec, Int>): Float =
            alloc.entries.sumOf { (spec, q) -> spec.buy(q).toDouble() }.toFloat()

        // Fast path: budget does not bind.
        val (sol0, cargoBound0, fuelBound0) = solveForMu(
            0f, fillRemainder = true, cargoLower = null, cargoUpper = null, fuelLower = null, fuelUpper = null, reuseOpening = true,
        )
        if (totalCost(sol0) <= budget) {
            return pruneSmallLots(sol0.mapNotNull { (spec, q) -> if (q > 0) spec.toLot(q) else null })
        }

        var muLo = 0f
        var muHi = INITIAL_MU
        var loCargoUpper = cargoBound0
        var loFuelUpper = fuelBound0
        var hiCargoLower: IntArray? = null
        var hiFuelLower: IntArray? = null
        var bestFeasible: Map<ItemSpec, Int>? = null
        var expand = 0
        while (expand < MAX_BOUND_EXPANSIONS) {
            val trialMu = min(muHi, MAX_MU)
            val (sol, nextCargo, nextFuel) = solveForMu(
                trialMu, fillRemainder = false, cargoLower = null, cargoUpper = loCargoUpper, fuelLower = null, fuelUpper = loFuelUpper,
            )
            if (totalCost(sol) <= budget) {
                bestFeasible = sol
                hiCargoLower = nextCargo
                hiFuelLower = nextFuel
                muHi = trialMu
                break
            }
            if (trialMu >= MAX_MU) break
            muLo = trialMu
            loCargoUpper = nextCargo
            loFuelUpper = nextFuel
            muHi = min(trialMu * 2f, MAX_MU)
            expand++
        }
        val seed = bestFeasible ?: return emptyList()
        var chosen = seed
        repeat(DUAL_BISECTION_ROUNDS) {
            val mid = (muLo + muHi) * 0.5f
            val (sol, midCargo, midFuel) = solveForMu(
                mid, fillRemainder = false, hiCargoLower, loCargoUpper, hiFuelLower, loFuelUpper,
            )
            if (totalCost(sol) <= budget) {
                chosen = sol
                hiCargoLower = midCargo
                hiFuelLower = midFuel
                muHi = mid
            } else {
                muLo = mid
                loCargoUpper = midCargo
                loFuelUpper = midFuel
            }
        }
        val filled = fillBudgetRemainder(specs, chosen, budget, capitalRate)
        return pruneSmallLots(filled.mapNotNull { (spec, q) -> if (q > 0) spec.toLot(q) else null })
    }

    private fun boundedMin(lower: Int): Int = max(1, lower - MONOTONE_SLACK)

    private fun boundedCap(spec: ItemSpec, bound: Int): Int =
        if (bound <= 0) 0 else min(spec.cap, bound + MONOTONE_SLACK)

    private fun solvePool(
        items: List<ItemSpec>,
        capacity: Float,
        totalMu: Float,
        fillRemainder: Boolean,
        lowerBounds: IntArray?,
        upperBounds: IntArray?,
        presetUnconstrained: IntArray?,
    ): Pair<List<Pair<ItemSpec, Int>>, IntArray> {
        if (items.isEmpty() || capacity <= 0f) return emptyList<Pair<ItemSpec, Int>>() to IntArray(items.size)
        val unconstrainedQty = presetUnconstrained ?: IntArray(items.size) { i ->
            val maxQ = if (upperBounds != null) boundedCap(items[i], upperBounds[i]) else items[i].cap
            val minQ = if (lowerBounds != null) boundedMin(lowerBounds[i]) else 1
            optimalQuantity(items[i], totalMu, 0f, minQ = minQ, maxQ = maxQ, coarse = true)
        }
        var used0 = 0f
        for (i in items.indices) used0 += items[i].spacePerUnit * unconstrainedQty[i]
        if (used0 <= capacity) {
            val sol = items.indices.mapNotNull { i -> unconstrainedQty[i].takeIf { it > 0 }?.let { items[i] to it } }
            return sol to unconstrainedQty
        }
        if (items.size == 1) {
            val spec = items[0]
            val fit = min(spec.cap, unitsIn(spec.commodity, capacity))
            val maxQ = if (upperBounds != null) min(fit, boundedCap(spec, upperBounds[0])) else fit
            val minQ = if (lowerBounds != null) min(maxQ, boundedMin(lowerBounds[0])) else 1
            val q = optimalQuantity(spec, totalMu, 0f, minQ = minQ, maxQ = maxQ)
            return (if (q > 0) listOf(spec to q) else emptyList()) to unconstrainedQty
        }

        var lambdaLo = 0f
        var lambdaHi = 0f
        for (i in items.indices) {
            val q = unconstrainedQty[i]
            if (q <= 0) continue
            val spec = items[i]
            val rate = ((spec.margin(q) - totalMu * spec.buy(q)) / max(spec.spacePerUnit * q, 1e-4f)).coerceAtLeast(0.01f)
            if (rate > lambdaHi) lambdaHi = rate
        }
        if (lambdaHi <= 0f) return emptyList<Pair<ItemSpec, Int>>() to unconstrainedQty

        var loBounds = unconstrainedQty
        var hiBounds: IntArray? = null
        var bestFeasible: List<Pair<ItemSpec, Int>> = emptyList()
        var expand = 0
        while (expand < MAX_BOUND_EXPANSIONS) {
            val trialQty = IntArray(items.size) { i ->
                optimalQuantity(items[i], totalMu, lambdaHi, minQ = 1, maxQ = boundedCap(items[i], loBounds[i]), coarse = true)
            }
            var used = 0f
            for (i in items.indices) used += items[i].spacePerUnit * trialQty[i]
            if (used <= capacity) {
                bestFeasible = items.indices.mapNotNull { i -> trialQty[i].takeIf { it > 0 }?.let { items[i] to it } }
                hiBounds = trialQty
                break
            }
            lambdaLo = lambdaHi
            loBounds = trialQty
            lambdaHi *= 2f
            expand++
        }
        repeat(DUAL_BISECTION_ROUNDS) {
            val mid = (lambdaLo + lambdaHi) * 0.5f
            val curHi = hiBounds
            val trialQty = IntArray(items.size) { i ->
                val maxQ = boundedCap(items[i], loBounds[i])
                val minQ = if (curHi != null) boundedMin(curHi[i]) else 1
                optimalQuantity(items[i], totalMu, mid, minQ = minQ, maxQ = maxQ, coarse = true)
            }
            var used = 0f
            for (i in items.indices) used += items[i].spacePerUnit * trialQty[i]
            if (used <= capacity) {
                bestFeasible = items.indices.mapNotNull { i -> trialQty[i].takeIf { it > 0 }?.let { items[i] to it } }
                hiBounds = trialQty
                lambdaHi = mid
            } else {
                lambdaLo = mid
                loBounds = trialQty
            }
        }
        val finalSol = if (fillRemainder) fillPoolRemainder(items, bestFeasible, capacity, totalMu) else bestFeasible
        return finalSol to unconstrainedQty
    }

    private fun coarseGrid(spec: ItemSpec): Int = when {
        spec.cap >= 1024 -> 16
        spec.cap >= 256 -> 8
        spec.cap >= 64 -> 4
        else -> 1
    }

    private fun optimalQuantity(
        spec: ItemSpec,
        totalMu: Float,
        lambda: Float,
        minQ: Int = 1,
        maxQ: Int = spec.cap,
        coarse: Boolean = false,
    ): Int {
        if (maxQ <= 0) return 0
        fun obj(q: Int): Float = spec.margin(q) - totalMu * spec.buy(q) - lambda * spec.spacePerUnit * q
        val step = if (coarse) coarseGrid(spec) else 1
        var q = QuantitySearch.peakOnGrid(minQ, maxQ, step, ::obj)
        if (q <= 0 || obj(q) <= 0f || spec.margin(q) <= 0f) return 0
        if (q > spec.imbalance && !spec.clearsPriceMargin(q, settings.priceTradeMinMargin)) {
            val priceTraded = QuantitySearch.largestRobust(q) { spec.clearsPriceMargin(it, settings.priceTradeMinMargin) }
            q = max(priceTraded, min(q, spec.imbalance))
            if (q <= 0 || obj(q) <= 0f || spec.margin(q) <= 0f) return 0
        }
        return q
    }

    private fun probeSteps(maxAdd: Int): IntArray {
        val out = ArrayList<Int>(5)
        for (step in REMAINDER_PROBES) {
            if (step < maxAdd) out += step
        }
        if (maxAdd > 0) out += maxAdd
        return out.toIntArray()
    }

    /** Patches discrete rounding slack inside one capacity pool by highest marginal objective per unit of room. */
    private fun fillPoolRemainder(
        items: List<ItemSpec>,
        initial: List<Pair<ItemSpec, Int>>,
        capacity: Float,
        totalMu: Float,
    ): List<Pair<ItemSpec, Int>> {
        val qty = LinkedHashMap<ItemSpec, Int>(items.size)
        for ((spec, q) in initial) qty[spec] = q
        var remaining = capacity - items.sumOf { ((qty[it] ?: 0) * it.spacePerUnit).toDouble() }.toFloat()
        val blocked = HashSet<ItemSpec>()
        val maxPasses = items.size * 3
        var pass = 0
        while (remaining > 0f && pass++ < maxPasses) {
            fun obj(spec: ItemSpec, q: Int): Float = spec.margin(q) - totalMu * spec.buy(q)
            data class PoolCandidate(val spec: ItemSpec, val cur: Int, val maxAdd: Int, val bestAdd: Int, val rate: Float)
            val candidates = items.mapNotNull { spec ->
                if (spec in blocked) return@mapNotNull null
                val cur = qty[spec] ?: 0
                val maxAdd = min(spec.cap - cur, unitsIn(spec.commodity, remaining))
                if (maxAdd <= 0) return@mapNotNull null
                val baseObj = obj(spec, cur)
                var bestRate = 0f
                var bestAdd = 0
                for (step in probeSteps(maxAdd)) {
                    val next = sanitizeAddedQuantity(spec, cur, cur + step, totalMu)
                    if (next <= cur) continue
                    val avgRate = (obj(spec, next) - baseObj) / ((next - cur) * spec.spacePerUnit)
                    if (avgRate > bestRate) {
                        bestRate = avgRate
                        bestAdd = next - cur
                    }
                }
                if (bestAdd <= 0 || bestRate <= 0f) null else PoolCandidate(spec, cur, maxAdd, bestAdd, bestRate)
            }.sortedByDescending { it.rate }
            val top = candidates.firstOrNull() ?: break
            val spec = top.spec
            val cur = top.cur
            val maxAdd = top.maxAdd
            val floorRate = candidates.getOrNull(1)?.rate ?: 0f
            val baseObj = obj(spec, cur)
            var add = top.bestAdd
            if (maxAdd > top.bestAdd) {
                if (floorRate <= 0f) {
                    val peakAdd = QuantitySearch.peak(maxAdd) { k -> obj(spec, cur + k) }
                    if (obj(spec, cur + peakAdd) > obj(spec, cur + add)) add = peakAdd
                } else {
                    val anchorObj = obj(spec, cur + top.bestAdd)
                    val extended = QuantitySearch.largestRobust(maxAdd) { k ->
                        if (k <= top.bestAdd) true
                        else obj(spec, cur + k) - anchorObj >= floorRate * (k - top.bestAdd) * spec.spacePerUnit
                    }
                    if (extended > add) add = extended
                    val lo = max(top.bestAdd, add - REMAINDER_NEIGHBOR_CHECK)
                    val hi = min(maxAdd, add + REMAINDER_NEIGHBOR_CHECK)
                    for (k in hi downTo lo) {
                        if (obj(spec, cur + k) - anchorObj >= floorRate * (k - top.bestAdd) * spec.spacePerUnit) {
                            add = k
                            break
                        }
                    }
                }
            }
            val next = sanitizeAddedQuantity(spec, cur, cur + add, totalMu)
            if (next <= cur || obj(spec, next) <= baseObj) {
                blocked += spec
                continue
            }
            qty[spec] = next
            remaining -= (next - cur) * spec.spacePerUnit
        }
        return qty.entries.mapNotNull { (spec, q) -> if (q > 0) spec to q else null }
    }

    /** Patches discrete budget slack after Lagrangian bisection by highest incremental return on cost. */
    private fun fillBudgetRemainder(
        specs: List<ItemSpec>,
        initial: Map<ItemSpec, Int>,
        budget: Float,
        capitalRate: Float,
    ): Map<ItemSpec, Int> {
        val qty = LinkedHashMap<ItemSpec, Int>(specs.size)
        for ((spec, q) in initial) qty[spec] = q
        var budgetLeft = budget - specs.sumOf { spec -> spec.buy(qty[spec] ?: 0).toDouble() }.toFloat()
        var cargoLeft = logistics.cargoSpaceLeft - specs.filter { !it.commodity.storedAsFuel }
            .sumOf { ((qty[it] ?: 0) * it.spacePerUnit).toDouble() }.toFloat()
        var fuelLeft = logistics.fuelSpaceLeft - specs.filter { it.commodity.storedAsFuel }
            .sumOf { (qty[it] ?: 0).toDouble() }.toFloat()
        val blocked = HashSet<ItemSpec>()
        val maxPasses = specs.size * 3
        var pass = 0
        while (budgetLeft > 0f && pass++ < maxPasses) {
            fun obj(spec: ItemSpec, q: Int): Float = spec.margin(q) - capitalRate * spec.buy(q)
            data class BudgetCandidate(val spec: ItemSpec, val cur: Int, val maxAdd: Int, val baseCost: Float, val bestAdd: Int, val roi: Float)
            val ranked = specs.mapNotNull { spec ->
                if (spec in blocked) return@mapNotNull null
                val cur = qty[spec] ?: 0
                val poolLeft = if (spec.commodity.storedAsFuel) fuelLeft else cargoLeft
                val maxByRoom = min(spec.cap - cur, unitsIn(spec.commodity, poolLeft))
                if (maxByRoom <= 0) return@mapNotNull null
                val baseCost = spec.buy(cur)
                val maxAdd = if (spec.buy(cur + maxByRoom) - baseCost <= budgetLeft) maxByRoom
                else QuantitySearch.largest(maxByRoom) { k -> spec.buy(cur + k) - baseCost <= budgetLeft }
                if (maxAdd <= 0) return@mapNotNull null
                val baseObj = obj(spec, cur)
                var bestRoi = 0f
                var bestAdd = 0
                for (step in probeSteps(maxAdd)) {
                    val next = sanitizeAddedQuantity(spec, cur, cur + step, capitalRate)
                    if (next <= cur) continue
                    val addedCost = spec.buy(next) - baseCost
                    if (addedCost > budgetLeft) continue
                    val roi = (obj(spec, next) - baseObj) / max(addedCost, 1f)
                    if (roi > bestRoi) {
                        bestRoi = roi
                        bestAdd = next - cur
                    }
                }
                if (bestAdd <= 0 || bestRoi <= 0f) null else BudgetCandidate(spec, cur, maxAdd, baseCost, bestAdd, bestRoi)
            }.sortedByDescending { it.roi }
            val top = ranked.firstOrNull() ?: break
            val spec = top.spec
            val cur = top.cur
            val maxAdd = top.maxAdd
            val baseCost = top.baseCost
            val floorRoi = ranked.getOrNull(1)?.roi ?: 0f
            var add = top.bestAdd
            if (maxAdd > top.bestAdd) {
                if (floorRoi <= 0f) {
                    val peakAdd = QuantitySearch.peak(maxAdd) { k -> obj(spec, cur + k) }
                    if (obj(spec, cur + peakAdd) > obj(spec, cur + add)) add = peakAdd
                } else {
                    val anchorObj = obj(spec, cur + top.bestAdd)
                    val anchorCost = spec.buy(cur + top.bestAdd)
                    val extended = QuantitySearch.largestRobust(maxAdd) { k ->
                        if (k <= top.bestAdd) true
                        else {
                            val dCost = max(spec.buy(cur + k) - anchorCost, 1f)
                            (obj(spec, cur + k) - anchorObj) / dCost >= floorRoi
                        }
                    }
                    if (extended > add) add = extended
                    val lo = max(top.bestAdd, add - REMAINDER_NEIGHBOR_CHECK)
                    val hi = min(maxAdd, add + REMAINDER_NEIGHBOR_CHECK)
                    for (k in hi downTo lo) {
                        val dCost = max(spec.buy(cur + k) - anchorCost, 1f)
                        if ((obj(spec, cur + k) - anchorObj) / dCost >= floorRoi) {
                            add = k
                            break
                        }
                    }
                }
            }
            val next = sanitizeAddedQuantity(spec, cur, cur + add, capitalRate)
            if (next <= cur) {
                blocked += spec
                continue
            }
            val addedCost = spec.buy(next) - baseCost
            if (addedCost > budgetLeft) {
                blocked += spec
                continue
            }
            qty[spec] = next
            budgetLeft -= addedCost
            if (spec.commodity.storedAsFuel) fuelLeft -= (next - cur) else cargoLeft -= (next - cur) * spec.spacePerUnit
        }
        return qty
    }

    private fun sanitizeAddedQuantity(spec: ItemSpec, cur: Int, target: Int, totalMu: Float): Int {
        var next = target
        if (next > spec.imbalance && !spec.clearsPriceMargin(next, settings.priceTradeMinMargin)) {
            val priceTraded = QuantitySearch.largestRobust(next) { spec.clearsPriceMargin(it, settings.priceTradeMinMargin) }
            next = max(priceTraded, min(next, spec.imbalance))
        }
        if (next <= cur) return cur
        val curObj = spec.margin(cur) - totalMu * spec.buy(cur)
        val nextObj = spec.margin(next) - totalMu * spec.buy(next)
        return if (nextObj > curObj && spec.margin(next) > 0f) next else cur
    }

    /** A commodity adding a sliver to the trip is not worth its own line in the trade history. */
    private fun pruneSmallLots(raw: List<Lot>): List<Lot> {
        val lots = ArrayList(raw)
        val packed = lots.sumOf { it.margin.toDouble() }.toFloat()
        lots.removeAll { it.margin < packed * MIN_LOT_SHARE }
        return lots
    }

    private fun lotObjective(lots: List<Lot>, capitalRate: Float): Float =
        lots.sumOf { (it.margin - capitalRate * it.buyCost).toDouble() }.toFloat()

    /** The most profitable lot of [commodity] from [source] to [dest] that fits the fleet's free room and [budget]. */
    private fun lotFor(
        commodity: CommodityInfo,
        source: MarketView,
        dest: MarketView,
        budget: Float,
        flow: FlowUsage,
        tripDays: Float,
        diagnostics: SearchDiagnostics?,
    ): Lot? {
        fun reject(reason: String): Lot? {
            diagnostics?.reject(reason)
            return null
        }
        val c = commodity.id
        if (source.id == dest.id) return reject("same_market")
        val sourceQuote = source.allowedQuote(c) ?: return reject("no_quote")
        val destQuote = dest.allowedQuote(c) ?: return reject("no_quote")
        // Allow a 1-credit slack on unit quotes: floored 1-unit prices can tie even when a larger batch profits.
        if (destQuote.unitSellPrice + 1f <= sourceQuote.unitBuyPrice) return reject("no_margin")

        val maxByCapacity = logistics.unitsFor(commodity)
        val maxForMarketSize = sizeCap(min(source.size, dest.size))
        val capWithoutBudget = minOf(maxByCapacity, maxForMarketSize, sourceLeft(source, c, flow), destLeft(dest, c, flow))
        if (capWithoutBudget <= 0) return reject("no_quantity")

        val priorBuy = flow.pendingBuy(source.id, c)
        val priorSell = flow.pendingSell(dest.id, c)
        val capitalRate = budgetShadowPricePerDay * tripDays
        fun buy(q: Int) = prices.buyTotal(source.id, c, q, priorBuy)
        fun sell(q: Int) = prices.sellTotal(dest.id, c, q, priorSell)
        fun margin(q: Int) = sell(q) - buy(q)
        fun objective(q: Int) = margin(q) - buy(q) * capitalRate
        fun clearsPriceMargin(q: Int) = margin(q) >= buy(q) * settings.priceTradeMinMargin

        val maxQuantity = if (buy(capWithoutBudget) <= budget) capWithoutBudget
        else QuantitySearch.largest(capWithoutBudget) { buy(it) <= budget }
        if (maxQuantity <= 0) return reject("over_budget")

        var quantity = QuantitySearch.peak(maxQuantity, ::objective)
        if (margin(quantity) <= 0f) return reject("no_trade_margin")
        if (capitalRate > 0f && objective(quantity) <= 0f) return reject("capital_cost")
        val imbalance = min(excessLeft(source, c, flow), deficitLeft(dest, c, flow))
        if (quantity > imbalance && !clearsPriceMargin(quantity)) {
            val priceTraded = QuantitySearch.largestRobust(quantity, ::clearsPriceMargin)
            quantity = max(priceTraded, min(quantity, imbalance))
            if (quantity <= 0) return reject("thin_price_margin")
        }
        val cost = buy(quantity)
        val rev = sell(quantity)
        if (rev - cost <= 0f) return reject("no_trade_margin")
        if (capitalRate > 0f && rev - cost * (1f + capitalRate) <= 0f) return reject("capital_cost")
        return Lot(c, quantity, cost, rev, sourceQuote.blackMarket, destQuote.blackMarket)
    }

    /** [lot] cut down to [maxUnits] and [budget]. Below its peak a lot earns less the smaller it is, so the largest that fits is best. */
    private fun shrink(commodity: CommodityInfo, trip: Trip, lot: Lot, maxUnits: Int, budget: Float, flow: FlowUsage): Lot? {
        if (lot.quantity <= maxUnits && lot.buyCost <= budget) return lot
        val c = commodity.id
        val priorBuy = flow.pendingBuy(trip.source.id, c)
        val priorSell = flow.pendingSell(trip.dest.id, c)
        val capitalRate = budgetShadowPricePerDay * trip.days
        fun buy(q: Int) = prices.buyTotal(trip.source.id, c, q, priorBuy)
        fun sell(q: Int) = prices.sellTotal(trip.dest.id, c, q, priorSell)
        fun clearsPriceMargin(q: Int) = sell(q) - buy(q) >= buy(q) * settings.priceTradeMinMargin
        var quantity = min(lot.quantity, maxUnits)
        if (quantity > 0 && buy(quantity) > budget) quantity = QuantitySearch.largest(quantity) { buy(it) <= budget }
        if (quantity <= 0) return null
        val imbalance = min(excessLeft(trip.source, c, flow), deficitLeft(trip.dest, c, flow))
        if (quantity > imbalance && !clearsPriceMargin(quantity)) {
            val priceTraded = QuantitySearch.largestRobust(quantity, ::clearsPriceMargin)
            quantity = max(priceTraded, min(quantity, imbalance))
            if (quantity <= 0) return null
        }
        val cost = buy(quantity)
        val rev = sell(quantity)
        if (rev - cost <= 0f) return null
        if (capitalRate > 0f && rev - cost * (1f + capitalRate) <= 0f) return null
        return lot.copy(quantity = quantity, buyCost = cost, sellRevenue = rev)
    }

    /** 1 plus the bonuses for buying where [c] is in excess and selling where it is short. */
    private fun economyBonus(c: String, trip: Trip, flow: FlowUsage): Float =
        1f + settings.excessBonusMax * (excessLeft(trip.source, c, flow) / 10f).coerceIn(0f, 1f) +
            settings.deficitBonusMax * (deficitLeft(trip.dest, c, flow) / 10f).coerceIn(0f, 1f)

    private fun roomFor(commodity: CommodityInfo, quantity: Int): Float =
        if (commodity.storedAsFuel) quantity.toFloat() else quantity * commodity.cargoSpacePerUnit

    private fun unitsIn(commodity: CommodityInfo, room: Float): Int =
        if (commodity.storedAsFuel) room.toInt() else (room / commodity.cargoSpacePerUnit).toInt()

    /** The fuel Nexerelin charges for flying [ly] light-years through hyperspace. */
    private fun travelCost(ly: Float): Float = logistics.fuelPerLy * ly * fuelUnitCost

    private fun riskMultiplier(days: Float, disrupted: Boolean): Float {
        val perDay = settings.uncertaintyPenaltyPerDay
        if (perDay <= 0f) return 1f
        val disruption = if (disrupted) 1.5f else 1f
        return 1f / (1f + days * perDay * disruption)
    }

    private fun sizeCap(size: Int): Int = size * size * settings.quantityQuadratic + size * settings.quantityLinear

    private fun excessLeft(m: MarketView, c: String, flow: FlowUsage): Int =
        ((m.allowedQuote(c)?.excess ?: 0) - flow.excessUsed(m.id, c)).coerceAtLeast(0)

    private fun deficitLeft(m: MarketView, c: String, flow: FlowUsage): Int =
        ((m.allowedQuote(c)?.deficit ?: 0) - flow.deficitUsed(m.id, c)).coerceAtLeast(0)

    private fun sourceLeft(m: MarketView, c: String, flow: FlowUsage): Int {
        val quote = m.allowedQuote(c) ?: return 0
        val shelf = (quote.shelf - flow.reserved(m.id, c)).coerceAtLeast(0)
        if (shelf <= 0) return 0
        val cap = if (!settings.imbalancesOnly && quote.supplied) max(quote.excess.coerceAtLeast(0), sizeCap(m.size))
        else quote.excess.coerceAtLeast(0)
        return min(shelf, (cap - flow.excessUsed(m.id, c)).coerceAtLeast(0))
    }

    private fun destLeft(m: MarketView, c: String, flow: FlowUsage): Int {
        val quote = m.allowedQuote(c) ?: return 0
        val cap = if (!settings.imbalancesOnly && quote.demanded) max(quote.deficit.coerceAtLeast(0), sizeCap(m.size))
        else quote.deficit.coerceAtLeast(0)
        return (cap - flow.deficitUsed(m.id, c)).coerceAtLeast(0)
    }

    private fun effectiveUnitBuyPrice(m: MarketView, c: String, flow: FlowUsage): Float {
        val quote = m.allowedQuote(c) ?: return Float.MAX_VALUE
        val prior = flow.pendingBuy(m.id, c)
        if (prior <= 0) return quote.unitBuyPrice
        val probe = min(sourceLeft(m, c, flow), PROBE_UNITS)
        if (probe <= 0) return Float.MAX_VALUE
        return prices.buyTotal(m.id, c, probe, prior) / probe
    }

    private fun effectiveUnitSellPrice(m: MarketView, c: String, flow: FlowUsage): Float {
        val quote = m.allowedQuote(c) ?: return 0f
        val prior = flow.pendingSell(m.id, c)
        if (prior <= 0) return quote.unitSellPrice
        val probe = min(destLeft(m, c, flow), PROBE_UNITS)
        if (probe <= 0) return 0f
        return prices.sellTotal(m.id, c, probe, prior) / probe
    }

    private fun topDestinations(candidates: List<MarketView>, c: String, flow: FlowUsage): List<MarketView> =
        candidates
            .mapNotNull { m ->
                if (destLeft(m, c, flow) <= 0) return@mapNotNull null
                val price = effectiveUnitSellPrice(m, c, flow)
                if (price > 0f) m to price else null
            }
            .sortedByDescending { it.second }
            .map { it.first }

    /** The [count] cheapest sources plus up to [NEAREST_SAMPLES] of the nearest ones. */
    private fun cheapestPlusNearest(
        sources: List<MarketView>,
        c: String,
        nearest: List<MarketView>,
        count: Int,
        flow: FlowUsage,
        eligible: (MarketView) -> Boolean,
    ): Collection<MarketView> =
        topPlusNearest(sources.sortedBy { effectiveUnitBuyPrice(it, c, flow) }, count, nearest, eligible)

    private fun topPlusNearest(
        ranked: List<MarketView>,
        count: Int,
        nearest: List<MarketView>,
        eligible: (MarketView) -> Boolean,
    ): Collection<MarketView> {
        val selected = LinkedHashSet(ranked.take(count))
        val limit = count + min(NEAREST_SAMPLES, count)
        for (m in nearest) {
            if (selected.size >= limit) break
            if (m !in selected && eligible(m)) selected.add(m)
        }
        return selected
    }

    companion object {
        /** Relaxes planning profit and margin hurdles during execution; also bounds raw profit/day before bonuses. */
        const val EXECUTION_MARGIN_FACTOR = 0.5f

        /** Nearby markets considered even when they are not among the best-priced ones. */
        const val NEAREST_SAMPLES = 3

        /** Trips filled with every commodity they can carry, per leg asked for; mixing can lift a trip past better single lots. */
        const val PAIRS_PER_CANDIDATE = 2

        /** The least share of a trip's margin a lot must earn to be carried. */
        const val MIN_LOT_SHARE = 0.05f

        /** Batch size used to probe marginal unit prices when ranking markets with pending claims. */
        const val PROBE_UNITS = 100

        /** Lagrangian bisection parameters for coupling cargo, fuel, and budget constraints. */
        const val DUAL_BISECTION_ROUNDS = 7
        const val MAX_BOUND_EXPANSIONS = 16
        const val INITIAL_MU = 0.1f
        const val MAX_MU = 100f
        const val MONOTONE_SLACK = 16
        const val REMAINDER_NEIGHBOR_CHECK = 2
        private val REMAINDER_PROBES = intArrayOf(1, 2, 4, 8)

        /** Backhaul search bounds for carrying cargo en route to a relocation target. */
        const val BACKHAUL_MIN_SOURCE_LY = 12f
        const val BACKHAUL_NEAREST_SOURCES = 3
        const val BACKHAUL_DETOUR_FACTOR = 1.25f
        const val BACKHAUL_DETOUR_SLACK_LY = 5f
        const val BACKHAUL_MARGIN_FACTOR = 0.5f
        const val UNREACHABLE_LY = 1e6f
    }
}
