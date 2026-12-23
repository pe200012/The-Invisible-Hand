package theinvisiblehand.core.trade

/**
 * Per-unit prices a trade fleet pays and gets, and market flow, for one commodity at one market.
 * [supplied]: the market has the commodity at all, so it can be bought beyond its excess.
 * [demanded]: the market uses the commodity, so it can be sold there beyond its shortage.
 */
data class CommodityQuote(
    val unitBuyPrice: Float,
    val unitSellPrice: Float,
    val excess: Int,
    val deficit: Int,
    val supplied: Boolean = false,
    val demanded: Boolean = false,
    val blackMarket: Boolean = false,
    /** Snapshots include pending restocks. At the dock, only the units on the shelf can be bought. */
    var shelf: Int = 0,
) {
    fun hasSupply(imbalancesOnly: Boolean) = excess > 0 || (!imbalancesOnly && supplied)

    fun hasDemand(imbalancesOnly: Boolean) = deficit > 0 || (!imbalancesOnly && demanded)
}

/**
 * A market a fleet may trade at, captured when the economy snapshot was taken.
 * [hyperX] and [hyperY] are the hyperspace position in light-years.
 */
class MarketView(
    val id: String,
    val name: String,
    val size: Int,
    val systemId: String?,
    val hyperX: Float,
    val hyperY: Float,
    val disrupted: Boolean,
    val quotes: Map<String, CommodityQuote>,
) {
    fun quote(commodityId: String): CommodityQuote? = quotes[commodityId]

    fun lyTo(other: MarketView): Float {
        val dx = hyperX - other.hyperX
        val dy = hyperY - other.hyperY
        return kotlin.math.sqrt(dx * dx + dy * dy)
    }

    override fun toString(): String = "MarketView($id)"
}

/** [storedAsFuel] commodities occupy fuel tanks instead of cargo holds, so the game gives them no cargo space. */
data class CommodityInfo(
    val id: String,
    val cargoSpacePerUnit: Float,
    val storedAsFuel: Boolean,
)

/** Free capacity of a fleet, and the fuel it burns per light-year of hyperspace. */
data class FleetLogistics(
    val cargoSpaceLeft: Float,
    val fuelSpaceLeft: Float,
    val fuelPerLy: Float,
) {
    /** Units of [commodity] the fleet still has room for; a unit of fuel takes a unit of tank space. */
    fun unitsFor(commodity: CommodityInfo): Int =
        if (commodity.storedAsFuel) fuelSpaceLeft.toInt() else (cargoSpaceLeft / commodity.cargoSpacePerUnit).toInt()
}

/** Base prices used to value the supplies and fuel a trip consumes. */
data class UnitCosts(val supplies: Float, val fuel: Float)

/** Travel estimates. "Fleet" means the fleet's current position. */
interface TravelModel {
    fun daysFromFleet(marketId: String): Float
    fun lyFromFleet(marketId: String): Float
    fun days(fromMarketId: String, toMarketId: String): Float
    fun ly(fromMarketId: String, toMarketId: String): Float
}

/** Total player prices for a quantity; these are not linear in the quantity. */
interface PriceModel {
    fun buyTotal(marketId: String, commodityId: String, quantity: Int): Float
    fun sellTotal(marketId: String, commodityId: String, quantity: Int): Float

    /** Cost of [quantity] units after [prior] units are already claimed or recently bought at this market. */
    fun buyTotal(marketId: String, commodityId: String, quantity: Int, prior: Int): Float {
        if (quantity <= 0) return 0f
        if (prior <= 0) return buyTotal(marketId, commodityId, quantity)
        val marginal = buyTotal(marketId, commodityId, prior + quantity) - buyTotal(marketId, commodityId, prior)
        return maxOf(marginal, buyTotal(marketId, commodityId, quantity))
    }

    /** Proceeds of [quantity] units after [prior] units are already claimed or recently sold at this market. */
    fun sellTotal(marketId: String, commodityId: String, quantity: Int, prior: Int): Float {
        if (quantity <= 0) return 0f
        if (prior <= 0) return sellTotal(marketId, commodityId, quantity)
        val marginal = sellTotal(marketId, commodityId, prior + quantity) - sellTotal(marketId, commodityId, prior)
        return minOf(marginal, sellTotal(marketId, commodityId, quantity)).coerceAtLeast(0f)
    }
}

/**
 * Short-lived per-planning price cache so repeated quantity probes during beam search and Lagrangian
 * cargo packing hit memory instead of querying live game/LTV price curves thousands of times per tick.
 */
class CachingPriceModel(private val delegate: PriceModel) : PriceModel {
    private val buyByMarket = HashMap<String, HashMap<String, IntFloatTable>>()
    private val sellByMarket = HashMap<String, HashMap<String, IntFloatTable>>()

    override fun buyTotal(marketId: String, commodityId: String, quantity: Int): Float {
        if (quantity <= 0) return 0f
        val table = buyByMarket
            .getOrPut(marketId) { HashMap() }
            .getOrPut(commodityId) { IntFloatTable() }
        val cached = table.get(quantity)
        if (!cached.isNaN()) return cached
        val computed = delegate.buyTotal(marketId, commodityId, quantity)
        table.put(quantity, computed)
        return computed
    }

