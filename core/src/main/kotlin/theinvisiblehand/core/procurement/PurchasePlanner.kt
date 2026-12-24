package theinvisiblehand.core.procurement

import theinvisiblehand.core.dispatch.CargoRoom
import theinvisiblehand.core.time.NEVER
import kotlin.math.floor

/** Units of an order line one submarket sells, at a price per unit, tariff included. */
data class Offer(
    val marketId: String,
    val submarketId: String,
    val lineId: String,
    val available: Int,
    val unitPrice: Float,
    val blackMarket: Boolean = false,
    val replacement: Boolean = false,
    val exclusiveId: String? = null,
    /** Snapshot timestamp (ms) when read from intel; [NEVER] for live reads (m05). */
    val seenAt: Long = NEVER,
    /** True when this offer came from an intel snapshot older than the freshness limit (m05). */
    val stale: Boolean = false,
    val intelSource: IntelSource? = null,
    val marketName: String? = null,
)

/**
 * What is still to buy of one line. [unitRoom] is the room one unit takes aboard (none for a towed ship);
 * [marketId] fixes a listed ship to its seller. Replacements can come from anywhere.
 */
data class Want(
    val lineId: String,
    val quantity: Int,
    val unitRoom: CargoRoom,
    val marketId: String? = null,
)

/** Travel times and distances between markets; `from == null` is where the task group is now. */
interface TravelTimes {
    fun days(from: String?, to: String): Float

    fun ly(from: String?, to: String): Float
}

class PlannedRoute(
    val stops: List<Stop>,
    /** Units of each line that no market offers any more. */
    val unsold: Map<String, Int>,
    /** Units of each line that would not fit aboard. */
    val noRoom: Map<String, Int>,
    val goodsCost: Float,
    /** From the task group over every stop and on to the end of the trip. */
    val days: Float,
    val ly: Float,
    /** Lines some market still sells, but only above the price the player agreed to. */
    val pricedOut: Set<String> = emptySet(),
) {
    fun withPricedOut(lines: Set<String>) = PlannedRoute(stops, unsold, noRoom, goodsCost, days, ly, lines)

    val isEmpty: Boolean get() = stops.isEmpty()

    /**
     * The highest price per unit planned for each line. A line bought at several markets is held to it
     * everywhere, so the dearest stop the player agreed to stays within the price tolerance.
     */
    fun quotes(): Map<String, Float> =
        stops.flatMap { it.purchases }.groupBy { it.lineId }.mapValues { (_, purchases) -> purchases.maxOf { it.unitPrice } }
}

/**
 * Listed ships fix their stops first. Goods and replacements take the cheapest legal offer including
 * its share of the detour, turning to black markets only once the legal stock runs out. A fixed-set
 * reallocation and variable-neighborhood descent (drop, swap, add-and-prune, 2-opt) then consolidate
 * stops without reducing total or legal units bought. Finally, scarce stops may move earlier when
 * doing so stays within a small total-cost tolerance.
 */
