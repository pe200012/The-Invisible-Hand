package theinvisiblehand.game

import com.fs.starfarer.api.campaign.CampaignFleetAPI
import com.fs.starfarer.api.campaign.SectorEntityToken
import com.fs.starfarer.api.impl.campaign.fleets.RouteLocationCalculator
import exerelin.campaign.intel.specialforces.SpecialForcesIntel
import exerelin.campaign.intel.specialforces.SpecialForcesRouteAI.SpecialForcesTask
import theinvisiblehand.AutoTradeTask

/** Everything that touches Nexerelin's special task group internals. */
object NexBridge {
    private const val TASK_MARKER = "tih_auto_trade"

    fun intel(fleet: CampaignFleetAPI): SpecialForcesIntel? = SpecialForcesIntel.getIntelFromMemory(fleet)

    /** True while the group's current Nexerelin task is ours, i.e. the player has not given it another order. */
    fun holdsAutoTradeTask(fleet: CampaignFleetAPI): Boolean = autoTradeTask(fleet) != null

    /**
     * Gives the group a task that Nexerelin never expires or replaces on its own (v1 behaviour: a
     * WAIT_ORBIT task with a very long time). Returns false when the fleet is not a task group.
     */
    fun assignAutoTradeTask(fleet: CampaignFleetAPI, timeLimitDays: Float, statusText: String): Boolean {
        val sf = intel(fleet) ?: return false
        val task = AutoTradeTask(100f).apply {
            playerIssued = true
            system = fleet.starSystem
            entity = fleet.starSystem?.center ?: fleet
            time = timeLimitDays
            tradeActionText = statusText
            params[TASK_MARKER] = true
        }
        sf.routeAI.assignTask(task)
        return true
    }

    /**
     * Replaces the auto-trade task with an ordinary "orbit" order at [orbitTarget], the same task
     * Nexerelin's own "Orbit location" command creates. v1 left the auto-trade task in place, which kept
     * stopped groups waiting 99999 days at an unknown destination.
     */
    fun releaseToOrbit(fleet: CampaignFleetAPI, orbitTarget: SectorEntityToken?) {
        val sf = intel(fleet) ?: return
        if (sf.routeAI?.currentTask !is AutoTradeTask) return
        val target = orbitTarget ?: fleet.starSystem?.center ?: return
        val task = SpecialForcesTask("wait_orbit", 100f).apply {
            playerIssued = true
            system = target.starSystem
            if (target.market != null) market = target.market else entity = target
        }
        sf.routeAI.assignTask(task)
    }

    /** Keeps the task from expiring and Nexerelin's assignment AI pointed at a real entity. */
    fun showActivity(fleet: CampaignFleetAPI, text: String, from: SectorEntityToken?, to: SectorEntityToken?, timeLimitDays: Float) {
        val sf = intel(fleet) ?: return
        val task = autoTradeTask(fleet) ?: return
        task.tradeActionText = text
        if (task.time < timeLimitDays * 0.1f) task.time = timeLimitDays
        if (to != null) task.entity = to
        val segment = sf.route?.current ?: return
        if (from != null) segment.from = from
        if (to != null) segment.to = to
        if (from != null && to != null) {
            val days = RouteLocationCalculator.getTravelDays(from, to)
            if (days > 0f) segment.daysMax = days
        }
    }

    private fun autoTradeTask(fleet: CampaignFleetAPI): AutoTradeTask? = intel(fleet)?.routeAI?.currentTask as? AutoTradeTask
}
