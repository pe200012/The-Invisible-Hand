package theinvisiblehand.core.autotrade

import theinvisiblehand.core.settings.TIHSettings
import theinvisiblehand.core.time.GameClock
import theinvisiblehand.core.time.daysSinceOrInfinity
import theinvisiblehand.core.trade.BudgetSnapshot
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

    /** Deterministic ordering so reservation pruning breaks ties identically across fleets. */
    fun commitments(): List<Commitment> =
        inPlanningOrder().mapNotNull { it.commitment() }

    private fun snapshot(): BudgetSnapshot = ledger.budgetSnapshot(agents())

    override fun credits(): Float = snapshot().freeCash

    override fun budgetFor(fleetId: String): Float {
        val s = settings()
        return Coordination.availableBudget(
            snapshot = snapshot(),
            fraction = s.search.creditsUsageFraction,
            coordinated = s.coordination.enabled,
            commitments = commitments(),
            forFleetId = fleetId,
        )
    }

    override fun unconstrainedBudget(): Float {
        val s = settings()
        val p = s.search.creditsUsageFraction.coerceIn(0f, 1f)
        if (p <= 0f) return 0f
        val snap = snapshot()
        return ((snap.freeCash + snap.investedCapital) * p).coerceAtLeast(0f)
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
            snapshot = snapshot(),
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

    /** Agents in the order they should be ticked: the one that planned longest ago first, ties broken by fleetId. */
    fun inPlanningOrder(): List<AutoTradeAgent> = agents().sortedWith(compareBy<AutoTradeAgent> { it.lastPlanned }.thenBy { it.fleetId })

    private companion object {
        /** Idle fleets retry at most this often; a failed search is as expensive as a successful one. */
        const val IDLE_RETRY_DAYS = 1f
    }
}
