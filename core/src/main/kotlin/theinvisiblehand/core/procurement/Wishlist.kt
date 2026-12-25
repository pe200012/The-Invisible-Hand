package theinvisiblehand.core.procurement

import theinvisiblehand.core.dispatch.CargoKind
import theinvisiblehand.core.time.NEVER
import java.io.Serializable

// Classes in this file are written into saves; PersistenceContractTest guards them.

enum class WishState {
    ACTIVE,
    COMPLETED,
    EXPIRED,
    CANCELLED,
}

/** Why a polled rare-item quote matched the wished target but did not meet the wish's filter. */
enum class NearMissReason {
    BLACK_MARKET,
    TOO_MANY_DMODS,
    TOO_FEW_DMODS,
    OVER_PRICE_CAP,
}

/** One near-miss observation captured strictly from channels polled by the rotating [WishQueryBudget]. */
class WishNearMiss(
    val marketId: String,
    val marketName: String,
    val reason: NearMissReason,
    /** Context number: d-mod count for D-mod misses, or rounded unit price for price-cap misses. */
    val detail: Int = 0,
    val seenAt: Long = NEVER,
) : Serializable {
    companion object {
        private const val serialVersionUID = 1L
    }
}

/**
 * Finite-quantity procurement wish polled via the player-wide rotating [WishQueryBudget].
 * Closes permanently as [WishState.COMPLETED] once [boughtOrCommitted] reaches [quantity]
 * so it cannot chain with Standing CLEAR into an unbounded automatic trade loop.
 */
