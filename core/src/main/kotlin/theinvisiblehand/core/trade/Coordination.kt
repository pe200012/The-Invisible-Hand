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
 * Shares the player's credits and the markets' flow among fleets. Everything is computed from the
 * fleets' current commitments, so there is no ledger that can drift out of sync with the fleets.
 */
object Coordination {

    /**
     * Credits a fleet may spend on its next purchase.
     *
     * [credits] excludes the price of cargo in transit. Without coordination this is
     * `credits * fraction`. With it, `fraction` applies to the player's wealth including cargo in
     * transit at its price, minus what other fleets have spent or reserved; the result never exceeds
     * [credits].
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

        var paid = 0f
        var reservedByOthers = 0f
        for (c in commitments) {
            if (c.bought) paid += c.paidCost
            else if (c.fleetId != forFleetId) reservedByOthers += c.plannedCost
        }
        val allowed = (credits + paid) * p
        return min(max(allowed - paid - reservedByOthers, 0f), credits)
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
