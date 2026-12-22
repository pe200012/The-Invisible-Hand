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

    override fun planningBudgetFor(fleetId: String): Float {
        val pool = budgetFor(fleetId)
        return Coordination.softBudgetShare(pool, budgetContenders(fleetId), settings().coordination.enabled)
    }

    override fun budgetShadowPrice(fleetId: String): Float {
        val s = settings()
        val all = agents()
        val anyBlocked = all.any { it.fleetId != fleetId && it.isWaitingForBudget() }
        return Coordination.budgetShadowPrice(
            credits = credits(),
            fraction = s.search.creditsUsageFraction,
            coordinated = s.coordination.enabled,
            commitments = commitments(),
            forFleetId = fleetId,
            fleetCount = all.size,
            anyBudgetBlocked = anyBlocked,
        )
    }

    private fun budgetContenders(fleetId: String): Int {
        val others = agents().count { it.fleetId != fleetId && (it.phase == AgentPhase.EVALUATING || it.isWaitingForBudget()) }
        return 1 + others
    }

    private fun AutoTradeAgent.isWaitingForBudget(): Boolean =
        phase == AgentPhase.IDLE && (idleReason == IdleReason.BUDGET_CLAIMED || idleReason == IdleReason.CLAIMED_BY_OTHERS)

    /**
     * Market flow [fleetId] must leave alone: what other fleets plan to trade, plus what any fleet,
     * including this one, traded recently, because the game's prices do not show that yet.
     */
    override fun flowFor(fleetId: String): FlowUsage {
        val all = agents()
        val usage = Coordination.flowClaimedByOthers(all.flatMap { it.flowClaims() }, fleetId, settings().coordination.enabled)
        for (agent in all) {
            for (trade in agent.recentTrades(clock)) {
                if (trade.sale) usage.claimDeficit(trade.marketId, trade.commodityId, trade.quantity)
                else usage.claimExcess(trade.marketId, trade.commodityId, trade.quantity)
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