class ProcurementWish(
    val id: String,
    val fleetId: String,
    /** Null for a ship wish matching [specIdOrBaseHull] as base hull ID. */
    val kind: CargoKind?,
    val specIdOrBaseHull: String,
    val data: String?,
    val displayName: String,
    /** Max allowed d-mods for ship wishes; negative means any. Ignored for goods. */
    val maxDMods: Int,
    val quantity: Int,
    /** Maximum all-in unit price (tariff included); 0 means no cap. */
    val maxAllInPrice: Float,
    val allowBlackMarkets: Boolean,
    val delivery: Delivery,
    val storageMarketId: String?,
    val createdAt: Long,
    val expiresAt: Long,
    /** Min required d-mods for ship wishes (0 = no minimum). Ignored for goods. */
    var minDMods: Int = 0,
) : Serializable {
    var boughtOrCommitted: Int = 0
    /** Monotonic total of units actually purchased by settled sub-orders. */
    var boughtTotal: Int = 0
    /** Units currently reserved by an in-flight sub-order. */
    var committedInFlight: Int = 0
    /** IDs of sub-orders already settled against this wish (ensures idempotence across reloads). */
    var settledOrderIds: HashSet<String> = HashSet()
    var activeOrderId: String? = null
    var state: WishState = WishState.ACTIVE
    /** Recent near misses observed during rotating polls (deduplicated by market + reason). */
    var nearMisses: ArrayList<WishNearMiss> = ArrayList()

    val remaining: Int get() = (quantity - boughtTotal - committedInFlight).coerceAtLeast(0)

    val isShip: Boolean get() = kind == null

    fun isExpired(now: Long): Boolean = expiresAt != NEVER && now >= expiresAt

    /** Marks an [WishState.ACTIVE] wish as [WishState.EXPIRED] when [now] reaches [expiresAt]. */
    fun markExpiredIfDue(now: Long): Boolean {
        if (state != WishState.ACTIVE || !isExpired(now)) return false
        state = WishState.EXPIRED
        return true
    }

    /** Reserves [units] under [orderId] and closes the wish once the full quantity is committed/bought. */
    fun commit(units: Int, orderId: String): Int {
        if (state != WishState.ACTIVE || units <= 0) return 0
        val taken = minOf(units, remaining)
        if (taken <= 0) return 0
        committedInFlight += taken
        boughtOrCommitted = boughtTotal + committedInFlight
        activeOrderId = orderId
        if (boughtOrCommitted >= quantity) {
            state = WishState.COMPLETED
        }
        return taken
    }

    /**
     * Idempotently settles [orderId]: records [bought] monotonically into [boughtTotal] and releases
     * ONLY this order's own [reserved] share from [committedInFlight]. Never deducts shortfall against
     * previously completed batches (C03).
     */
    fun settleSubOrder(orderId: String, bought: Int, reserved: Int, now: Long): Boolean {
        if (orderId in settledOrderIds) return false
        settledOrderIds += orderId
        if (activeOrderId == orderId) activeOrderId = null
        val safeReserved = reserved.coerceAtLeast(0)
        val releasedReserve = safeReserved.coerceAtMost(committedInFlight)
        committedInFlight = (committedInFlight - releasedReserve).coerceAtLeast(0)
        val safeBought = bought.coerceAtLeast(0)
        boughtTotal += safeBought
        boughtOrCommitted = boughtTotal + committedInFlight
        when {
            boughtTotal >= quantity || boughtOrCommitted >= quantity -> state = WishState.COMPLETED
            state == WishState.COMPLETED && boughtOrCommitted < quantity -> {
                state = if (isExpired(now)) WishState.EXPIRED else WishState.ACTIVE
            }
            state == WishState.ACTIVE && isExpired(now) -> state = WishState.EXPIRED
        }
        return true
    }

    /**
     * Cancels an unfulfilled wish. Intentionally does NOT cancel or clear any in-flight sub-order
     * that may already have purchased items.
     */
    fun cancel(): Boolean {
        if (state != WishState.ACTIVE) return false
        state = WishState.CANCELLED
        return true
    }

    /** True when [quote] is the same wished item/hull regardless of black-market, d-mod, or price filters. */
    fun matchesTarget(quote: RareQuote): Boolean {
        if (quote.quantity < 1) return false
        return if (kind == null) {
            quote.isShip && quote.data == specIdOrBaseHull
        } else {
            quote.kind == kind && quote.itemId == specIdOrBaseHull && (data == null || quote.data == data)
        }
    }

    /** True when [quote] satisfies this wish's category, d-mod range, black-market and all-in price criteria. */
    fun matchesQuote(quote: RareQuote): Boolean {
        if (!matchesTarget(quote)) return false
        if (quote.blackMarket && !allowBlackMarkets) return false
        if (maxAllInPrice > 0f && quote.unitPrice > maxAllInPrice + PRICE_EPSILON) return false
        return if (kind == null) {
            quote.dMods >= minDMods && (maxDMods < 0 || quote.dMods <= maxDMods)
        } else {
            true
        }
    }

    /**
     * Returns `(reason, detail)` when [quote] is the wished target but rejected by a filter, or null when
     * it either matches or is an unrelated item.
     */
    fun classifyNearMiss(quote: RareQuote): Pair<NearMissReason, Int>? {
        if (!matchesTarget(quote)) return null
        if (quote.blackMarket && !allowBlackMarkets) return NearMissReason.BLACK_MARKET to 0
        if (kind == null) {
            if (maxDMods >= 0 && quote.dMods > maxDMods) return NearMissReason.TOO_MANY_DMODS to quote.dMods
            if (minDMods > 0 && quote.dMods < minDMods) return NearMissReason.TOO_FEW_DMODS to quote.dMods
        }
        if (maxAllInPrice > 0f && quote.unitPrice > maxAllInPrice + PRICE_EPSILON) {
            return NearMissReason.OVER_PRICE_CAP to Math.round(quote.unitPrice)
        }
        return null
    }

    /** Records a near miss observed on a polled channel, deduplicating by `(marketId, reason)` and capping size. */
    fun recordNearMiss(marketId: String, marketName: String, reason: NearMissReason, detail: Int, seenAt: Long) {
        nearMisses.removeAll { it.marketId == marketId && it.reason == reason }
        nearMisses.add(0, WishNearMiss(marketId, marketName, reason, detail, seenAt))
        while (nearMisses.size > MAX_NEAR_MISSES) nearMisses.removeAt(nearMisses.lastIndex)
    }

    @Suppress("SENSELESS_COMPARISON")
    private fun readResolve(): Any {
        if (state == null) state = WishState.ACTIVE
        if (settledOrderIds == null) settledOrderIds = HashSet()
        if (nearMisses == null) nearMisses = ArrayList()
        if (minDMods < 0) minDMods = 0
        if (boughtOrCommitted < 0) boughtOrCommitted = 0
        if (boughtTotal < 0) boughtTotal = 0
        if (committedInFlight < 0) committedInFlight = 0
        if (boughtTotal == 0 && committedInFlight == 0 && boughtOrCommitted > 0) {
            if (activeOrderId != null) {
                committedInFlight = boughtOrCommitted
            } else {
                boughtTotal = boughtOrCommitted
            }
        }
        boughtOrCommitted = boughtTotal + committedInFlight
        if (boughtOrCommitted >= quantity && state == WishState.ACTIVE) state = WishState.COMPLETED
        return this
    }

    companion object {
        private const val serialVersionUID = 1L
        private const val PRICE_EPSILON = 0.5f
        private const val MAX_NEAR_MISSES = 5
    }
}

