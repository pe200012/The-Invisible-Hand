package theinvisiblehand.core.procurement

import theinvisiblehand.core.dispatch.CargoRoom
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
 * its share of the detour, turning to black markets only once the legal stock runs out. A final 2-opt
 * pass shortens the route.
 */
class PurchasePlanner(
    private val travel: TravelTimes,
    private val costPerDay: Float,
    private val costPerLy: Float,
) {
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
        var free = room
        var goodsCost = 0f

        fun buy(offer: Offer, quantity: Int) {
            stock[offer] = stock.getValue(offer) - quantity
            if (offer.marketId !in route) insert(route, offer.marketId, endMarketId)
            bought.getOrPut(offer.marketId) { ArrayList() } += PlannedPurchase(
                offer.lineId, offer.submarketId, quantity, offer.unitPrice, offer.blackMarket, offer.replacement,
            )
            goodsCost += offer.unitPrice * quantity
        }

        for (want in wants.filter { it.marketId != null }) {
            val offer = byLine[want.lineId].orEmpty().firstOrNull { it.marketId == want.marketId && stock.getOrDefault(it, 0) > 0 }
            val take = offer?.let { minOf(want.quantity, stock.getValue(it)) } ?: 0
            if (offer != null && take > 0) buy(offer, take)
            if (take < want.quantity) unsold[want.lineId] = want.quantity - take
        }

        for (want in wants.filter { it.marketId == null }) {
            val fits = unitsFitting(free, want.unitRoom)
            var left = minOf(want.quantity, fits)
            if (want.quantity > fits) noRoom[want.lineId] = want.quantity - fits
            while (left > 0) {
                val available = byLine[want.lineId].orEmpty().filter { stock.getOrDefault(it, 0) > 0 }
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

        twoOpt(route, endMarketId)
        var days = 0f
        var ly = 0f
        var from: String? = null
        for (to in route + listOfNotNull(endMarketId)) {
            days += travel.days(from, to)
            ly += travel.ly(from, to)
            from = to
        }
        val stops = route.map { market -> Stop(market, bought.getValue(market)) }
        return PlannedRoute(stops, unsold, noRoom, goodsCost, days, ly)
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
