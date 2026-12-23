package theinvisiblehand.game

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.CampaignFleetAPI
import com.fs.starfarer.api.campaign.SectorEntityToken
import com.fs.starfarer.api.campaign.econ.MonthlyReport
import com.fs.starfarer.api.campaign.econ.MonthlyReport.FDNode
import com.fs.starfarer.api.impl.campaign.ids.Commodities
import exerelin.campaign.intel.specialforces.PlayerSpecialForcesIntel
import exerelin.campaign.intel.specialforces.SpecialForcesIntel
import exerelin.campaign.intel.specialforces.SpecialForcesRouteAI.SpecialForcesTask
import exerelin.campaign.intel.specialforces.SpecialForcesRouteAI.TaskType
import exerelin.utilities.NexConfig
import exerelin.utilities.NexUtilsFleet
import theinvisiblehand.AutoTradeTask
import theinvisiblehand.core.logistics.CarrierIdentity
import theinvisiblehand.dispatch.LootHaulTask
import theinvisiblehand.procurement.ProcurementTask
import theinvisiblehand.transfer.TransferTask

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

    /**
     * Estimates a player task group's fixed monthly upkeep (excluding variable hyperspace fuel), mirroring
     * PlayerSpecialForcesIntel.processCosts(). Returns null for non-STG fleets or if Nex APIs fail.
     */
    fun estimatedMonthlyUpkeep(fleet: CampaignFleetAPI): Float? {
        if (intel(fleet) !is PlayerSpecialForcesIntel) return null
        return runCatching {
            val settings = Global.getSettings()
            val mult = NexConfig.specialForcesMaintMult
            val commanderFee = settings.getFloat("officerSalaryBase") * 5f
            val officers = fleet.fleetData.officersCopy.sumOf { OfficerSalary.of(it.person).toDouble() }.toFloat() * mult
            val crew = fleet.fleetData.minCrew * settings.getInt("crewSalary").toFloat() * mult
            val suppliesBasePrice = settings.getCommoditySpec(Commodities.SUPPLIES)?.basePrice ?: 30f
            val supplies = NexUtilsFleet.getTrueMonthlyMaintenanceCost(fleet) * suppliesBasePrice * mult
            commanderFee + officers + crew + supplies
        }.getOrNull()
    }

    /** Stable Nexerelin task group id, or null when [fleet] is not a player special task group. */
    fun groupId(fleet: CampaignFleetAPI): String? = (intel(fleet) as? PlayerSpecialForcesIntel)?.id

    /** Finds the live active fleet currently attached to Nexerelin group [groupId], if any. */
    fun findActiveFleetByGroupId(groupId: String?): CampaignFleetAPI? {
        if (groupId.isNullOrEmpty()) return null
        val intel = PlayerSpecialForcesIntel.getActiveIntelList().firstOrNull { it.id == groupId } ?: return null
        return intel.route?.activeFleet?.takeIf { it.isAlive }
    }

    /** True while Nexerelin holds [fleet] on an independent-mode rebuild or resupply/repair task. */
    fun isRebuildOrRepairOrder(fleet: CampaignFleetAPI): Boolean {
        val type = currentTask(fleet)?.type ?: return false
        return type == TaskType.REBUILD || type == TaskType.RESUPPLY
    }

    /** True when the group's current task is explicitly [TaskType.DISBAND]. */
    fun isDisbandingTask(fleet: CampaignFleetAPI): Boolean = currentTask(fleet)?.type == TaskType.DISBAND

    /**
     * Recognizes Nexerelin's `PlayerSpecialForcesIntel.disband()` path, which copies cargo onto the
     * player fleet, calls `endAfterDelay()`, and despawns the old fleet with `REACHED_DESTINATION`.
     */
    fun isGroupDisbanded(groupId: String?, fleetId: String): Boolean {
        if (groupId.isNullOrEmpty()) return false
        val intel = Global.getSector().intelManager.getIntel(PlayerSpecialForcesIntel::class.java)
            .filterIsInstance<PlayerSpecialForcesIntel>()
            .firstOrNull { it.id == groupId } ?: return false
        val taskDisband = intel.routeAI?.currentTask?.type == TaskType.DISBAND
        val activeFleet = intel.route?.activeFleet
        val isMatchingFleet = activeFleet == null || activeFleet.id == fleetId
        return isMatchingFleet && (intel.isEnding || intel.isEnded || taskDisband)
    }

    /** Builds a generation token (`groupId|fleetId|epoch`) tying an order to this specific fleet entity. */
    fun carrierEpoch(fleet: CampaignFleetAPI, epoch: Int): String =
        CarrierIdentity.format(groupId(fleet) ?: fleet.id, fleet.id, epoch)

    /** True while the group's current Nexerelin task is ours and matches the optional [orderId]/[assignmentEpoch] token. */
    fun holdsAutoTradeTask(fleet: CampaignFleetAPI, orderId: String? = null, assignmentEpoch: Int? = null): Boolean {
        val task = currentTask(fleet) as? AutoTradeTask ?: return false
        return CarrierIdentity.matchesToken(task.orderId, task.assignmentEpoch, orderId, assignmentEpoch)
    }

    /** True while the group carries a loot dispatch and matches the optional [orderId]/[assignmentEpoch] token. */
    fun holdsHaulTask(fleet: CampaignFleetAPI, orderId: String? = null, assignmentEpoch: Int? = null): Boolean {
        val task = currentTask(fleet) as? LootHaulTask ?: return false
        return CarrierIdentity.matchesToken(task.orderId, task.assignmentEpoch, orderId, assignmentEpoch)
    }

    /** True while the group works on a procurement order and matches the optional [orderId]/[assignmentEpoch] token. */
    fun holdsProcurementTask(fleet: CampaignFleetAPI, orderId: String? = null, assignmentEpoch: Int? = null): Boolean {
        val task = currentTask(fleet) as? ProcurementTask ?: return false
        return CarrierIdentity.matchesToken(task.orderId, task.assignmentEpoch, orderId, assignmentEpoch)
    }

    /** True while the group works on a storage transfer and matches the optional [orderId]/[assignmentEpoch] token. */
    fun holdsTransferTask(fleet: CampaignFleetAPI, orderId: String? = null, assignmentEpoch: Int? = null): Boolean {
        val task = currentTask(fleet) as? TransferTask ?: return false
        return CarrierIdentity.matchesToken(task.orderId, task.assignmentEpoch, orderId, assignmentEpoch)
    }

    /**
     * Gives the group a task that Nexerelin never expires or replaces on its own (v1 behaviour: a
     * WAIT_ORBIT task with a very long time). Returns false when the fleet is not a task group.
     */
    fun assignAutoTradeTask(
        fleet: CampaignFleetAPI,
        timeLimitDays: Float,
        statusText: String,
        orderId: String? = null,
        assignmentEpoch: Int = 0,
    ): Boolean {
        val task = AutoTradeTask(100f).apply {
            tradeActionText = statusText
            this.orderId = orderId
            this.assignmentEpoch = assignmentEpoch
            params[TASK_MARKER] = true
        }
        return assign(fleet, task, timeLimitDays)
    }

    /** Like [assignAutoTradeTask], for carrying a loot dispatch; the group's current order is kept for [endHaul]. */
    fun assignHaulTask(
        fleet: CampaignFleetAPI,
        timeLimitDays: Float,
        statusText: String,
        orderId: String? = null,
        assignmentEpoch: Int = 0,
    ): Boolean =
        assign(
            fleet,
            LootHaulTask(100f).apply {
                actionText = statusText
                previousTask = previousOrder(fleet)
                this.orderId = orderId
                this.assignmentEpoch = assignmentEpoch
            },
            timeLimitDays,
        )

    /** Like [assignHaulTask], for a procurement order. */
    fun assignProcurementTask(
        fleet: CampaignFleetAPI,
        timeLimitDays: Float,
        statusText: String,
        orderId: String? = null,
        assignmentEpoch: Int = 0,
    ): Boolean =
        assign(
            fleet,
            ProcurementTask(100f).apply {
                actionText = statusText
                previousTask = previousOrder(fleet)
                this.orderId = orderId
                this.assignmentEpoch = assignmentEpoch
            },
            timeLimitDays,
        )

    /** Like [assignHaulTask], for a storage transfer. */
    fun assignTransferTask(
        fleet: CampaignFleetAPI,
        timeLimitDays: Float,
        statusText: String,
        orderId: String? = null,
        assignmentEpoch: Int = 0,
    ): Boolean =
        assign(
            fleet,
            TransferTask(100f).apply {
                actionText = statusText
                previousTask = previousOrder(fleet)
                this.orderId = orderId
                this.assignmentEpoch = assignmentEpoch
            },
            timeLimitDays,
        )

    private fun isOurs(task: SpecialForcesTask?): Boolean =
        task is AutoTradeTask || task is LootHaulTask || task is ProcurementTask || task is TransferTask

    /** The group's current order, unless it is one of ours. */
    private fun previousOrder(fleet: CampaignFleetAPI): SpecialForcesTask? = currentTask(fleet)?.takeIf { !isOurs(it) }

    /**
     * Ends a haul, a procurement order or a storage transfer: the group gets back the order it had before, if
     * that order can be repeated; otherwise it waits at [orbitTarget].
     */
    fun endHaul(fleet: CampaignFleetAPI, orbitTarget: SectorEntityToken?) {
        val sf = intel(fleet) ?: return
        val previous = when (val task = sf.routeAI?.currentTask) {
            is LootHaulTask -> task.previousTask
            is ProcurementTask -> task.previousTask
            is TransferTask -> task.previousTask
            else -> return
        }
        if (previous != null && previous.raid == null && previous.type in REPEATABLE_TASKS) {
            sf.routeAI.assignTask(previous)
        } else {
            releaseToOrbit(fleet, orbitTarget)
        }
    }

    /**
     * True when one of our orders may take [fleet] now: it auto-trades, carries out another order of ours, or
     * holds a standing Nexerelin order it gets back afterwards. A raid or a rebuild is not interrupted.
     */
    fun mayInterrupt(fleet: CampaignFleetAPI): Boolean {
        val task = currentTask(fleet) ?: return true
        return isOurs(task) || task.type in REPEATABLE_TASKS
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
        if (!isOurs(current)) return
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
            is ProcurementTask -> task.actionText = text
            is TransferTask -> task.actionText = text
            else -> return
        }
        if (task.time < timeLimitDays * 0.1f) task.time = timeLimitDays
        if (to != null) task.entity = to
        val segment = sf.route?.current ?: return
        if (from != null) segment.from = from
        if (to != null) segment.to = to
        if (from != null && to != null) {
            val days = TravelTime.days(fleet, from, to)
            if (days > 0f) segment.daysMax = days
        }
    }

    private fun currentTask(fleet: CampaignFleetAPI): SpecialForcesTask? = intel(fleet)?.routeAI?.currentTask
}