/**
 * Single player-wide rotating query budget shared across all wishes, black-market toggles and fleets.
 * Always selects the next batch of channels purely by [cursorIndex] BEFORE inspecting any market stock,
 * preventing wish spam or UI toggles from multiplying sector-wide queries or leaking stock presence.
 */
class WishQueryBudget : Serializable {
    var lastQueryAt: Long = NEVER
    var cursorIndex: Int = 0

    fun isDue(now: Long, intervalDays: Float): Boolean {
        if (lastQueryAt == NEVER) return true
        val intervalMs = (intervalDays.coerceAtLeast(0.01f).toDouble() * MS_PER_DAY).toLong()
        return (now - lastQueryAt) >= intervalMs
    }

    fun remainingDays(now: Long, intervalDays: Float): Float {
        if (lastQueryAt == NEVER) return 0f
        val intervalMs = intervalDays.coerceAtLeast(0.01f).toDouble() * MS_PER_DAY
        val leftMs = (intervalMs - (now - lastQueryAt).coerceAtLeast(0L)).coerceAtLeast(0.0)
        return (leftMs / MS_PER_DAY).toFloat()
    }

    /**
     * Picks up to [batchSize] channels from [orderedChannels] using the rotating [cursorIndex],
     * advancing [cursorIndex] and [lastQueryAt] atomically. Returns empty if not due or list is empty.
     */
    fun <T> selectNextBatch(
        orderedChannels: List<T>,
        now: Long,
        intervalDays: Float,
        batchSize: Int = DEFAULT_BATCH_SIZE,
    ): List<T> {
        if (orderedChannels.isEmpty() || batchSize <= 0 || !isDue(now, intervalDays)) return emptyList()
        val total = orderedChannels.size
        val start = ((cursorIndex % total) + total) % total
        val take = minOf(batchSize, total)
        val out = ArrayList<T>(take)
        for (i in 0 until take) {
            out += orderedChannels[(start + i) % total]
        }
        cursorIndex = (start + take) % total
        lastQueryAt = now
        return out
    }

    @Suppress("SENSELESS_COMPARISON")
    private fun readResolve(): Any {
        if (lastQueryAt == 0L) lastQueryAt = NEVER
        if (cursorIndex < 0) cursorIndex = 0
        return this
    }

    companion object {
        private const val serialVersionUID = 1L
        const val DEFAULT_BATCH_SIZE = 5
        const val MS_PER_DAY = 86_400_000L
    }
}

object WishlistRules {
    /** Rejects bulk commodities since rare-item snapshots never capture them (M22). */
    fun isWishKindAllowed(kind: CargoKind?): Boolean = kind != CargoKind.COMMODITY

    /** Selects the cheapest matching quote (preferring legal over black market), excluding locked ship member IDs. */
    fun pickBestMatch(
        wish: ProcurementWish,
        quotes: Collection<RareQuote>,
        lockedMemberIds: Set<String>,
    ): RareQuote? = quotes
        .filter { wish.matchesQuote(it) && (!it.isShip || it.itemId !in lockedMemberIds) }
        .minWithOrNull(compareBy({ it.blackMarket }, { it.unitPrice }))

    /** Atomically claims [memberId] inside [lockedMemberIds], returning false if already claimed. */
    fun claimMemberId(memberId: String, lockedMemberIds: MutableSet<String>): Boolean =
        lockedMemberIds.add(memberId)

    /** Pure helper checking whether [wish] can spawn a sub-order now. */
    fun canSpawnOrder(wish: ProcurementWish, now: Long, fleetFree: Boolean): Boolean =
        wish.state == WishState.ACTIVE &&
            !wish.isExpired(now) &&
            wish.remaining > 0 &&
            wish.activeOrderId == null &&
            fleetFree
}
