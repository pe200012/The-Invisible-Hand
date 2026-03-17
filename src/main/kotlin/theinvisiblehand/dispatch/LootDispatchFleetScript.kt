package theinvisiblehand.dispatch

import com.fs.starfarer.api.EveryFrameScript
import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.CampaignFleetAPI
import com.fs.starfarer.api.campaign.FleetAssignment
import com.fs.starfarer.api.campaign.SectorEntityToken
import com.fs.starfarer.api.impl.campaign.ids.Submarkets
import com.fs.starfarer.api.util.IntervalUtil
import com.fs.starfarer.api.util.Misc
import java.io.Serializable

class LootDispatchFleetScript(private val dispatchId: String) : EveryFrameScript, Serializable {
    private val interval = IntervalUtil(0.2f, 0.6f)
    private val scriptInstanceId: String = java.util.UUID.randomUUID().toString()
    private var done = false
    private var lastDialogPromptTimestamp: Long = -1L
    private var standDownTarget: SectorEntityToken? = null

    companion object {
        private const val STAND_DOWN_TRAVEL_DISTANCE = 3500f
        private const val STAND_DOWN_DESPAWN_DISTANCE = 1800f
    }

    override fun isDone(): Boolean = done

    override fun runWhilePaused(): Boolean = false

    override fun advance(amount: Float) {
        if (done) {
            return
        }

        val record = LootDispatchManager.getRecord(dispatchId)
        if (record == null) {
            done = true
            return
        }

        val fleet = LootDispatchManager.findFleetById(record.dispatchFleetId)
        if (fleet == null) {
            // Pending-spawn records are managed elsewhere.
            if (record.stage == LootDispatchManager.DispatchStage.PENDING_SPAWN) {
                return
            }

            LootDispatchManager.failDispatch(dispatchId, "Dispatch fleet missing")
            done = true
            return
        }

        val owner = fleet.memoryWithoutUpdate.getString(LootDispatchManager.MEM_KEY_SCRIPT_INSTANCE)
        if (owner != null && owner != scriptInstanceId) {
            done = true
            return
        }
        fleet.memoryWithoutUpdate.set(LootDispatchManager.MEM_KEY_SCRIPT_INSTANCE, scriptInstanceId)

        interval.advance(amount)
        if (!interval.intervalElapsed()) {
            return
        }

        when (record.stage) {
            LootDispatchManager.DispatchStage.PENDING_SPAWN -> {
                // Spawn handled by delayed script/manager.
            }
            LootDispatchManager.DispatchStage.INTERCEPT_PLAYER -> advanceInterceptPlayer(fleet, record)
            LootDispatchManager.DispatchStage.WAITING_TRANSFER -> advanceWaitingTransfer(fleet, record)
            LootDispatchManager.DispatchStage.TRAVEL_TO_SELL -> advanceTravelToSell(fleet, record)
            LootDispatchManager.DispatchStage.SELLING -> advanceSelling(fleet, record)
            LootDispatchManager.DispatchStage.RETURN_TO_PLAYER -> advanceReturnToPlayer(fleet, record)
            LootDispatchManager.DispatchStage.MERGE_BACK -> advanceMergeBack(fleet, record)
            LootDispatchManager.DispatchStage.STANDING_DOWN -> advanceStandingDown(fleet, record)
            LootDispatchManager.DispatchStage.DONE,
            LootDispatchManager.DispatchStage.FAILED -> {
                done = true
            }
        }
    }

    private fun advanceInterceptPlayer(
        fleet: CampaignFleetAPI,
        record: LootDispatchManager.DispatchRecord
    ) {
        val sourceFleet = LootDispatchManager.findFleetById(record.sourceFleetId) ?: Global.getSector().playerFleet
        if (sourceFleet == null) {
            LootDispatchManager.failDispatch(dispatchId, "Source fleet missing during intercept")
            done = true
            return
        }

        if (fleet.currentAssignment?.target !== sourceFleet || fleet.currentAssignment?.assignment != FleetAssignment.INTERCEPT) {
            fleet.clearAssignments()
            fleet.addAssignment(FleetAssignment.INTERCEPT, sourceFleet, 999f, "Intercepting ${sourceFleet.name}")
        }

        if (hasArrived(fleet, sourceFleet, 350f)) {
            LootDispatchManager.updateStage(
                dispatchId,
                LootDispatchManager.DispatchStage.WAITING_TRANSFER,
                "Reached source fleet and awaiting transfer order"
            )
            fleet.clearAssignments()
            fleet.addAssignment(FleetAssignment.ORBIT_PASSIVE, sourceFleet, 999f, "Awaiting transfer orders")
        }
    }

