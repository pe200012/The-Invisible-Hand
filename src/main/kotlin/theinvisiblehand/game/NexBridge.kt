package theinvisiblehand.game

import com.fs.starfarer.api.campaign.CampaignFleetAPI
import com.fs.starfarer.api.campaign.SectorEntityToken
import com.fs.starfarer.api.campaign.econ.MonthlyReport
import com.fs.starfarer.api.campaign.econ.MonthlyReport.FDNode
import com.fs.starfarer.api.impl.campaign.fleets.RouteLocationCalculator
import exerelin.campaign.intel.specialforces.PlayerSpecialForcesIntel
import exerelin.campaign.intel.specialforces.SpecialForcesIntel
import exerelin.campaign.intel.specialforces.SpecialForcesRouteAI.SpecialForcesTask
import exerelin.campaign.intel.specialforces.SpecialForcesRouteAI.TaskType
import theinvisiblehand.AutoTradeTask
import theinvisiblehand.dispatch.LootHaulTask

/** Everything that touches Nexerelin's special task group internals. */
object NexBridge {
    private const val TASK_MARKER = "tih_auto_trade"

    fun intel(fleet: CampaignFleetAPI): SpecialForcesIntel? = SpecialForcesIntel.getIntelFromMemory(fleet)

    /** The player's task groups whose fleets are out in the sector. */
    fun playerTaskGroups(): List<CampaignFleetAPI> =
        PlayerSpecialForcesIntel.getActiveIntelList().mapNotNull { it.route?.activeFleet?.takeIf { fleet -> fleet.isAlive } }

    /**
     * The group's entry in [report], under [fleetNode], where Nexerelin books its upkeep on each economy
     * tick (PlayerSpecialForcesIntel.processCosts); null when [fleet] is no player task group.
     */
    fun reportNode(report: MonthlyReport, fleetNode: FDNode, fleet: CampaignFleetAPI): FDNode? {
        val group = intel(fleet) as? PlayerSpecialForcesIntel ?: return null
        val id = "nex_node_id_psf_" + group.id
        val node = report.getNode(fleetNode, id)
        if (node.name == null) { // Nexerelin has not booked this month yet; fill the node in as it does
            node.name = group.name
            node.custom = id
            node.icon = group.faction.crest
        }
        return node
    }

    /** True while the group's current Nexerelin task is ours, i.e. the player has not given it another order. */
    fun holdsAutoTradeTask(fleet: CampaignFleetAPI): Boolean = currentTask(fleet) is AutoTradeTask

    /** True while the group carries a loot dispatch and the player has not given it another order. */
    fun holdsHaulTask(fleet: CampaignFleetAPI): Boolean = currentTask(fleet) is LootHaulTask

    /**
     * Gives the group a task that Nexerelin never expires or replaces on its own (v1 behaviour: a
     * WAIT_ORBIT task with a very long time). Returns false when the fleet is not a task group.
     */
    fun assignAutoTradeTask(fleet: CampaignFleetAPI, timeLimitDays: Float, statusText: String): Boolean {
        val task = AutoTradeTask(100f).apply {
            tradeActionText = statusText
            params[TASK_MARKER] = true
        }
        return assign(fleet, task, timeLimitDays)
    }

    /** Like [assignAutoTradeTask], for carrying a loot dispatch; the group's current order is kept for [endHaul]. */
    fun assignHaulTask(fleet: CampaignFleetAPI, timeLimitDays: Float, statusText: String): Boolean {
        val previous = currentTask(fleet)?.takeIf { it !is AutoTradeTask && it !is LootHaulTask }
        return assign(fleet, LootHaulTask(100f).apply { actionText = statusText; previousTask = previous }, timeLimitDays)
    }

    /**
     * Ends a haul: the group gets back the order it had before, if that order can be repeated; otherwise
     * it waits at [orbitTarget].
     */
    fun endHaul(fleet: CampaignFleetAPI, orbitTarget: SectorEntityToken?) {
        val sf = intel(fleet) ?: return
        val haul = sf.routeAI?.currentTask as? LootHaulTask ?: return
        val previous = haul.previousTask
        if (previous != null && previous.raid == null && previous.type in REPEATABLE_TASKS) {
            sf.routeAI.assignTask(previous)
        } else {
            releaseToOrbit(fleet, orbitTarget)
        }
    }

    /** Standing orders; raids, rebuilds, resupply runs and disbanding are one-off and done or void by now. */
    private val REPEATABLE_TASKS = setOf(
        TaskType.PATROL, TaskType.FOLLOW_PLAYER, TaskType.WAIT_ORBIT, TaskType.DEFEND_VS_PLAYER,
        TaskType.ASSEMBLE, TaskType.IDLE,
    )

    private fun assign(fleet: CampaignFleetAPI, task: SpecialForcesTask, timeLimitDays: Float): Boolean {
        val sf = intel(fleet) ?: return false
        task.playerIssued = true
        task.system = fleet.starSystem
        task.entity = fleet.starSystem?.center ?: fleet
        task.time = timeLimitDays
        sf.routeAI.assignTask(task)
        return true
    }

    /**
     * Replaces our task with an ordinary "orbit" order at [orbitTarget], the same task Nexerelin's own
     * "Orbit location" command creates. v1 left the auto-trade task in place, which kept stopped groups
     * waiting 99999 days at an unknown destination.
     */
    fun releaseToOrbit(fleet: CampaignFleetAPI, orbitTarget: SectorEntityToken?) {
        val sf = intel(fleet) ?: return
        val current = sf.routeAI?.currentTask
        if (current !is AutoTradeTask && current !is LootHaulTask) return
        val target = orbitTarget ?: fleet.starSystem?.center ?: return
        val task = SpecialForcesTask("wait_orbit", 100f).apply {
            playerIssued = true
            system = target.starSystem
            if (target.market != null) market = target.market else entity = target
        }
        sf.routeAI.assignTask(task)
    }

    /** Keeps our task from expiring and Nexerelin's assignment AI pointed at a real entity. */
    fun showActivity(fleet: CampaignFleetAPI, text: String, from: SectorEntityToken?, to: SectorEntityToken?, timeLimitDays: Float) {
        val sf = intel(fleet) ?: return
        val task = sf.routeAI?.currentTask ?: return
        when (task) {
            is AutoTradeTask -> task.tradeActionText = text
            is LootHaulTask -> task.actionText = text
            else -> return
        }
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

    private fun currentTask(fleet: CampaignFleetAPI): SpecialForcesTask? = intel(fleet)?.routeAI?.currentTask
}
