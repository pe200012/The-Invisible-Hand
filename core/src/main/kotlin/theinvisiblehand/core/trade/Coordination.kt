package theinvisiblehand.core.trade

import theinvisiblehand.core.time.GameClock
import theinvisiblehand.core.time.NEVER
import theinvisiblehand.core.time.daysSinceOrInfinity
import kotlin.math.max
import kotlin.math.min

/**
 * What one fleet's current leg ties up. Before the purchase the leg reserves [plannedCost] of the budget
 * and the source's excess; after it, the cargo's price ([paidCost]) is spent or owed and only the
 * destination's deficit stays claimed.
 */
data class Commitment(
    val fleetId: String,
    val sourceId: String,
    val destId: String,
    /** Units of each commodity the leg carries. */
    val goods: Map<String, Int>,
    val plannedCost: Float,
    val paidCost: Float,
) {
    val bought: Boolean get() = paidCost > 0f
}

/**
 * Unified auto-trade funding pool inputs:
 * `F = max(0, W - D - B - U - Z)`, `K = p * (F + I*)`.
 * [wallet] is real player credits and must never include unpaid monthly income report lines.
 */
data class BudgetSnapshot(
    val wallet: Float,
    val debt: Float,
    val reserveFloor: Float,
    val legacyAccountOwed: Float,
    val hardCommitments: Float,
    /** Open prepaid inventory cost (including paused/retained lots) plus [legacyAccountOwed]. */
    val investedCapital: Float,
) {
    val freeCash: Float
        get() = max(0f, wallet - debt - reserveFloor - legacyAccountOwed - hardCommitments)

    fun cap(fraction: Float): Float {
        val p = fraction.coerceIn(0f, 1f)
        return p * (freeCash + investedCapital)
    }

    /** Hard pool available before subtracting other fleets' unbought soft reservations. */
    fun hardPool(fraction: Float): Float {
        val f = freeCash
        if (f <= 0f) return 0f
        return min(f, max(cap(fraction) - investedCapital, 0f))
    }
}

/**
 * Shares the player's credits and the markets' flow among fleets. Everything is computed from the
 * fleets' current commitments, so there is no ledger that can drift out of sync with the fleets.
 */
object Coordination {

    /**
     * Filters unbought soft reservations in deterministic priority order so a drop in wallet credits
     * evicts unpayable reservations instead of deadlocking two fleets against each other.
     */
    fun pruneSoftReservations(pool: Float, orderedUnbought: List<Commitment>): List<Commitment> {
        var remaining = max(0f, pool)
        val kept = ArrayList<Commitment>(orderedUnbought.size)
        for (c in orderedUnbought) {
            if (c.bought) continue
            val cost = max(0f, c.plannedCost)
            if (cost <= remaining) {
                kept.add(c)
                remaining -= cost
            }
        }
        return kept
    }

    /**
     * Credits a fleet may spend under the unified wallet-based budget formula:
     * `F = max(0, W - D - B - U - Z)`, `K = p * (F + I*)`, `available = max(0, min(F - Ro, K - I* - Ro))`.
     * When [coordinated] is false, other fleets' soft reservations are ignored (`Ro = 0`), while the
     * shared hard cap still applies.
     */
    fun availableBudget(
        snapshot: BudgetSnapshot,
        fraction: Float,
        coordinated: Boolean,
        commitments: Collection<Commitment>,
        forFleetId: String,
    ): Float {
        val p = fraction.coerceIn(0f, 1f)
        if (p <= 0f) return 0f
        val free = snapshot.freeCash
        if (free <= 0f) return 0f
        val hardCapLeft = max(snapshot.cap(p) - snapshot.investedCapital, 0f)
        val hardPool = min(free, hardCapLeft)
        if (!coordinated) return hardPool

        val orderedUnbought = commitments.filter { !it.bought }
        val kept = pruneSoftReservations(hardPool, orderedUnbought)
        val reservedByOthers = kept.filter { it.fleetId != forFleetId }.sumOf { max(0f, it.plannedCost).toDouble() }.toFloat()
        return max(0f, min(free - reservedByOthers, hardCapLeft - reservedByOthers))
    }

    /**
     * Legacy compatibility helper used by unit tests; computes availability directly from [credits]
     * plus bought commitment costs.
     */
    fun availableBudget(
        credits: Float,
        fraction: Float,
        coordinated: Boolean,
        commitments: Collection<Commitment>,
        forFleetId: String,
    ): Float {
        val p = fraction.coerceIn(0f, 1f)
        if (p <= 0f || credits <= 0f) return 0f
        if (!coordinated) return credits * p

        val paid = commitments.filter { it.bought }.sumOf { it.paidCost.toDouble() }.toFloat()
        val snapshot = BudgetSnapshot(
            wallet = credits,
            debt = 0f,
            reserveFloor = 0f,
            legacyAccountOwed = 0f,
            hardCommitments = 0f,
            investedCapital = paid,
        )
        return availableBudget(snapshot, p, true, commitments, forFleetId)
    }