    override fun sellTotal(marketId: String, commodityId: String, quantity: Int): Float {
        if (quantity <= 0) return 0f
        val table = sellByMarket
            .getOrPut(marketId) { HashMap() }
            .getOrPut(commodityId) { IntFloatTable() }
        val cached = table.get(quantity)
        if (!cached.isNaN()) return cached
        val computed = delegate.sellTotal(marketId, commodityId, quantity)
        table.put(quantity, computed)
        return computed
    }

    /** Primitive open-addressing map for positive Int keys -> Float values, avoiding boxed Integer allocation. */
    private class IntFloatTable(initialCapacity: Int = 16) {
        private var keys = IntArray(initialCapacity)
        private var values = FloatArray(initialCapacity)
        private var mask = initialCapacity - 1
        private var size = 0

        fun get(key: Int): Float {
            var idx = mix(key) and mask
            while (true) {
                val k = keys[idx]
                if (k == key) return values[idx]
                if (k == 0) return Float.NaN
                idx = (idx + 1) and mask
            }
        }

        fun put(key: Int, value: Float) {
            if ((size + 1) * 10 >= keys.size * 7) rehash()
            var idx = mix(key) and mask
            while (true) {
                val k = keys[idx]
                if (k == 0) {
                    keys[idx] = key
                    values[idx] = value
                    size++
                    return
                }
                if (k == key) {
                    values[idx] = value
                    return
                }
                idx = (idx + 1) and mask
            }
        }

        private fun rehash() {
            val oldKeys = keys
            val oldValues = values
            val newCap = oldKeys.size shl 1
            keys = IntArray(newCap)
            values = FloatArray(newCap)
            mask = newCap - 1
            for (i in oldKeys.indices) {
                val k = oldKeys[i]
                if (k != 0) {
                    var idx = mix(k) and mask
                    while (keys[idx] != 0) idx = (idx + 1) and mask
                    keys[idx] = k
                    values[idx] = oldValues[i]
                }
            }
        }

        private fun mix(x: Int): Int {
            var h = x * -0x61c88647
            h = h xor (h ushr 16)
            return h
        }
    }
}

/**
 * Pending purchases reserve shelf stock and shift marginal prices ([pendingBuy] / [pendingSell]).
 * Recent completed trades already show up in the game's live prices, so they only count toward
 * market flow caps ([excessUsed] / [deficitUsed]) until the next economy tick.
 */
class FlowUsage private constructor(
    private val reserved: MutableMap<String, Int>,
    private val pendingBuy: MutableMap<String, Int>,
    private val pendingSell: MutableMap<String, Int>,
    private val excessUsed: MutableMap<String, Int>,
    private val deficitUsed: MutableMap<String, Int>,
) {
    constructor() : this(HashMap(), HashMap(), HashMap(), HashMap(), HashMap())

    fun hasReservations() = reserved.isNotEmpty()

    fun hasClaims() = reserved.isNotEmpty() || excessUsed.isNotEmpty() || deficitUsed.isNotEmpty()

    fun reserved(marketId: String, commodityId: String): Int = reserved[key(marketId, commodityId)] ?: 0

    fun reserve(marketId: String, commodityId: String, amount: Int) {
        if (amount > 0) reserved.merge(key(marketId, commodityId), amount) { a, b -> a + b }
    }

    fun pendingBuy(marketId: String, commodityId: String): Int = pendingBuy[key(marketId, commodityId)] ?: 0

    fun pendingSell(marketId: String, commodityId: String): Int = pendingSell[key(marketId, commodityId)] ?: 0

    fun excessUsed(marketId: String, commodityId: String): Int = excessUsed[key(marketId, commodityId)] ?: 0

    fun deficitUsed(marketId: String, commodityId: String): Int = deficitUsed[key(marketId, commodityId)] ?: 0

    /** Records an in-transit purchase: counts toward both market cap and pending price impact. */
    fun claimExcess(marketId: String, commodityId: String, amount: Int) {
        if (amount > 0) {
            val k = key(marketId, commodityId)
            excessUsed.merge(k, amount) { a, b -> a + b }
            pendingBuy.merge(k, amount) { a, b -> a + b }
        }
    }

    /** Records an in-transit sale: counts toward both market cap and pending price impact. */
    fun claimDeficit(marketId: String, commodityId: String, amount: Int) {
        if (amount > 0) {
            val k = key(marketId, commodityId)
            deficitUsed.merge(k, amount) { a, b -> a + b }
            pendingSell.merge(k, amount) { a, b -> a + b }
        }
    }

    /** Records a completed purchase whose price impact is already in the game's live prices. */
    fun claimRecentBuy(marketId: String, commodityId: String, amount: Int) {
        if (amount > 0) excessUsed.merge(key(marketId, commodityId), amount) { a, b -> a + b }
    }

    /** Records a completed sale whose price impact is already in the game's live prices. */
    fun claimRecentSell(marketId: String, commodityId: String, amount: Int) {
        if (amount > 0) deficitUsed.merge(key(marketId, commodityId), amount) { a, b -> a + b }
    }

    fun copy(): FlowUsage = FlowUsage(
        HashMap(reserved),
        HashMap(pendingBuy),
        HashMap(pendingSell),
        HashMap(excessUsed),
        HashMap(deficitUsed),
    )

    private fun key(marketId: String, commodityId: String) = "$marketId|$commodityId"
}
