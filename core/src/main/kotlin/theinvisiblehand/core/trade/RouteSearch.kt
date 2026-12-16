package theinvisiblehand.core.trade

import theinvisiblehand.core.settings.SearchSettings
import java.util.PriorityQueue
import kotlin.math.max
import kotlin.math.min

/** One buy-at-source, sell-at-destination trip. */
data class TradeLeg(
    val sourceId: String,
    val destId: String,
    val commodityId: String,
    val quantity: Int,
    val buyCost: Float,
    val sellRevenue: Float,
    /** Trade margin minus the fuel Nexerelin charges for the trip. */
    val netProfit: Float,
    val days: Float,
) {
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
    var pairsChecked: Int = 0

    internal fun reject(reason: String) {
        rejections.merge(reason, 1) { a, b -> a + b }
    }

    override fun toString(): String = "checked=$pairsChecked rejected=$rejections"
}

/**
 * Finds profitable legs among [markets].
 *
 * A source sells up to its excess; unless [SearchSettings.imbalancesOnly] is set, a source that has the
 * commodity at all may also sell up to its market-size cap. Destinations work the same way with
 * shortage and demand. What other legs already claimed (the [FlowUsage] passed to each query) is
 * subtracted from both. Within those limits a leg trades the quantity with the largest margin: buying more
 * raises the price paid and selling more lowers the price received, so a full hold can earn less than part of one.
 *
 * Trading beyond excess or shortage relies on prices that only the game's next economy update corrects,
 * so it is allowed only on a market side nobody has claimed (claims include recent trades), and only
 * when the trade margin clears [SearchSettings.priceTradeMinMargin] of the purchase cost.
 *
 * The only trip cost is fuel: Nexerelin charges a task group for the fuel it burns in hyperspace, while its
 * maintenance is charged every month whether it trades or not.
 */