    private fun advanceWaitingTransfer(
        fleet: CampaignFleetAPI,
        record: LootDispatchManager.DispatchRecord
    ) {
        val sourceFleet = LootDispatchManager.findFleetById(record.sourceFleetId) ?: Global.getSector().playerFleet
        if (sourceFleet == null) {
            LootDispatchManager.failDispatch(dispatchId, "Source fleet missing while awaiting transfer")
            done = true
            return
        }

        if (fleet.currentAssignment?.target !== sourceFleet || fleet.currentAssignment?.assignment != FleetAssignment.ORBIT_PASSIVE) {
            fleet.clearAssignments()
            fleet.addAssignment(FleetAssignment.ORBIT_PASSIVE, sourceFleet, 999f, "Awaiting transfer orders")
        }

        // Keep nudging toward the player if they move away.
        if (!hasArrived(fleet, sourceFleet, 1200f) && fleet.currentAssignment?.assignment != FleetAssignment.INTERCEPT) {
            fleet.clearAssignments()
            fleet.addAssignment(FleetAssignment.INTERCEPT, sourceFleet, 999f, "Rejoining ${sourceFleet.name}")
            return
        }

        val now = Global.getSector().clock.timestamp
        val canPrompt = canOpenDialog(fleet, sourceFleet)
        if (!canPrompt) {
            return
        }

        if (lastDialogPromptTimestamp > 0L && Global.getSector().clock.getElapsedDaysSince(lastDialogPromptTimestamp) < 1.5f) {
            return
        }

        val ui = Global.getSector().campaignUI
        ui.showInteractionDialog(LootDispatchTransferDialogPlugin(dispatchId), fleet)
        lastDialogPromptTimestamp = now
    }

    private fun advanceTravelToSell(
        fleet: CampaignFleetAPI,
        record: LootDispatchManager.DispatchRecord
    ) {
        val targetMarket = LootDispatchManager.findMarketById(record.targetMarketId)
        if (targetMarket == null || targetMarket.primaryEntity == null || targetMarket.isHidden
            || !targetMarket.hasSubmarket(Submarkets.SUBMARKET_OPEN)
            || fleet.faction?.isHostileTo(targetMarket.faction) == true
        ) {
            val fallback = LootDispatchManager.pickFallbackMarketForCurrentCargo(fleet)
            if (fallback?.primaryEntity != null) {
                LootDispatchManager.updateTargetMarket(dispatchId, fallback.id)
                assignGoTo(
                    fleet,
                    fallback.primaryEntity,
                    "Dispatching loot to ${fallback.name}"
                )
                return
            }

            LootDispatchManager.updateStage(
                dispatchId,
                LootDispatchManager.DispatchStage.RETURN_TO_PLAYER,
                "No accessible sell market, returning"
            )
            assignReturnToPlayer(fleet, record)
            return
        }

        val targetEntity = targetMarket.primaryEntity ?: run {
            LootDispatchManager.failDispatch(dispatchId, "Target market has no entity")
            done = true
            return
        }

        if (fleet.currentAssignment?.target !== targetEntity) {
            assignGoTo(fleet, targetEntity, "Dispatching loot to ${targetMarket.name}")
        }

        if (hasArrived(fleet, targetEntity, 250f)) {
            LootDispatchManager.updateStage(
                dispatchId,
                LootDispatchManager.DispatchStage.SELLING,
                "Arrived at market ${targetMarket.name}"
            )
        }
    }

    private fun advanceSelling(
        fleet: CampaignFleetAPI,
        record: LootDispatchManager.DispatchRecord
    ) {
        val market = LootDispatchManager.findMarketById(record.targetMarketId)
        if (market == null) {
            LootDispatchManager.updateStage(
                dispatchId,
                LootDispatchManager.DispatchStage.RETURN_TO_PLAYER,
                "Target market missing, returning"
            )
            assignReturnToPlayer(fleet, record)
            return
        }

        val result = LootDispatchManager.executeSaleAtMarket(dispatchId, fleet, market)
        Global.getLogger(this::class.java).info(
            "Dispatch $dispatchId sold loot at ${market.name}: " +
                "revenue=${Misc.getDGSCredits(result.totalRevenue)}, soldUnits=${result.soldUnits}, remaining=${result.hasRemainingCargo}"
        )

        val now = Global.getSector().clock.timestamp
        record.markCompletedAtMarket(market.name, now)
        LootDispatchManager.completeDispatch(dispatchId, record.stageReason)
        done = true
    }

