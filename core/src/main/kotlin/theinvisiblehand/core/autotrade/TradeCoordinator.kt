package theinvisiblehand.core.autotrade

import theinvisiblehand.core.settings.TIHSettings
import theinvisiblehand.core.time.GameClock
import theinvisiblehand.core.time.daysSinceOrInfinity
import theinvisiblehand.core.trade.Commitment
import theinvisiblehand.core.trade.Coordination
import theinvisiblehand.core.trade.FlowUsage
import theinvisiblehand.core.trade.PlanningGate
import kotlin.math.max

/**
 * Shares budget, market flow and planning time among all auto-trading fleets. Holds no persistent
 * state of its own: commitments are read from the agents every time.
 */
class TradeCoordinator(
    private val agents: () -> Collection<AutoTradeAgent>,
    private val clock: GameClock,
    private val settings: () -> TIHSettings,
    private val ledger: Ledger,
    /** False for agents temporarily away on another order (dispatch, procurement, transfer) or winding down. */
    private val canPlan: (String) -> Boolean = { true },
) : CoordinatorView {

    private val gate = PlanningGate()

    fun commitments(): List<Commitment> = agents().mapNotNull { it.commitment() }

    override fun credits(): Float = ledger.credits() - agents().sumOf { it.unsettledCost.toDouble() }.toFloat()

    override fun budgetFor(fleetId: String): Float {
        val s = settings()
        return Coordination.availableBudget(
            credits = credits(),
            fraction = s.search.creditsUsageFraction,
            coordinated = s.coordination.enabled,
            commitments = commitments(),
            forFleetId = fleetId,
        )
    }

    override fun unconstrainedBudget(): Float {
        val p = settings().search.creditsUsageFraction.coerceIn(0f, 1f)
        if (p <= 0f) return 0f
        // credits() already subtracts on-account cargo; adding back every bought commitment's paidCost
        // recovers total wealth for both monthly-booked and legacy cash-paid cargo without double-counting.
        val paid = commitments().filter { it.bought }.sumOf { it.paidCost.toDouble() }.toFloat()
        return ((credits() + paid) * p).coerceAtLeast(0f)
    }

    override fun planningBudgetFor(fleetId: String): Float {
        val pool = budgetFor(fleetId)
        return Coordination.softBudgetShare(pool, budgetContenders(fleetId), settings().coordination.enabled)
    }

    override fun budgetShadowPrice(fleetId: String): Float {
        val s = settings()
        val active = agents().filter { it.fleetId == fleetId || canPlan(it.fleetId) }
        val anyBlocked = active.any { it.fleetId != fleetId && it.isWaitingForBudget() }
        return Coordination.budgetShadowPrice(
            credits = credits(),
            fraction = s.search.creditsUsageFraction,
            coordinated = s.coordination.enabled,
            commitments = commitments(),
            forFleetId = fleetId,
            fleetCount = active.size,
            anyBudgetBlocked = anyBlocked,
        )
    }

    private fun budgetContenders(fleetId: String): Int {
        val others = agents().count {
            it.fleetId != fleetId && canPlan(it.fleetId) && (it.phase == AgentPhase.EVALUATING || it.isWaitingForBudget())
        }
        return 1 + others
    }

    private fun AutoTradeAgent.isWaitingForBudget(): Boolean =
        phase == AgentPhase.IDLE && (idleReason == IdleReason.BUDGET_CLAIMED || idleReason == IdleReason.CLAIMED_BY_OTHERS)

    /**
     * Market flow [fleetId] must leave alone: what other fleets plan to trade (which also shifts
     * marginal prices), plus what any fleet traded recently (which caps flow until the next economy
     * tick without shifting live prices twice).
     */
    override fun flowFor(fleetId: String): FlowUsage {
        val all = agents()
        val usage = Coordination.flowClaimedByOthers(all.flatMap { it.flowClaims() }, fleetId, settings().coordination.enabled)
        for (agent in all) {
            for (trade in agent.recentTrades(clock)) {
                if (trade.sale) usage.claimRecentSell(trade.marketId, trade.commodityId, trade.quantity)
                else usage.claimRecentBuy(trade.marketId, trade.commodityId, trade.quantity)
            }
        }
        return usage
    }

    override fun mayPlan(agent: AutoTradeAgent): Boolean {
        val s = settings()
        val cooldown = if (agent.phase == AgentPhase.IDLE) max(IDLE_RETRY_DAYS, s.coordination.replanCooldownDays)
        else s.coordination.replanCooldownDays
        if (clock.daysSinceOrInfinity(agent.lastPlanned) < cooldown) return false
        if (!s.coordination.enabled) return true
        return gate.tryAcquire(clock, s.coordination.planningSlotSpacingDays)
    }

    override fun marketsWorkedByOthers(fleetId: String): List<Set<String>> =
        agents().filter { it.fleetId != fleetId }.mapNotNull { it.workedMarkets() }

    /** Agents in the order they should be ticked: the one that planned longest ago first. */
    fun inPlanningOrder(): List<AutoTradeAgent> = agents().sortedBy { it.lastPlanned }

    private companion object {
        /** Idle fleets retry at most this often; a failed search is as expensive as a successful one. */
        const val IDLE_RETRY_DAYS = 1f
    }
}