class RouteSearch(
    markets: List<MarketView>,
    private val commodities: Collection<CommodityInfo>,
    private val travel: TravelModel,
    private val prices: PriceModel,
    private val logistics: FleetLogistics,
    private val fuelUnitCost: Float,
    private val settings: SearchSettings,
) {
    private val markets: List<MarketView> = markets.filter { it.id !in settings.marketBlacklist }
    private val marketsById: Map<String, MarketView> = this.markets.associateBy { it.id }
    private val tradeable: List<CommodityInfo> = commodities.filter { c ->
        (if (c.storedAsFuel) settings.tradeFuel else c.cargoSpacePerUnit > 0f) &&
            c.id !in settings.commodityBlacklist
    }

    fun market(id: String): MarketView? = marketsById[id]

    /**
     * Returns up to [limit] legs ranked by risk-adjusted profit per day.
     * [budget] caps the purchase price of a single leg.
     */
    fun candidates(
        origin: SearchOrigin,
        budget: Float,
        flow: FlowUsage,
        limit: Int,
        diagnostics: SearchDiagnostics? = null,
    ): List<LegCandidate> {
        if (budget <= 0f || limit <= 0) return emptyList()
        val originMarket = (origin as? SearchOrigin.AtMarket)?.let { marketsById[it.marketId] ?: return emptyList() }
        val best = PriorityQueue<LegCandidate>(compareBy { it.riskScorePerDay })

        val nearestToOrigin: List<MarketView> by lazy {
            if (originMarket == null) markets.sortedBy { travel.lyFromFleet(it.id) }
            else markets.filter { it.id != originMarket.id }.sortedBy { travel.ly(originMarket.id, it.id) }
        }

        for (commodity in tradeable) {
            val c = commodity.id
            val sources: Collection<MarketView>
            val dests: Collection<MarketView>
            if (originMarket == null) {
                val sellers = markets.filter { m -> m.quote(c)?.let { it.unitBuyPrice > 0f } == true && sourceLeft(m, c, flow) > 0 }
                if (sellers.isEmpty()) continue
                sources = cheapestPlusNearest(sellers, c, nearestToOrigin, settings.maxSourcesPerCommodity) { m ->
                    m.quote(c)?.let { it.unitBuyPrice > 0f } == true && sourceLeft(m, c, flow) > 0
                }
                dests = topDestinations(markets, c, flow).take(settings.maxDestsPerCommodity)
            } else {
                val q = originMarket.quote(c) ?: continue
                if (q.unitBuyPrice <= 0f || sourceLeft(originMarket, c, flow) <= 0) continue
                sources = listOf(originMarket)
                val candidatesDests = topDestinations(markets.filter { it.id != originMarket.id }, c, flow)
                dests = topPlusNearest(candidatesDests, settings.maxDestsPerCommodity, nearestToOrigin) { m ->
                    m.quote(c)?.let { it.unitSellPrice > 0f } == true && destLeft(m, c, flow) > 0
                }
            }
            if (dests.isEmpty()) continue

            for (source in sources) {
                val toSourceDays = if (originMarket == null) travel.daysFromFleet(source.id) else 0f
                val toSourceLy = if (originMarket == null) travel.lyFromFleet(source.id) else 0f
                for (dest in dests) {
                    diagnostics?.let { it.pairsChecked++ }
                    val candidate = evaluate(commodity, source, dest, toSourceDays, toSourceLy, budget, flow, diagnostics)
                    if (candidate != null) {
                        best.add(candidate)
                        if (best.size > limit) best.poll()
                    }
                }
            }
        }
        return best.sortedByDescending { it.riskScorePerDay }
    }

    /**
     * The best market to sell [quantity] units the fleet already holds. Profitable sales are ranked by
     * net profit per day. When every sale loses money the smallest loss wins regardless of distance:
     * dividing a loss by travel days would make far markets look better, and a fleet chasing them
     * would turn around as soon as the other market became the far one.
     */
    fun bestSaleFor(commodityId: String, quantity: Int, cargoCost: Float, exclude: Set<String> = emptySet()): SaleCandidate? {
        if (quantity <= 0) return null
        var best: SaleCandidate? = null
        for (market in markets) {
            if (market.id in exclude) continue
            val sale = saleAt(market.id, commodityId, quantity, cargoCost) ?: continue
            if (best == null || saleScore(sale) > saleScore(best)) best = sale
        }
        return best
    }

    /** What selling [quantity] held units at [marketId] would earn after the trip there; null if it does not buy them. */
    fun saleAt(marketId: String, commodityId: String, quantity: Int, cargoCost: Float): SaleCandidate? {
        val market = marketsById[marketId] ?: return null
        if (quantity <= 0 || (market.quote(commodityId)?.unitSellPrice ?: 0f) <= 0f) return null
        val revenue = prices.sellTotal(market.id, commodityId, quantity)
        if (revenue <= 0f) return null
        val days = travel.daysFromFleet(market.id)
        val net = revenue - cargoCost - travelCost(travel.lyFromFleet(market.id))
        return SaleCandidate(market.id, revenue, net, net / max(days, 1f), max(days, 1f))
    }

    private fun saleScore(sale: SaleCandidate): Float = if (sale.netProfit >= 0f) sale.profitPerDay else sale.netProfit

    private fun evaluate(
        commodity: CommodityInfo,
        source: MarketView,
        dest: MarketView,
        toSourceDays: Float,
        toSourceLy: Float,
        budget: Float,
        flow: FlowUsage,
        diagnostics: SearchDiagnostics?,
    ): LegCandidate? {
        fun reject(reason: String): LegCandidate? {
            diagnostics?.reject(reason)
            return null
        }
        val c = commodity.id
        if (source.id == dest.id) return reject("same_market")
        val sourceQuote = source.quote(c) ?: return reject("no_quote")
        val destQuote = dest.quote(c) ?: return reject("no_quote")
        if (destQuote.unitSellPrice - sourceQuote.unitBuyPrice <= 0f) return reject("no_margin")

        val maxByCapacity = logistics.unitsFor(commodity)
        // An upper bound: the price per unit only rises with the quantity bought.
        val maxByBudget = (budget / sourceQuote.unitBuyPrice).toInt()
        val maxForMarketSize = sizeCap(min(source.size, dest.size))
        val maxQuantity = minOf(maxByCapacity, maxByBudget, maxForMarketSize, sourceLeft(source, c, flow), destLeft(dest, c, flow))
        if (maxQuantity <= 0) return reject("no_quantity")

        fun buy(q: Int) = prices.buyTotal(source.id, c, q)
        fun margin(q: Int) = prices.sellTotal(dest.id, c, q) - buy(q)
        fun clearsPriceMargin(q: Int) = margin(q) >= buy(q) * settings.priceTradeMinMargin

        var quantity = QuantitySearch.peak(maxQuantity, ::margin)
        if (margin(quantity) <= 0f) return reject("no_trade_margin")
        // Below the peak the margin falls with the quantity, so the largest affordable quantity earns most.
        if (buy(quantity) > budget) quantity = QuantitySearch.largest(quantity) { buy(it) <= budget }
        if (quantity <= 0) return reject("over_budget")
        val imbalance = min(excessLeft(source, c, flow), deficitLeft(dest, c, flow))
        if (quantity > imbalance && !clearsPriceMargin(quantity)) {
            val priceTraded = QuantitySearch.largest(quantity, ::clearsPriceMargin)
            quantity = max(priceTraded, min(quantity, imbalance))
            if (quantity <= 0) return reject("thin_price_margin")
        }

        val buyCost = buy(quantity)
        val sellRevenue = prices.sellTotal(dest.id, c, quantity)
        val days = max(toSourceDays + travel.days(source.id, dest.id), 1f)
        val net = sellRevenue - buyCost - travelCost(toSourceLy + travel.ly(source.id, dest.id))
        if (net <= 0f) return reject("negative_net_profit")

        var economyMultiplier = 1f
        economyMultiplier += settings.excessBonusMax * (excessLeft(source, c, flow) / 10f).coerceIn(0f, 1f)
        economyMultiplier += settings.deficitBonusMax * (deficitLeft(dest, c, flow) / 10f).coerceIn(0f, 1f)
        if (dest.disrupted) economyMultiplier += settings.disruptionBonus
        val adjustedPerDay = net / days * economyMultiplier
        if (adjustedPerDay <= settings.minProfitPerDay) return reject("below_min_profit")

        val risk = riskMultiplier(days, source.disrupted || dest.disrupted)
        return LegCandidate(
            leg = TradeLeg(source.id, dest.id, c, quantity, buyCost, sellRevenue, net, days),
            adjustedProfitPerDay = adjustedPerDay,
            riskScorePerDay = adjustedPerDay * risk,
        )
    }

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
        (m.quote(c)?.excess ?: 0).coerceAtLeast(0) - flow.excessUsed(m.id, c)

    private fun deficitLeft(m: MarketView, c: String, flow: FlowUsage): Int =
        (m.quote(c)?.deficit ?: 0).coerceAtLeast(0) - flow.deficitUsed(m.id, c)

    /**
     * Units [m] can still sell: its excess, or up to its size cap when it has the goods, price trades are
     * allowed and nobody has claimed this market's supply of [c].
     */
    private fun sourceLeft(m: MarketView, c: String, flow: FlowUsage): Int {
        val fromExcess = excessLeft(m, c, flow)
        if (settings.imbalancesOnly || m.quote(c)?.supplied != true || flow.excessUsed(m.id, c) > 0) return fromExcess
        return maxOf(fromExcess, sizeCap(m.size))
    }

    /** Units [m] can still buy; the mirror of [sourceLeft] with shortage and demand. */
    private fun destLeft(m: MarketView, c: String, flow: FlowUsage): Int {
        val fromDeficit = deficitLeft(m, c, flow)
        if (settings.imbalancesOnly || m.quote(c)?.demanded != true || flow.deficitUsed(m.id, c) > 0) return fromDeficit
        return maxOf(fromDeficit, sizeCap(m.size))
    }

    private fun topDestinations(candidates: List<MarketView>, c: String, flow: FlowUsage): List<MarketView> =
        candidates
            .filter { m -> m.quote(c)?.let { it.unitSellPrice > 0f } == true && destLeft(m, c, flow) > 0 }
            .sortedByDescending { it.quote(c)!!.unitSellPrice }

    /** The [count] cheapest sources plus up to [NEAREST_SAMPLES] of the nearest ones. */
    private fun cheapestPlusNearest(
        sources: List<MarketView>,
        c: String,
        nearest: List<MarketView>,
        count: Int,
        eligible: (MarketView) -> Boolean,
    ): Collection<MarketView> =
        topPlusNearest(sources.sortedBy { it.quote(c)!!.unitBuyPrice }, count, nearest, eligible)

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

    private companion object {
        /** Nearby markets considered even when they are not among the best-priced ones. */
        const val NEAREST_SAMPLES = 3
    }
}
