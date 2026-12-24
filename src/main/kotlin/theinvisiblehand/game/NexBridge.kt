package theinvisiblehand.game

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.CampaignFleetAPI
import com.fs.starfarer.api.campaign.FleetAssignment
import com.fs.starfarer.api.campaign.SectorEntityToken
import com.fs.starfarer.api.campaign.econ.MonthlyReport
import com.fs.starfarer.api.campaign.econ.MonthlyReport.FDNode
import com.fs.starfarer.api.impl.campaign.fleets.RouteManager.RouteData
import com.fs.starfarer.api.impl.campaign.fleets.RouteManager.RouteSegment
import com.fs.starfarer.api.impl.campaign.ids.Commodities
import exerelin.campaign.intel.specialforces.PlayerSpecialForcesIntel
import exerelin.campaign.intel.specialforces.SpecialForcesIntel
import exerelin.campaign.intel.specialforces.SpecialForcesRouteAI.ROUTE_IDLE_SEGMENT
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

    /** True while Nexerelin runs [TaskType.ASSEMBLE] (checked with tracked rebuild flag for post-rebuild finish, M09). */
    fun isAssembleTask(fleet: CampaignFleetAPI): Boolean = currentTask(fleet)?.type == TaskType.ASSEMBLE

    /** True when the group's current task is explicitly [TaskType.DISBAND]. */
    fun isDisbandingTask(fleet: CampaignFleetAPI): Boolean = currentTask(fleet)?.type == TaskType.DISBAND

    /**
     * True only once Nexerelin's `PlayerSpecialForcesIntel.disband()` has actually finished delivering
     * cargo to the player (`intel.isEnding || intel.isEnded`), never while `TaskType.DISBAND` is still
     * en route on a live fleet (M09).
     */
    fun isGroupDisbanded(groupId: String?, fleetId: String): Boolean {
        if (groupId.isNullOrEmpty()) return false
        val intel = Global.getSector().intelManager.getIntel(PlayerSpecialForcesIntel::class.java)
            .filterIsInstance<PlayerSpecialForcesIntel>()
            .firstOrNull { it.id == groupId } ?: return false
        val activeFleet = intel.route?.activeFleet
        val isMatchingFleet = activeFleet == null || activeFleet.id == fleetId
        return isMatchingFleet && (intel.isEnding || intel.isEnded)
    }

    /** Pure task-mutation guard checking battle, fleeing, frozen incident and entity liveness before Nex calls (M07). */
    internal fun mayMutateTask(
        alive: Boolean,
        expired: Boolean,
        inBattle: Boolean,
        isFleeing: Boolean,
        isFrozen: Boolean,
    ): Boolean = alive && !expired && !inBattle && !isFleeing && !isFrozen

    private fun canMutateTask(fleet: CampaignFleetAPI): Boolean =
        mayMutateTask(
            alive = fleet.isAlive,
            expired = fleet.isExpired,
            inBattle = fleet.battle != null,
            isFleeing = fleet.ai?.isFleeing == true,
            isFrozen = CombatReconciler.get().isFrozen(fleet.id),
        )

    /**
     * One-time load migration helper signing untokenized legacy Nex tasks ONLY for orders/agents that
     * themselves lack tokens (`orderId == null || assignmentEpoch == 0`). Never touches tokenized orders
     * or grants tokens to unexpected task replacements (Q03).
     */
    fun migrateLegacyTaskTokens(
        assignEpoch: () -> Int,
        autoTradeAgents: Collection<theinvisiblehand.core.autotrade.AutoTradeAgent>,
        dispatchRecords: Collection<theinvisiblehand.core.dispatch.DispatchRecord>,
        procurementOrders: Collection<theinvisiblehand.core.procurement.ProcurementOrder>,
        transferOrders: Collection<theinvisiblehand.core.transfer.TransferOrder>,
    ): Int {
        var migrated = 0
        for (agent in autoTradeAgents) {
            if (agent.orderId != null && agent.assignmentEpoch > 0) continue
            val fleet = Fleets.byId(agent.fleetId) ?: continue
            val task = currentTask(fleet) as? AutoTradeTask ?: continue
            if (task.orderId != null || task.assignmentEpoch != 0) continue
            val oid = agent.orderId ?: "tih_trade_leg_${agent.fleetId}"
            val epoch = assignEpoch()
            task.orderId = oid
            task.assignmentEpoch = epoch
            agent.orderId = oid
            agent.assignmentEpoch = epoch
            agent.carrierEpoch = carrierEpoch(fleet, epoch)
            migrated++
        }
        for (record in dispatchRecords) {
            if (record.carrier != theinvisiblehand.core.dispatch.CarrierKind.TASK_GROUP) continue
            if (record.assignmentEpoch > 0) continue
            val fleet = Fleets.byId(record.fleetId) ?: continue
            val task = currentTask(fleet) as? LootHaulTask ?: continue
            if (task.orderId != null || task.assignmentEpoch != 0) continue
            val epoch = assignEpoch()
            task.orderId = record.id
            task.assignmentEpoch = epoch
            record.assignmentEpoch = epoch
            record.carrierEpoch = carrierEpoch(fleet, epoch)
            migrated++
        }
        for (order in procurementOrders) {
            if (order.stage == theinvisiblehand.core.procurement.OrderStage.WAITING_FOR_GROUP) continue
            if (order.assignmentEpoch > 0) continue
            val fleet = Fleets.byId(order.fleetId) ?: continue
            val task = currentTask(fleet) as? ProcurementTask ?: continue
            if (task.orderId != null || task.assignmentEpoch != 0) continue
            val epoch = assignEpoch()
            task.orderId = order.id
            task.assignmentEpoch = epoch
            order.assignmentEpoch = epoch
            order.carrierEpoch = carrierEpoch(fleet, epoch)
            migrated++
        }
        for (order in transferOrders) {
            if (order.stage == theinvisiblehand.core.transfer.TransferStage.WAITING_FOR_GROUP) continue
            if (order.assignmentEpoch > 0) continue
            val fleet = Fleets.byId(order.fleetId) ?: continue
            val task = currentTask(fleet) as? TransferTask ?: continue
            if (task.orderId != null || task.assignmentEpoch != 0) continue
            val epoch = assignEpoch()
            task.orderId = order.id
            task.assignmentEpoch = epoch
            order.assignmentEpoch = epoch
            order.carrierEpoch = carrierEpoch(fleet, epoch)
            migrated++
        }
        return migrated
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
    fun endHaul(
        fleet: CampaignFleetAPI,
        orbitTarget: SectorEntityToken?,
        expectedOrderId: String? = null,
        expectedEpoch: Int? = null,
    ): Boolean {
        if (!canMutateTask(fleet)) return false
        val sf = intel(fleet) ?: return false
        val task = sf.routeAI?.currentTask ?: return false
        val matches = when (task) {
            is LootHaulTask -> CarrierIdentity.matchesToken(task.orderId, task.assignmentEpoch, expectedOrderId, expectedEpoch)
            is ProcurementTask -> CarrierIdentity.matchesToken(task.orderId, task.assignmentEpoch, expectedOrderId, expectedEpoch)
            is TransferTask -> CarrierIdentity.matchesToken(task.orderId, task.assignmentEpoch, expectedOrderId, expectedEpoch)
            else -> return false
        }
        if (!matches) return false
        val previous = when (task) {
            is LootHaulTask -> task.previousTask
            is ProcurementTask -> task.previousTask
            is TransferTask -> task.previousTask
            else -> return false
        }
        if (previous != null && previous.raid == null && previous.type in REPEATABLE_TASKS) {
            sf.routeAI.assignTask(previous)
            return true
        }
        return releaseToOrbit(fleet, orbitTarget, expectedOrderId, expectedEpoch)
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
        if (!canMutateTask(fleet)) return false
        val sf = intel(fleet) ?: return false
        task.playerIssued = true
        task.system = fleet.starSystem
        task.entity = fleet.starSystem?.center ?: fleet
        task.time = timeLimitDays
        sf.routeAI.assignTask(task)
        val holdText = when (task) {
            is AutoTradeTask -> task.tradeActionText
            is LootHaulTask -> task.actionText
            is ProcurementTask -> task.actionText
            is TransferTask -> task.actionText
            else -> null
        }
        // assignTask clears the fleet's queue; seed a placeholder hold so Nex's SpecialForcesAssignmentAI
        // does not inject a WAIT_ORBIT arrival script before our manager ticks.
        fleet.addAssignment(FleetAssignment.ORBIT_PASSIVE, fleet, timeLimitDays, holdText)
        return true
    }

    /**
     * Replaces our task with an ordinary "orbit" order at [orbitTarget], the same task Nexerelin's own
     * "Orbit location" command creates. v1 left the auto-trade task in place, which kept stopped groups
     * waiting 99999 days at an unknown destination.
     */
    fun releaseToOrbit(
        fleet: CampaignFleetAPI,
        orbitTarget: SectorEntityToken?,
        expectedOrderId: String? = null,
        expectedEpoch: Int? = null,
    ): Boolean {
        if (!canMutateTask(fleet)) return false
        val sf = intel(fleet) ?: return false
        val current = sf.routeAI?.currentTask
        if (!isOurs(current)) return false
        val tokenMatches = when (current) {
            is AutoTradeTask -> CarrierIdentity.matchesToken(current.orderId, current.assignmentEpoch, expectedOrderId, expectedEpoch)
            is LootHaulTask -> CarrierIdentity.matchesToken(current.orderId, current.assignmentEpoch, expectedOrderId, expectedEpoch)
            is ProcurementTask -> CarrierIdentity.matchesToken(current.orderId, current.assignmentEpoch, expectedOrderId, expectedEpoch)
            is TransferTask -> CarrierIdentity.matchesToken(current.orderId, current.assignmentEpoch, expectedOrderId, expectedEpoch)
            else -> false
        }
        if (!tokenMatches) return false
        val target = orbitTarget ?: fleet.starSystem?.center ?: return false
        val task = SpecialForcesTask("wait_orbit", 100f).apply {
            playerIssued = true
            system = target.starSystem
            if (target.market != null) market = target.market else entity = target
        }
        sf.routeAI.assignTask(task)
        return true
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
        val route = sf.route ?: return
        anchorWaitOrbit(route, task, timeLimitDays)
        val segment = route.current ?: return
        if (segment !== route.segments.firstOrNull() || !segment.isTravel) return
        if (from != null) segment.from = from
        if (to != null) segment.to = to
        if (from != null && to != null) {
            val days = TravelTime.days(fleet, from, to)
            if (days > 0f) segment.daysMax = days
        }
    }

    /** Repair a saved action segment before Nex can finish the route on the first campaign tick. */
    fun repairWaitOrbitsOnLoad(timeLimitDays: Float) {
        for (sf in PlayerSpecialForcesIntel.getActiveIntelList()) {
            val task = sf.routeAI?.currentTask ?: continue
            anchorWaitOrbit(sf.route ?: continue, task, timeLimitDays)
        }
    }

    /**
     * Nex builds WAIT_ORBIT as travel → local action → SF_idleSeg. A non-null action.to turns
     * the hold into a travel leg whose arrival callback advances to idle and triggers a new patrol.
     * Replace malformed saved segments by identity so even a saved goNextScript cannot advance them.
     */
    internal fun anchorWaitOrbit(route: RouteData, task: SpecialForcesTask, timeLimitDays: Float) {
        if (!isOurs(task) || task.type != TaskType.WAIT_ORBIT) return
        val segments = route.segments
        if (segments.size != 3 || segments.last().custom != ROUTE_IDLE_SEGMENT) return
        val hold = segments[1]
        val target = task.entity ?: hold.to ?: hold.from ?: return
        if (hold.isTravel || route.current === segments.last()) {
            val repaired = RouteSegment(timeLimitDays, target)
            segments[1] = repaired
            if (route.current !== segments.first()) route.current = repaired
        } else {
            hold.from = target
            if (hold.daysMax - hold.elapsed < timeLimitDays * 0.1f) hold.daysMax = hold.elapsed + timeLimitDays
        }
    }

    /** Capture the Nex state before any cleanup can release or restore the replacement task. */
    fun logTaskReplacement(fleet: CampaignFleetAPI, expected: String, orderId: String?, epoch: Int, carrier: String?) {
        val sf = intel(fleet)
        val task = sf?.routeAI?.currentTask
        val token = when (task) {
            is AutoTradeTask -> "${task.orderId}/${task.assignmentEpoch}"
            is LootHaulTask -> "${task.orderId}/${task.assignmentEpoch}"
            is ProcurementTask -> "${task.orderId}/${task.assignmentEpoch}"
            is TransferTask -> "${task.orderId}/${task.assignmentEpoch}"
            else -> null
        }
        val route = sf?.route
        val segment = route?.current
        Global.getLogger(NexBridge::class.java).info(
            "Task replaced fleet=${fleet.id} expected=$expected:$orderId/$epoch carrier=$carrier " +
                "actual=${task?.javaClass?.simpleName}:${task?.type} token=$token playerIssued=${task?.playerIssued} " +
                "target=${task?.entity?.id} independent=${(sf as? PlayerSpecialForcesIntel)?.isIndependentMode} " +
                "active=${route?.activeFleet?.id} segments=${route?.segments?.size} current=${segment?.custom} " +
                "elapsed=${segment?.elapsed}/${segment?.daysMax} damage=${route?.extra?.damage}",
        )
    }

    private fun currentTask(fleet: CampaignFleetAPI): SpecialForcesTask? = intel(fleet)?.routeAI?.currentTask
}
