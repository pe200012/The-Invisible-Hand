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
    private val treasury: Treasury,
) : CoordinatorView {

    private val gate = PlanningGate()

    fun commitments(): List<Commitment> = agents().mapNotNull { it.commitment() }

    override fun budgetFor(fleetId: String): Float {
        val s = settings()
        return Coordination.availableBudget(
            credits = treasury.credits(),
            fraction = s.search.creditsUsageFraction,
            coordinated = s.coordination.enabled,
            commitments = commitments(),
            forFleetId = fleetId,
        )
    }

    override fun flowFor(fleetId: String): FlowUsage =
        Coordination.flowClaimedByOthers(commitments(), fleetId, settings().coordination.enabled)

    override fun mayPlan(agent: AutoTradeAgent): Boolean {
        val s = settings()
        val cooldown = if (agent.phase == AgentPhase.IDLE) max(IDLE_RETRY_DAYS, s.coordination.replanCooldownDays)
        else s.coordination.replanCooldownDays
        if (clock.daysSinceOrInfinity(agent.lastPlanned) < cooldown) return false
        if (!s.coordination.enabled) return true
        return gate.tryAcquire(clock, s.coordination.planningSlotSpacingDays)
    }

    /** Agents in the order they should be ticked: the one that planned longest ago first. */
    fun inPlanningOrder(): List<AutoTradeAgent> = agents().sortedBy { it.lastPlanned }

    private companion object {
        /** Idle fleets retry at most this often; a failed search is as expensive as a successful one. */
        const val IDLE_RETRY_DAYS = 1f
    }
}