    private fun advanceReturnToPlayer(
        fleet: CampaignFleetAPI,
        record: LootDispatchManager.DispatchRecord
    ) {
        val sourceFleet = LootDispatchManager.findFleetById(record.sourceFleetId) ?: Global.getSector().playerFleet
        if (sourceFleet == null) {
            LootDispatchManager.failDispatch(dispatchId, "Source fleet missing")
            done = true
            return
        }

        if (fleet.currentAssignment?.target !== sourceFleet) {
            assignGoTo(fleet, sourceFleet, "Returning to ${sourceFleet.name}")
        }

        if (hasArrived(fleet, sourceFleet, 300f)) {
            LootDispatchManager.updateStage(
                dispatchId,
                LootDispatchManager.DispatchStage.MERGE_BACK,
                "Reached source fleet"
            )
        }
    }

    private fun advanceMergeBack(
        fleet: CampaignFleetAPI,
        record: LootDispatchManager.DispatchRecord
    ) {
        val sourceFleet = LootDispatchManager.findFleetById(record.sourceFleetId) ?: Global.getSector().playerFleet
        if (sourceFleet != null) {
            LootDispatchManager.mergeAllCargo(fleet.cargo, sourceFleet.cargo)
        }
        LootDispatchManager.completeDispatch(dispatchId, "Returned and merged cargo")
        done = true
    }

    private fun advanceStandingDown(
        fleet: CampaignFleetAPI,
        record: LootDispatchManager.DispatchRecord
    ) {
        val playerFleet = Global.getSector().playerFleet
        if (playerFleet == null || playerFleet.containingLocation !== fleet.containingLocation) {
            LootDispatchManager.completeDispatch(dispatchId, record.stageReason)
            done = true
            return
        }

        val target = standDownTarget ?: createStandDownTarget(fleet, playerFleet).also { standDownTarget = it }
        if (fleet.currentAssignment?.target !== target || fleet.currentAssignment?.assignment != FleetAssignment.GO_TO_LOCATION) {
            assignGoTo(fleet, target, "Standing down")
        }

        if (hasArrived(fleet, target, 250f) || hasArrived(fleet, playerFleet, STAND_DOWN_DESPAWN_DISTANCE).not()) {
            LootDispatchManager.completeDispatch(dispatchId, record.stageReason)
            done = true
        }
    }

    private fun createStandDownTarget(fleet: CampaignFleetAPI, playerFleet: CampaignFleetAPI): SectorEntityToken {
        val location = fleet.containingLocation ?: return playerFleet
        val dx = fleet.location.x - playerFleet.location.x
        val dy = fleet.location.y - playerFleet.location.y
        val distance = kotlin.math.sqrt((dx * dx + dy * dy).toDouble()).toFloat()
        val dirX = if (distance > 1f) dx / distance else 1f
        val dirY = if (distance > 1f) dy / distance else 0f
        return location.createToken(
            fleet.location.x + dirX * STAND_DOWN_TRAVEL_DISTANCE,
            fleet.location.y + dirY * STAND_DOWN_TRAVEL_DISTANCE
        )
    }

    private fun assignReturnToPlayer(fleet: CampaignFleetAPI, record: LootDispatchManager.DispatchRecord) {
        val sourceFleet = LootDispatchManager.findFleetById(record.sourceFleetId) ?: Global.getSector().playerFleet
        if (sourceFleet != null) {
            assignGoTo(fleet, sourceFleet, "Returning to ${sourceFleet.name}")
        }
    }

    private fun assignGoTo(fleet: CampaignFleetAPI, target: SectorEntityToken, actionText: String) {
        fleet.clearAssignments()
        fleet.addAssignment(FleetAssignment.GO_TO_LOCATION, target, 999f, actionText)
    }

    private fun canOpenDialog(dispatchFleet: CampaignFleetAPI, sourceFleet: CampaignFleetAPI): Boolean {
        val ui = Global.getSector().campaignUI
        if (ui.currentInteractionDialog != null) {
            return false
        }

        val playerFleet = Global.getSector().playerFleet ?: return false
        if (playerFleet.containingLocation !== dispatchFleet.containingLocation) {
            return false
        }
        if (playerFleet.containingLocation !== sourceFleet.containingLocation) {
            return false
        }

        if (!hasArrived(dispatchFleet, playerFleet, 1000f)) {
            return false
        }
        return true
    }

    private fun hasArrived(fleet: CampaignFleetAPI, target: SectorEntityToken, distance: Float): Boolean {
        return Misc.getDistance(fleet.location, target.location) <= distance
    }
}