    /**
     * Soft first-pass share of [pool] when [contenders] fleets are ready to plan or waiting on budget.
     * Callers fall back to the full [pool] if this share cannot fund any profitable route.
     */
    fun softBudgetShare(pool: Float, contenders: Int, coordinated: Boolean): Float {
        if (!coordinated || contenders <= 1 || pool <= 0f) return max(pool, 0f)
        return pool / contenders
    }

    /**
     * Daily capital opportunity cost (credits per credit-day) used to steer constrained multi-fleet
     * budgets toward higher return-on-capital routes and trim low-margin quantity tails.
     *
     * Returns zero for a single fleet, when coordination is off, or while capital utilization is low.
     */
    fun budgetShadowPrice(
        snapshot: BudgetSnapshot,
        fraction: Float,
        coordinated: Boolean,
        commitments: Collection<Commitment>,
        forFleetId: String,
        fleetCount: Int,
        anyBudgetBlocked: Boolean,
    ): Float {
        val p = fraction.coerceIn(0f, 1f)
        if (!coordinated || fleetCount <= 1 || p <= 0f) return 0f
        val allowed = snapshot.cap(p)
        if (allowed <= 0f) return 0f
        val hardPool = snapshot.hardPool(p)
        val kept = pruneSoftReservations(hardPool, commitments.filter { !it.bought })
        val reservedByOthers = kept.filter { it.fleetId != forFleetId }.sumOf { max(0f, it.plannedCost).toDouble() }.toFloat()
        val used = (snapshot.investedCapital + reservedByOthers).coerceAtLeast(0f)
        val rawUtilization = (used / allowed).coerceIn(0f, 1f)
        val utilization = if (anyBudgetBlocked) max(rawUtilization, STARVED_MIN_UTILIZATION) else rawUtilization
        if (utilization <= SHADOW_PRICE_START_UTILIZATION) return 0f
        val pressure = (utilization - SHADOW_PRICE_START_UTILIZATION) / (1f - SHADOW_PRICE_START_UTILIZATION)
        return MAX_SHADOW_PRICE_PER_DAY * pressure
    }

    fun budgetShadowPrice(
        credits: Float,
        fraction: Float,
        coordinated: Boolean,
        commitments: Collection<Commitment>,
        forFleetId: String,
        fleetCount: Int,
        anyBudgetBlocked: Boolean,
    ): Float {
        val paid = commitments.filter { it.bought }.sumOf { it.paidCost.toDouble() }.toFloat()
        return budgetShadowPrice(
            snapshot = BudgetSnapshot(credits, 0f, 0f, 0f, 0f, paid),
            fraction = fraction,
            coordinated = coordinated,
            commitments = commitments,
            forFleetId = forFleetId,
            fleetCount = fleetCount,
            anyBudgetBlocked = anyBudgetBlocked,
        )
    }

    /** Even fleets with independent budgets must leave other groups their share of the shelf. */
    fun flowClaimedByOthers(commitments: Collection<Commitment>, forFleetId: String, coordinated: Boolean): FlowUsage {
        val usage = FlowUsage()
        for (c in commitments) {
            if (c.fleetId == forFleetId) continue
            for ((commodityId, quantity) in c.goods) {
                if (!c.bought) {
                    usage.reserve(c.sourceId, commodityId, quantity)
                    if (coordinated) usage.claimExcess(c.sourceId, commodityId, quantity)
                }
                if (coordinated) usage.claimDeficit(c.destId, commodityId, quantity)
            }
        }
        return usage
    }

    /** Utilization below which capital is considered plentiful and carries no shadow price. */
    const val SHADOW_PRICE_START_UTILIZATION = 0.25f

    /** Effective utilization floor while another fleet is actively waiting for budget. */
    const val STARVED_MIN_UTILIZATION = 0.75f

    /** Maximum daily opportunity cost charged against tied-up purchase capital when fully utilized. */
    const val MAX_SHADOW_PRICE_PER_DAY = 0.03f
}

/** Lets one fleet plan at a time, at most once per spacing interval, so many fleets don't plan in one frame. */
class PlanningGate {
    private var lastGrant: Long = NEVER

    fun tryAcquire(clock: GameClock, spacingDays: Float): Boolean {
        if (spacingDays > 0f && clock.daysSinceOrInfinity(lastGrant) < spacingDays) return false
        lastGrant = clock.now()
        return true
    }
}
