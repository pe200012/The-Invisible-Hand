package theinvisiblehand.core.trade

import theinvisiblehand.core.settings.PlanningSettings
import kotlin.math.max

/** A chain of legs; each leg after the first starts where the previous one ended. */
data class TradePlan(val legs: List<TradeLeg>, val scorePerDay: Float) {
    init {
        require(legs.isNotEmpty())
    }
}

/**
 * Beam search over chains of up to [PlanningSettings.lookaheadDepth] legs. Later legs are discounted
 * by [PlanningSettings.futureDiscountPerHop]; plans are ranked by discounted risk-adjusted profit per day.
 */
class TradePlanner(private val settings: PlanningSettings) {

    private class Partial(
        val legs: List<LegCandidate>,
        val credits: Float,
        val flow: FlowUsage,
        val totalDays: Float,
        val discountedNet: Float,
        val nextDiscount: Float,
    ) {
        val scorePerDay: Float get() = if (totalDays > 0f) discountedNet / totalDays else 0f
    }

    /**
     * @param credits the player's credits; legs after the first may spend [creditsFraction] of them
     *   plus the margin earned by earlier legs.
     * @param firstLegBudget the most the first purchase may cost, e.g. what other fleets left unreserved.
     * @param flow market flow already claimed by other fleets.
     */
    fun plan(
        search: RouteSearch,
        credits: Float,
        creditsFraction: Float,
        firstLegBudget: Float,
        flow: FlowUsage,
        diagnostics: SearchDiagnostics? = null,
        continuationSearch: RouteSearch = search,
    ): TradePlan? {
        val depth = settings.lookaheadDepth.coerceIn(1, 3)
        val beamWidth = settings.beamWidth.coerceAtLeast(1)
        val perHop = settings.candidatesPerHop.coerceAtLeast(1)
        val discount = settings.futureDiscountPerHop.coerceIn(0f, 1f)

        var best: Partial? = null
        var beam = listOf(Partial(emptyList(), credits, flow, 0f, 0f, 1f))

        for (step in 0 until depth) {
            val next = ArrayList<Partial>()
            for (partial in beam) {
                val expansions = if (step == 0) {
                    val budget = minOf(partial.credits * creditsFraction, firstLegBudget)
                    search.candidates(SearchOrigin.Fleet, budget, partial.flow, max(beamWidth * perHop, perHop), diagnostics)
                        .take(perHop)
                } else {
                    val previous = partial.legs.last().leg
                    continuationSearch.candidates(
                        SearchOrigin.AtMarket(previous.destId),
                        partial.credits * creditsFraction,
                        partial.flow,
                        perHop,
                    ).filter { it.leg.destId != previous.sourceId } // no immediate back-and-forth
                }
                for (candidate in expansions) {
                    val leg = candidate.leg
                    val flowAfter = partial.flow.copy().apply {
                        for (lot in leg.lots) {
                            reserve(leg.sourceId, lot.commodityId, lot.quantity)
                            claimExcess(leg.sourceId, lot.commodityId, lot.quantity)
                            claimDeficit(leg.destId, lot.commodityId, lot.quantity)
                        }
                    }
                    val legDays = max(leg.days, 1f)
                    val extended = Partial(
                        legs = partial.legs + candidate,
                        credits = partial.credits + leg.margin,
                        flow = flowAfter,
                        totalDays = partial.totalDays + legDays,
                        discountedNet = partial.discountedNet + candidate.riskScorePerDay * legDays * partial.nextDiscount,
                        nextDiscount = partial.nextDiscount * discount,
                    )
                    next += extended
                    if (best == null || extended.scorePerDay > best!!.scorePerDay) best = extended
                }
            }
            if (next.isEmpty()) break
            beam = next.sortedByDescending { it.scorePerDay }.take(beamWidth)
        }

        val chosen = best ?: return null
        return TradePlan(chosen.legs.map { it.leg }, chosen.scorePerDay)
    }
}
