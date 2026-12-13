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
    /** Trade margin minus the supplies and fuel the trip consumes. */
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
 * Finds profitable legs among [markets]. Sources need excess and destinations need deficit
 * after subtracting what other legs claimed in the [FlowUsage] passed to each query.
 */
class RouteSearch(
    markets: List<MarketView>,
    private val commodities: Collection<CommodityInfo>,
    private val travel: TravelModel,
    private val prices: PriceModel,
    private val logistics: FleetLogistics,
    private val unitCosts: UnitCosts,
    private val settings: SearchSettings,
) {
    private val markets: List<MarketView> = markets.filter { it.id !in settings.marketBlacklist }
    private val marketsById: Map<String, MarketView> = this.markets.associateBy { it.id }
    private val tradeable: List<CommodityInfo> = commodities.filter { c ->
        c.cargoSpacePerUnit > 0f &&
            c.id !in settings.commodityBlacklist &&
            (settings.tradeFuel || !c.storedAsFuel)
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
                val withExcess = markets.filter { m -> m.quote(c)?.let { it.unitBuyPrice > 0f } == true && excessLeft(m, c, flow) > 0 }
                if (withExcess.isEmpty()) continue
                sources = cheapestPlusNearest(withExcess, c, nearestToOrigin, settings.maxSourcesPerCommodity) { m ->
                    m.quote(c)?.let { it.unitBuyPrice > 0f } == true && excessLeft(m, c, flow) > 0
                }
                dests = topDestinations(markets, c, flow).take(settings.maxDestsPerCommodity)
            } else {
                val q = originMarket.quote(c) ?: continue
                if (q.unitBuyPrice <= 0f || excessLeft(originMarket, c, flow) <= 0) continue
                sources = listOf(originMarket)
                val candidatesDests = topDestinations(markets.filter { it.id != originMarket.id }, c, flow)
                dests = topPlusNearest(candidatesDests, settings.maxDestsPerCommodity, nearestToOrigin) { m ->
                    m.quote(c)?.let { it.unitSellPrice > 0f } == true && deficitLeft(m, c, flow) > 0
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

    /** The best market to sell [quantity] units the fleet already holds, by net profit per day. */
    fun bestSaleFor(commodityId: String, quantity: Int, cargoCost: Float, exclude: Set<String> = emptySet()): SaleCandidate? {
        if (quantity <= 0) return null
        var best: SaleCandidate? = null
        for (market in markets) {
            if (market.id in exclude) continue
            if ((market.quote(commodityId)?.unitSellPrice ?: 0f) <= 0f) continue
            val revenue = prices.sellTotal(market.id, commodityId, quantity)
            if (revenue <= 0f) continue
            val days = travel.daysFromFleet(market.id)
            val travelCost = travelCost(days, travel.lyFromFleet(market.id))
            val net = revenue - cargoCost - travelCost
            val perDay = net / max(days, 1f)
            if (best == null || perDay > best.profitPerDay) {
                best = SaleCandidate(market.id, revenue, net, perDay, max(days, 1f))
            }
        }
        return best
    }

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

        val excessLeft = excessLeft(source, c, flow)
        val deficitLeft = deficitLeft(dest, c, flow)
        val maxByCapacity = (logistics.capacityFor(commodity) / commodity.cargoSpacePerUnit).toInt()
        val maxByBudget = (budget / sourceQuote.unitBuyPrice).toInt()
        val size = min(source.size, dest.size)
        val maxForMarketSize = size * size * settings.quantityQuadratic + size * settings.quantityLinear
        val quantity = minOf(maxByCapacity, maxByBudget, maxForMarketSize, excessLeft, deficitLeft)
        if (quantity <= 0) return reject("no_quantity")

        val buyCost = prices.buyTotal(source.id, c, quantity)
        val sellRevenue = prices.sellTotal(dest.id, c, quantity)
        if (sellRevenue - buyCost <= 0f) return reject("no_trade_margin")
        if (buyCost > budget) return reject("over_budget")

        val days = max(toSourceDays + travel.days(source.id, dest.id), 1f)
        val net = sellRevenue - buyCost - travelCost(days, toSourceLy + travel.ly(source.id, dest.id))
        if (net <= 0f) return reject("negative_net_profit")

        var economyMultiplier = 1f
        economyMultiplier += settings.excessBonusMax * min(excessLeft / 10f, 1f)
        economyMultiplier += settings.deficitBonusMax * min(deficitLeft / 10f, 1f)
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

    private fun travelCost(days: Float, ly: Float): Float =
        logistics.suppliesPerDay * days * unitCosts.supplies + logistics.fuelPerLy * ly * unitCosts.fuel

    private fun riskMultiplier(days: Float, disrupted: Boolean): Float {
        val perDay = settings.uncertaintyPenaltyPerDay
        if (perDay <= 0f) return 1f
        val disruption = if (disrupted) 1.5f else 1f
        return 1f / (1f + days * perDay * disruption)
    }

    private fun excessLeft(m: MarketView, c: String, flow: FlowUsage): Int =
        (m.quote(c)?.excess ?: 0).coerceAtLeast(0) - flow.excessUsed(m.id, c)

    private fun deficitLeft(m: MarketView, c: String, flow: FlowUsage): Int =
        (m.quote(c)?.deficit ?: 0).coerceAtLeast(0) - flow.deficitUsed(m.id, c)

    private fun topDestinations(candidates: List<MarketView>, c: String, flow: FlowUsage): List<MarketView> =
        candidates
            .filter { m -> m.quote(c)?.let { it.unitSellPrice > 0f } == true && deficitLeft(m, c, flow) > 0 }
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