class PurchasePlanner(
    private val travel: TravelTimes,
    private val costPerDay: Float,
    private val costPerLy: Float,
) {
    private class Evaluation(
        val bought: Map<String, List<PlannedPurchase>>,
        val unsold: Map<String, Int>,
        val noRoom: Map<String, Int>,
        val goodsCost: Float,
        val totalBought: Int,
        val legalBought: Int,
        val boughtByLine: Map<String, Int>,
        val legalByLine: Map<String, Int>,
    )

    /**
     * [endMarketId] is where the trip ends after the last stop, a storage or, for a delivery to the player,
     * whatever [travel] resolves as the player's position; null leaves the trip open-ended.
     */
    fun plan(wants: List<Want>, offers: List<Offer>, room: CargoRoom, endMarketId: String?): PlannedRoute {
        val stock = HashMap<Offer, Int>()
        for (offer in offers) if (offer.available > 0) stock[offer] = offer.available
        val byLine = offers.groupBy { it.lineId }
        val route = ArrayList<String>()
        val bought = LinkedHashMap<String, MutableList<PlannedPurchase>>()
        val unsold = LinkedHashMap<String, Int>()
        val noRoom = LinkedHashMap<String, Int>()
        val fixedMarkets = HashSet<String>()
        val usedExclusiveIds = HashSet<String>()
        val boughtByLine = HashMap<String, Int>()
        val legalByLine = HashMap<String, Int>()
        var free = room
        var goodsCost = 0f

        fun availableOffer(offer: Offer): Boolean =
            stock.getOrDefault(offer, 0) > 0 && (offer.exclusiveId == null || offer.exclusiveId !in usedExclusiveIds)

        fun buy(offer: Offer, quantity: Int) {
            stock[offer] = stock.getValue(offer) - quantity
            offer.exclusiveId?.let { usedExclusiveIds += it }
            if (offer.marketId !in route) insert(route, offer.marketId, endMarketId)
            bought.getOrPut(offer.marketId) { ArrayList() } += PlannedPurchase(
                offer.lineId, offer.submarketId, quantity, offer.unitPrice, offer.blackMarket, offer.replacement,
            )
            goodsCost += offer.unitPrice * quantity
            boughtByLine[offer.lineId] = boughtByLine.getOrDefault(offer.lineId, 0) + quantity
            if (!offer.blackMarket) {
                legalByLine[offer.lineId] = legalByLine.getOrDefault(offer.lineId, 0) + quantity
            }
        }

        val fixedWants = wants.filter { it.marketId != null }
        val flexWants = wants.filter { it.marketId == null }
        val allLineIds = wants.map { it.lineId }
        for (want in fixedWants) {
            val offer = byLine[want.lineId].orEmpty().firstOrNull { it.marketId == want.marketId && availableOffer(it) }
            val take = offer?.let { minOf(want.quantity, stock.getValue(it)) } ?: 0
            if (offer != null && take > 0) {
                buy(offer, take)
                fixedMarkets += offer.marketId
            }
            if (take < want.quantity) unsold[want.lineId] = want.quantity - take
        }

        for (want in flexWants) {
            val fits = unitsFitting(free, want.unitRoom)
            var left = minOf(want.quantity, fits)
            if (want.quantity > fits) noRoom[want.lineId] = want.quantity - fits
            while (left > 0) {
                val available = byLine[want.lineId].orEmpty().filter { availableOffer(it) }
                val legal = available.filterNot { it.blackMarket }
                val best = legal.ifEmpty { available }.minByOrNull { offer ->
                    val take = minOf(left, stock.getValue(offer))
                    val detour = if (offer.marketId in route) 0f else insertion(route, offer.marketId, endMarketId).second
                    offer.unitPrice + detour / take
                }
                if (best == null) {
                    unsold[want.lineId] = left
                    break
                }
                val take = minOf(left, stock.getValue(best))
                buy(best, take)
                left -= take
                free = CargoRoom(
                    free.cargo - want.unitRoom.cargo * take,
                    free.fuel - want.unitRoom.fuel * take,
                    free.personnel - want.unitRoom.personnel * take,
                )
            }
        }

        val initialBought = boughtByLine.values.sum()
        val initialLegal = legalByLine.values.sum()
        var curEval = Evaluation(bought, unsold, noRoom, goodsCost, initialBought, initialLegal, boughtByLine, legalByLine)
        var curRoute = route.toMutableList()

        // Immediate reallocation on the initial stop set removes order bias from sequential greedy insertion.
        if (curRoute.isNotEmpty()) {
            val reallocated = evaluateAllocation(curRoute.toSet(), fixedWants, flexWants, byLine, room)
            val reRoute = curRoute.filter { it in fixedMarkets || !reallocated.bought[it].isNullOrEmpty() }.toMutableList()
            twoOpt(reRoute, endMarketId)
            twoOpt(curRoute, endMarketId)
            val curTotal = curEval.goodsCost + pathCost(curRoute, endMarketId)
            val reTotal = reallocated.goodsCost + pathCost(reRoute, endMarketId)
            if (isStrictlyBetter(reallocated, reTotal, curEval, curTotal, allLineIds)) {
                curEval = reallocated
                curRoute = reRoute
            }
        }

        if (flexWants.isNotEmpty() && curRoute.isNotEmpty()) {
            val improved = improveWithVnd(curRoute, curEval, fixedMarkets, fixedWants, flexWants, offers, byLine, room, endMarketId, allLineIds)
            curRoute = improved.first
            curEval = improved.second
        }

        if (curRoute.size >= 2) {
            curRoute = preferScarceStops(curRoute, curEval, fixedWants, byLine, endMarketId)
        }

        var days = 0f
        var ly = 0f
        var from: String? = null
        for (to in curRoute + listOfNotNull(endMarketId)) {
            days += travel.days(from, to)
            ly += travel.ly(from, to)
            from = to
        }
        val stops = curRoute.map { market -> Stop(market, curEval.bought[market].orEmpty()) }
        return PlannedRoute(stops, curEval.unsold, curEval.noRoom, curEval.goodsCost, days, ly)
    }

    /**
     * Evaluates the optimal legal-first allocation restricted to [selectedMarkets].
     */
    private fun evaluateAllocation(
        selectedMarkets: Set<String>,
        fixedWants: List<Want>,
        flexWants: List<Want>,
        byLine: Map<String, List<Offer>>,
        room: CargoRoom,
    ): Evaluation {
        val stock = HashMap<Offer, Int>()
        for ((_, lineOffers) in byLine) {
            for (offer in lineOffers) {
                if (offer.available > 0 && offer.marketId in selectedMarkets) stock[offer] = offer.available
            }
        }
        val bought = LinkedHashMap<String, MutableList<PlannedPurchase>>()
        val unsold = LinkedHashMap<String, Int>()
        val noRoom = LinkedHashMap<String, Int>()
        val usedExclusiveIds = HashSet<String>()
        val boughtByLine = HashMap<String, Int>()
        val legalByLine = HashMap<String, Int>()
        var free = room
        var goodsCost = 0f
        var totalBought = 0
        var legalBought = 0

        fun availableOffer(offer: Offer): Boolean =
            stock.getOrDefault(offer, 0) > 0 && (offer.exclusiveId == null || offer.exclusiveId !in usedExclusiveIds)

        fun buy(offer: Offer, quantity: Int) {
            stock[offer] = stock.getValue(offer) - quantity
            offer.exclusiveId?.let { usedExclusiveIds += it }
            bought.getOrPut(offer.marketId) { ArrayList() } += PlannedPurchase(
                offer.lineId, offer.submarketId, quantity, offer.unitPrice, offer.blackMarket, offer.replacement,
            )
            goodsCost += offer.unitPrice * quantity
            totalBought += quantity
            boughtByLine[offer.lineId] = boughtByLine.getOrDefault(offer.lineId, 0) + quantity
            if (!offer.blackMarket) {
                legalBought += quantity
                legalByLine[offer.lineId] = legalByLine.getOrDefault(offer.lineId, 0) + quantity
            }
        }

        for (want in fixedWants) {
            val offer = byLine[want.lineId].orEmpty()
                .filter { it.marketId == want.marketId && availableOffer(it) }
                .minWithOrNull(compareBy({ it.blackMarket }, { it.unitPrice }))
            val take = offer?.let { minOf(want.quantity, stock.getValue(it)) } ?: 0
            if (offer != null && take > 0) buy(offer, take)
            if (take < want.quantity) unsold[want.lineId] = want.quantity - take
        }

        for (want in flexWants) {
            val fits = unitsFitting(free, want.unitRoom)
            var left = minOf(want.quantity, fits)
            if (want.quantity > fits) noRoom[want.lineId] = want.quantity - fits
            if (left <= 0) continue
            val candidates = byLine[want.lineId].orEmpty()
                .filter { availableOffer(it) }
                .sortedWith(compareBy({ it.blackMarket }, { it.unitPrice }))
            var taken = 0
            for (offer in candidates) {
                if (left <= 0) break
                if (!availableOffer(offer)) continue
                val take = minOf(left, stock.getValue(offer))
                buy(offer, take)
                left -= take
                taken += take
            }
            if (left > 0) unsold[want.lineId] = left
            if (taken > 0) {
                free = CargoRoom(
                    free.cargo - want.unitRoom.cargo * taken,
                    free.fuel - want.unitRoom.fuel * taken,
                    free.personnel - want.unitRoom.personnel * taken,
                )
            }
        }

        return Evaluation(bought, unsold, noRoom, goodsCost, totalBought, legalBought, boughtByLine, legalByLine)
    }

    private fun improveWithVnd(
        initialRoute: MutableList<String>,
        initialEval: Evaluation,
        fixedMarkets: Set<String>,
        fixedWants: List<Want>,
        flexWants: List<Want>,
        offers: List<Offer>,
        byLine: Map<String, List<Offer>>,
        room: CargoRoom,
        endMarketId: String?,
        allLineIds: List<String>,
    ): Pair<MutableList<String>, Evaluation> {
        var curRoute = initialRoute
        var curEval = initialEval
        var curTotal = curEval.goodsCost + pathCost(curRoute, endMarketId)
        val flexLineIds = flexWants.map { it.lineId }.toSet()

        fun acceptIfBetter(rawRoute: MutableList<String>): Boolean {
            val eval = evaluateAllocation(rawRoute.toSet(), fixedWants, flexWants, byLine, room)
            if (!meetsFloor(eval, curEval, allLineIds)) return false
            val pruned = rawRoute.filter { it in fixedMarkets || !eval.bought[it].isNullOrEmpty() }.toMutableList()
            if (pruned.size > 1) twoOpt(pruned, endMarketId)
            val total = eval.goodsCost + pathCost(pruned, endMarketId)
            if (!isStrictlyBetter(eval, total, curEval, curTotal, allLineIds)) return false
            curRoute = pruned
            curEval = eval
            curTotal = total
            return true
        }

        var rounds = 0
        while (rounds++ < MAX_VND_ROUNDS) {
            var improved = false

            // Neighborhood 1: Market-Drop
            val droppable = curRoute.filter { it !in fixedMarkets }
            for (market in droppable) {
                if (market !in curRoute) continue
                val trial = curRoute.toMutableList()
                trial.remove(market)
                if (acceptIfBetter(trial)) {
                    improved = true
                    break
                }
            }
            if (improved) continue

            // Neighborhood 2: Market-Swap
            val swappable = curRoute.filter { it !in fixedMarkets }
            for (market in swappable) {
                if (market !in curRoute) continue
                val linesAt = curEval.bought[market].orEmpty().map { it.lineId }.filter { it in flexLineIds }.toSet()
                if (linesAt.isEmpty()) continue
                val hadBlack = curEval.bought[market].orEmpty().any { it.blackMarket }
                val candidates = LinkedHashSet<String>()
                val visited = curRoute.toSet()
                for (lineId in linesAt) {
                    val lineOffers = byLine[lineId].orEmpty().filter { it.available > 0 && it.marketId !in visited }
                    lineOffers.filterNot { it.blackMarket }
                        .groupBy { it.marketId }
                        .mapValues { (_, list) -> list.minOf { it.unitPrice } }
                        .entries.sortedBy { it.value }
                        .take(SWAP_CHEAPEST_PER_LINE)
                        .forEach { candidates += it.key }
                    if (hadBlack) {
                        lineOffers.filter { it.blackMarket }
                            .groupBy { it.marketId }
                            .mapValues { (_, list) -> list.minOf { it.unitPrice } }
                            .entries.sortedBy { it.value }
                            .take(SWAP_CHEAPEST_PER_LINE)
                            .forEach { candidates += it.key }
                    }
                }
                val offeringMarkets = linesAt.flatMap { byLine[it].orEmpty() }
                    .filter { it.available > 0 && it.marketId !in visited && (!it.blackMarket || hadBlack) }
                    .map { it.marketId }
                    .distinct()
                offeringMarkets.sortedBy { cost(market, it) }.take(SWAP_NEAREST).forEach { candidates += it }

                for (replacement in candidates) {
                    val trial = curRoute.toMutableList()
                    trial.remove(market)
                    insert(trial, replacement, endMarketId)
                    if (acceptIfBetter(trial)) {
                        improved = true
                        break
                    }
                }
                if (improved) break
            }
            if (improved) continue

            // Neighborhood 3: Market-Add + Prune (hub consolidation)
            val visited = curRoute.toSet()
            val avgPrice = curEval.bought.values.flatten()
                .filter { it.lineId in flexLineIds }
                .groupBy { it.lineId }
                .mapValues { (_, purchases) ->
                    val qty = purchases.sumOf { it.quantity }.coerceAtLeast(1)
                    purchases.sumOf { (it.unitPrice * it.quantity).toDouble() }.toFloat() / qty
                }
            val needsBlack = flexLineIds.any { lineId ->
                curEval.unsold.getOrDefault(lineId, 0) > 0 ||
                    curEval.bought.values.flatten().any { it.lineId == lineId && it.blackMarket }
            }
            val unvisitedByMarket = offers
                .filter { it.available > 0 && it.marketId !in visited && it.lineId in flexLineIds }
                .groupBy { it.marketId }
            val addCandidates = unvisitedByMarket.entries.mapNotNull { (marketId, marketOffers) ->
                val legalByLine = marketOffers.filterNot { it.blackMarket }
                    .groupBy { it.lineId }
                    .mapValues { (_, list) -> list.minOf { it.unitPrice } }
                val allByLine = marketOffers
                    .groupBy { it.lineId }
                    .mapValues { (_, list) -> list.minOf { it.unitPrice } }
                val legalLines = legalByLine.size
                val cheaperLegal = legalByLine.count { (lineId, price) ->
                    val avg = avgPrice[lineId]
                    avg != null && price < avg - EPSILON
                }
                val allLines = if (needsBlack) allByLine.size else 0
                val cheaperAny = if (needsBlack) allByLine.count { (lineId, price) ->
                    val avg = avgPrice[lineId]
                    avg != null && price < avg - EPSILON
                } else 0
                if (legalLines >= 2 || cheaperLegal >= 1 || allLines >= 2 || cheaperAny >= 1) {
                    AddCandidate(marketId, legalLines, cheaperLegal, allLines, cheaperAny, insertion(curRoute, marketId, endMarketId).second)
                } else null
            }.sortedWith(
                compareByDescending<AddCandidate> { it.legalLines }
                    .thenByDescending { it.cheaperLegal }
                    .thenByDescending { it.allLines }
                    .thenByDescending { it.cheaperAny }
                    .thenBy { it.detour },
            ).take(ADD_CANDIDATES)

            for (cand in addCandidates) {
                val trial = curRoute.toMutableList()
                insert(trial, cand.marketId, endMarketId)
                if (acceptIfBetter(trial)) {
                    improved = true
                    break
                }
            }
            if (improved) continue

            // Neighborhood 4: 2-opt
            if (curRoute.size > 1) {
                val before = pathCost(curRoute, endMarketId)
                twoOpt(curRoute, endMarketId)
                val after = pathCost(curRoute, endMarketId)
                if (after < before - EPSILON) {
                    curTotal = curEval.goodsCost + after
                    continue
                }
            }
            break
        }
        return curRoute to curEval
    }

    private data class AddCandidate(
        val marketId: String,
        val legalLines: Int,
        val cheaperLegal: Int,
        val allLines: Int,
        val cheaperAny: Int,
        val detour: Float,
    )

    /**
     * SDTPP ordering heuristic: when a scarce stop (fixed ship or supplied by at most 2 markets) can be
     * visited earlier for at most [SCARCITY_COST_TOLERANCE] extra total cost, prefer the order with smaller
     * summed arrival days at scarce stops.
     */
    private fun preferScarceStops(
        route: MutableList<String>,
        eval: Evaluation,
        fixedWants: List<Want>,
        byLine: Map<String, List<Offer>>,
        endMarketId: String?,
    ): MutableList<String> {
        val baseTotal = eval.goodsCost + pathCost(route, endMarketId)
        if (baseTotal <= 0f) return route
        val fixedLineIds = fixedWants.map { it.lineId }.toSet()
        val legalSuppliers = byLine.mapValues { (_, list) ->
            list.filter { it.available > 0 && !it.blackMarket }.map { it.marketId }.distinct().size
        }
        val allSuppliers = byLine.mapValues { (_, list) ->
            list.filter { it.available > 0 }.map { it.marketId }.distinct().size
        }
        val scarceMarkets = route.filterTo(HashSet()) { marketId ->
            eval.bought[marketId].orEmpty().any { purchase ->
                purchase.lineId in fixedLineIds ||
                    (if (purchase.blackMarket) allSuppliers[purchase.lineId] ?: 0 else legalSuppliers[purchase.lineId] ?: 0) <= SCARCE_SUPPLIER_LIMIT
            }
        }
        if (scarceMarkets.isEmpty() || scarceMarkets.size == route.size) return route

        val maxTotal = baseTotal * (1f + SCARCITY_COST_TOLERANCE) + EPSILON
        fun scarceDelay(order: List<String>): Float {
            var elapsed = 0f
            var delay = 0f
            var from: String? = null
            for (market in order) {
                elapsed += travel.days(from, market)
                if (market in scarceMarkets) delay += elapsed
                from = market
            }
            return delay
        }

        var best = route.toMutableList()
        var bestDelay = scarceDelay(best)
        var bestPath = pathCost(best, endMarketId)

        fun consider(candidate: List<String>) {
            val candPath = pathCost(candidate, endMarketId)
            if (eval.goodsCost + candPath > maxTotal) return
            val candDelay = scarceDelay(candidate)
            if (candDelay < bestDelay - EPSILON || (kotlin.math.abs(candDelay - bestDelay) <= EPSILON && candPath < bestPath - EPSILON)) {
                best = candidate.toMutableList()
                bestDelay = candDelay
                bestPath = candPath
            }
        }

        consider(route.asReversed())
        val base = best.toList()
        for (i in base.indices) {
            if (base[i] !in scarceMarkets) continue
            for (shift in 1..2) {
                val target = i - shift
                if (target < 0) break
                val shifted = base.toMutableList()
                val item = shifted.removeAt(i)
                shifted.add(target, item)
                consider(shifted)
            }
        }
        return best
    }

    private fun meetsFloor(cand: Evaluation, floor: Evaluation, lineIds: Collection<String>): Boolean =
        lineIds.all { id ->
            cand.boughtByLine.getOrDefault(id, 0) >= floor.boughtByLine.getOrDefault(id, 0) &&
                cand.legalByLine.getOrDefault(id, 0) >= floor.legalByLine.getOrDefault(id, 0)
        }

    private fun isStrictlyBetter(
        cand: Evaluation, candTotal: Float,
        cur: Evaluation, curTotal: Float,
        lineIds: Collection<String>,
    ): Boolean = meetsFloor(cand, cur, lineIds) && when {
        cand.totalBought != cur.totalBought -> cand.totalBought > cur.totalBought
        cand.legalBought != cur.legalBought -> cand.legalBought > cur.legalBought
        else -> candTotal < curTotal - EPSILON
    }

    private fun cost(from: String?, to: String?): Float {
        if (to == null) return 0f // a delivery to the player ends wherever the last stop is
        if (from == to) return 0f
        return travel.days(from, to) * costPerDay + travel.ly(from, to) * costPerLy
    }

    /** The cheapest place to add [market] to [route], and what it adds to the trip. */
    private fun insertion(route: List<String>, market: String, end: String?): Pair<Int, Float> {
        var bestAt = route.size
        var bestCost = Float.MAX_VALUE
        for (at in 0..route.size) {
            val prev = if (at == 0) null else route[at - 1]
            val next = if (at == route.size) end else route[at]
            val added = cost(prev, market) + cost(market, next) - cost(prev, next)
            if (added < bestCost) {
                bestCost = added
                bestAt = at
            }
        }
        return bestAt to bestCost
    }

    private fun insert(route: MutableList<String>, market: String, end: String?) {
        route.add(insertion(route, market, end).first, market)
    }

    private fun pathCost(route: List<String>, end: String?): Float {
        var total = 0f
        var from: String? = null
        for (to in route) {
            total += cost(from, to)
            from = to
        }
        return total + cost(from, end)
    }

    private fun twoOpt(route: MutableList<String>, end: String?) {
        var improved = true
        var rounds = 0
        while (improved && rounds++ < MAX_ROUNDS) {
            improved = false
            for (i in 0 until route.size - 1) {
                for (j in i + 1 until route.size) {
                    val before = pathCost(route, end)
                    route.subList(i, j + 1).reverse()
                    if (pathCost(route, end) < before - EPSILON) improved = true else route.subList(i, j + 1).reverse()
                }
            }
        }
    }

    companion object {
        private const val MAX_ROUNDS = 20
        private const val MAX_VND_ROUNDS = 10
        private const val SWAP_CHEAPEST_PER_LINE = 5
        private const val SWAP_NEAREST = 3
        private const val ADD_CANDIDATES = 10
        private const val SCARCE_SUPPLIER_LIMIT = 2
        private const val SCARCITY_COST_TOLERANCE = 0.03f
        private const val EPSILON = 0.01f

        /** How many units taking [unit] each fit into [room]. */
        fun unitsFitting(room: CargoRoom, unit: CargoRoom): Int {
            var fits = Int.MAX_VALUE.toDouble()
            if (unit.cargo > 0f) fits = minOf(fits, floor(room.cargo / unit.cargo + 1e-4))
            if (unit.fuel > 0f) fits = minOf(fits, floor(room.fuel / unit.fuel + 1e-4))
            if (unit.personnel > 0f) fits = minOf(fits, floor(room.personnel / unit.personnel + 1e-4))
            return fits.coerceIn(0.0, Int.MAX_VALUE.toDouble()).toInt()
        }
    }
}
