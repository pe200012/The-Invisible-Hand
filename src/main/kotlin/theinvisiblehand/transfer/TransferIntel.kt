package theinvisiblehand.transfer

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.SectorEntityToken
import com.fs.starfarer.api.campaign.comm.IntelInfoPlugin
import com.fs.starfarer.api.impl.campaign.ids.Factions
import com.fs.starfarer.api.impl.campaign.ids.Tags
import com.fs.starfarer.api.impl.campaign.intel.BaseIntelPlugin
import com.fs.starfarer.api.ui.Alignment
import com.fs.starfarer.api.ui.IntelUIAPI
import com.fs.starfarer.api.ui.SectorMapAPI
import com.fs.starfarer.api.ui.TooltipMakerAPI
import com.fs.starfarer.api.util.Misc
import theinvisiblehand.core.logistics.CommDelayRules
import theinvisiblehand.core.logistics.HandoverRules
import theinvisiblehand.core.transfer.TransferDestination
import theinvisiblehand.core.transfer.TransferOrder
import theinvisiblehand.core.transfer.TransferShipState
import theinvisiblehand.core.transfer.TransferStage
import theinvisiblehand.game.CampaignClock
import theinvisiblehand.game.CommLinks
import theinvisiblehand.game.Fleets
import theinvisiblehand.game.IntelEnding
import theinvisiblehand.game.Markets
import theinvisiblehand.game.TravelTime
import theinvisiblehand.procurement.Counts
import theinvisiblehand.text.Text
import java.awt.Color

/**
 * Intel entry for one storage transfer: what was moved, what is left and where the task group goes next.
 * Saved by the intel manager: never rename or move this class.
 */
class TransferIntel(val orderId: String, private val fleetName: String) : BaseIntelPlugin() {

    /** Text key of how the transfer ended; null while it runs. */
    private var endKey: String? = null

    /** The transfer as it ended, for the summary; null while it runs. */
    private var result: TransferOrder? = null

    private val order: TransferOrder? get() = if (endKey == null) TransferManager.get().order(orderId) else null

    fun markEnded(key: String, result: TransferOrder) {
        endKey = key
        this.result = result
        IntelEnding.afterDelay(this)
    }

    override fun getName(): String {
        val title = Text.format("xfer.intel.title", fleetName)
        val ended = endKey ?: return title
        return Text.format("xfer.intel.titleEnded", title, Text.get(ended))
    }

    override fun getIcon(): String = TransferManager.ICON

    override fun getFactionForUIColors() = Global.getSector().playerFaction

    override fun getIntelTags(map: SectorMapAPI?): MutableSet<String> {
        val tags = super.getIntelTags(map)
        tags += Tags.INTEL_TRADE
        tags += Factions.PLAYER
        return tags
    }

    override fun addBulletPoints(info: TooltipMakerAPI, mode: IntelInfoPlugin.ListInfoMode, isUpdate: Boolean, tc: Color, initPad: Float) {
        val ended = result
        if (ended != null) {
            var pad = initPad
            for (line in outcome(ended)) {
                info.addPara(line, tc, pad)
                pad = 0f
            }
            return
        }
        val o = order ?: return
        info.addPara(status(o), tc, initPad)
    }

    override fun createSmallDescription(info: TooltipMakerAPI, width: Float, height: Float) {
        val opad = 10f
        val pad = 3f
        val ended = result
        if (ended != null) {
            endKey?.let { info.addPara(Text.get("$it.desc"), opad) }
            heading(info, "xfer.intel.section.result")
            var first = true
            for (line in outcome(ended)) {
                info.addPara(line, if (first) opad else pad)
                first = false
            }
            if (ended.towFeePaid > 0f) Text.para(info, pad, "xfer.intel.towFeePaid", Text.credits(ended.towFeePaid))
            lines(info, ended)
            return
        }
        val o = order ?: return
        info.addPara(status(o), opad)
        val paused = o.pausedReason
        if (paused != null) {
            when {
                paused.startsWith(TransferManager.EXTERNAL_UNKNOWN_PREFIX) ||
                    paused.startsWith(TransferManager.LTV_DEPOSIT_UNKNOWN_PREFIX) -> {
                    info.addPara(Text.get("combat.intel.pausedExternalUnknown"), Misc.getNegativeHighlightColor(), pad)
                    addGenericButton(info, width, Text.get("combat.intel.button.ackExternal"), BUTTON_ACK_EXTERNAL)
                }
                paused == TransferManager.PAUSE_NO_STORAGE -> {
                    info.addPara(Text.get("combat.intel.pausedNoStorage"), Misc.getNegativeHighlightColor(), pad)
                    addGenericButton(info, width, Text.get("combat.intel.button.resume"), BUTTON_RESUME_PAUSE)
                }
                paused.startsWith("retreat_repair:") -> {
                    info.addPara(Text.get("combat.intel.pausedRetreat"), Misc.getNegativeHighlightColor(), pad)
                    addGenericButton(info, width, Text.get("combat.intel.button.resume"), BUTTON_RESUME_PAUSE)
                }
                paused == "nex_rebuild_paused" -> info.addPara(Text.get("combat.intel.pausedRebuild"), Misc.getNegativeHighlightColor(), pad)
                paused == "nex_disband_pending" -> info.addPara(Text.get("combat.intel.pausedDisband"), Misc.getNegativeHighlightColor(), pad)
                paused == "missing_grace" -> info.addPara(Text.get("combat.intel.pausedMissingGrace"), Misc.getNegativeHighlightColor(), pad)
                else -> {
                    info.addPara(Text.get("combat.intel.pausedRetreat"), Misc.getNegativeHighlightColor(), pad)
                    addGenericButton(info, width, Text.get("combat.intel.button.resume"), BUTTON_RESUME_PAUSE)
                }
            }
        }
        o.pendingIntent?.let { intent ->
            val left = 0f.coerceAtLeast(((intent.deliverAt - CampaignClock.now()).toDouble() / CommDelayRules.MS_PER_DAY).toFloat())
            Text.para(info, pad, "handover.intel.pendingIntent", Text.days(left))
        }
        Text.para(info, pad, "xfer.intel.from", Markets.byId(o.activeSourceId())?.name ?: o.activeSourceId())
        if (o.remainingStops() > 0) {
            val rest = o.extraSources.joinToString(Text.get("xfer.standing.listSeparator")) { Markets.byId(it)?.name ?: it }
            Text.para(info, pad, "xfer.intel.moreStops", rest)
        }
        if (o.trips > 0) Text.para(info, pad, "xfer.intel.trips", o.trips)
        if (o.revenue > 0f) Text.para(info, pad, "xfer.intel.revenue", Text.credits(o.revenue))
        if (o.handoverFeePaid > 0L) Text.para(info, pad, "handover.intel.feePaid", Text.credits(o.handoverFeePaid.toFloat()))
        if (o.towFuel > 0f) Text.para(info, pad, "xfer.intel.towFuel", Math.round(o.towFuel))
        if (o.stage == TransferStage.DELIVERING && o.destination == TransferDestination.PLAYER) {
            HandoverRules.daysRemaining(CampaignClock.now(), o.pursuitDeadlineAt)?.let { left ->
                Text.para(info, pad, "handover.intel.pursuitLeft", Text.days(left))
            }
        }
        if (o.stage == TransferStage.WITH_PLAYER) {
            HandoverRules.daysRemaining(CampaignClock.now(), o.followDeadlineAt)?.let { left ->
                Text.para(info, pad, "handover.intel.followLeft", Text.days(left))
            }
            info.addPara(Text.get("xfer.intel.withPlayerHelp"), Misc.getHighlightColor(), opad)
        }
        lines(info, o)
        if (canOfferRendezvousChange(o)) {
            addGenericButton(info, width, Text.get("handover.intel.button.changeRendezvous"), BUTTON_CHANGE_RENDEZVOUS)
        }
        if (o.stage == TransferStage.WAITING_FOR_GROUP || o.stage == TransferStage.PICKING_UP || o.stage == TransferStage.DELIVERING) {
            addGenericButton(info, width, Text.get("xfer.intel.button.cancel"), BUTTON_CANCEL)
        }
    }

    private fun canOfferRendezvousChange(o: TransferOrder): Boolean =
        o.destination == TransferDestination.PLAYER &&
            o.stage != TransferStage.RETURNING &&
            o.stage != TransferStage.WITH_PLAYER &&
            !CommLinks.isPlayerAtRendezvous(o.rendezvousSystemId, o.rendezvousHyperX, o.rendezvousHyperY)

    private fun lines(info: TooltipMakerAPI, o: TransferOrder) {
        heading(info, "xfer.intel.section.order")
        val bad = Misc.getNegativeHighlightColor()
        val hl = Misc.getHighlightColor()
        var pad = 10f
        for (line in o.lines) {
            val taken = Misc.getWithDGS(line.taken)
            val wanted = Misc.getWithDGS(line.wanted)
            val why = line.shortfall
            if (why != null && line.dropped > 0f) {
                Text.para(
                    info, pad, "xfer.intel.lineShort",
                    listOf(line.name to Misc.getTextColor(), taken to hl, wanted to hl, Text.get("xfer.shortfall.${why.name}") to bad),
                )
            } else {
                Text.para(info, pad, "xfer.intel.line", listOf(line.name to Misc.getTextColor(), taken to hl, wanted to hl))
            }
            pad = 3f
        }
        for (ship in o.ships) {
            val state = Text.get("xfer.shipState.${ship.state.name}")
            val color = if (ship.state == TransferShipState.GONE || ship.state == TransferShipState.CANCELLED) bad else hl
            Text.para(info, pad, "xfer.intel.ship", listOf(ship.name to Misc.getTextColor(), state to color))
            pad = 3f
        }
    }

    override fun doesButtonHaveConfirmDialog(buttonId: Any?): Boolean =
        buttonId == BUTTON_CANCEL || buttonId == BUTTON_CHANGE_RENDEZVOUS

    override fun createConfirmationPrompt(buttonId: Any?, prompt: TooltipMakerAPI) {
        if (buttonId == BUTTON_CHANGE_RENDEZVOUS) {
            val quote = TransferManager.get().quoteRendezvousChange(orderId)
            val delta = quote?.deltaFee ?: 0L
            Text.para(prompt, 0f, "handover.intel.changeRendezvousConfirm", Text.credits(delta.toFloat()))
            return
        }
        prompt.addPara(Text.get("xfer.intel.cancelConfirm"), 0f)
    }

    override fun buttonPressConfirmed(buttonId: Any?, ui: IntelUIAPI) {
        when (buttonId) {
            BUTTON_CANCEL -> {
                TransferManager.get().cancelOrQueue(orderId)
                ui.updateUIForItem(this)
            }
            BUTTON_CHANGE_RENDEZVOUS -> {
                TransferManager.get().changeRendezvousOrQueue(orderId)
                ui.updateUIForItem(this)
            }
            BUTTON_ACK_EXTERNAL -> {
                TransferManager.get().acknowledgeExternalUnknown(orderId)
                ui.updateUIForItem(this)
            }
            BUTTON_RESUME_PAUSE -> {
                order?.fleetId?.let { theinvisiblehand.game.CombatReconciler.get().resumeFromPause(it) }
                ui.updateUIForItem(this)
            }
            else -> super.buttonPressConfirmed(buttonId, ui)
        }
    }

    override fun getMapLocation(map: SectorMapAPI?): SectorEntityToken? = order?.let { Fleets.byId(it.fleetId) }

    override fun getArrowData(map: SectorMapAPI?): MutableList<IntelInfoPlugin.ArrowData>? {
        val o = order ?: return null
        val fleet = Fleets.byId(o.fleetId) ?: return null
        val target = nextTarget(o) ?: return null
        return mutableListOf(IntelInfoPlugin.ArrowData(10f, fleet, target, Global.getSector().playerFaction.baseUIColor))
    }

    override fun getCommMessageSound(): String? = null

    /** Where the cargo went: to the player in person, into a storage, sold, or back into the source. */
    private fun outcome(o: TransferOrder): List<String> = listOfNotNull(
        delivered(o.handedUnits, o.handedShips, Text.get("proc.intel.toYou")),
        o.storedAtName?.let { delivered(o.storedUnits, o.storedShips, it) },
        if (o.unitsSold > 0) Text.format("xfer.intel.result.sold", Counts.units(o.unitsSold), Text.credits(o.revenue)) else null,
        if (o.returnedUnits > 0) {
            val back = o.returnedToNames?.distinct()?.takeIf { it.isNotEmpty() }
                ?.joinToString(Text.get("xfer.standing.listSeparator"))
                ?: o.returnSourceId().let { Markets.byId(it)?.name ?: it }
            Text.format("xfer.intel.result.returned", Counts.units(o.returnedUnits), back)
        } else null,
    ).ifEmpty { listOf(Text.get("xfer.intel.result.nothing")) }

    private fun delivered(units: Int, ships: Int, to: String): String? = when {
        units > 0 && ships > 0 -> Text.format("proc.intel.result.deliveredBoth", Counts.units(units), Counts.ships(ships), to)
        ships > 0 -> Text.format("proc.intel.result.deliveredShips", Counts.ships(ships), to)
        units > 0 -> Text.format("proc.intel.result.deliveredGoods", Counts.units(units), to)
        else -> null
    }

    private fun heading(info: TooltipMakerAPI, key: String) {
        val faction = Global.getSector().playerFaction
        info.addSectionHeading(Text.get(key), faction.baseUIColor, faction.darkUIColor, Alignment.MID, 10f)
    }

    companion object {
        private const val serialVersionUID = 1L
        private const val BUTTON_CANCEL = "tih_transfer_cancel"
        private const val BUTTON_CHANGE_RENDEZVOUS = "tih_transfer_change_rendezvous"
        private const val BUTTON_ACK_EXTERNAL = "tih_transfer_ack_external"
        private const val BUTTON_RESUME_PAUSE = "tih_transfer_resume_pause"

        /** What the group does now, with the days to where it is headed. */
        fun status(o: TransferOrder): String {
            if (o.stage == TransferStage.WAITING_FOR_GROUP) return Text.get("xfer.status.waiting")
            if (o.stage == TransferStage.WITH_PLAYER) return Text.get("xfer.status.withPlayer")
            val fleet = Fleets.byId(o.fleetId)
            val target = nextTarget(o)
            val days = if (fleet != null && target != null) Counts.days(TravelTime.days(fleet, fleet, target)) else "?"
            val place = target?.market?.name ?: "?"
            return when (o.stage) {
                TransferStage.PICKING_UP -> when {
                    o.hasNextSource() -> Text.format("xfer.status.pickingUpMore", place, days, o.remainingStops())
                    o.trips == 0 || o.isMultiSource() -> Text.format("xfer.status.pickingUp", place, days)
                    else -> Text.format("xfer.status.nextTrip", place, days, o.trips + 1)
                }
                TransferStage.DELIVERING -> when (o.destination) {
                    TransferDestination.PLAYER -> Text.format("xfer.status.toPlayer", days)
                    TransferDestination.STORAGE -> Text.format("xfer.status.toStorage", place, days)
                    TransferDestination.SELL -> Text.format("xfer.status.toMarket", place, days)
                    TransferDestination.STOCKPILE -> Text.format("xfer.status.toStockpile", place, days)
                }
                else -> Text.format("xfer.status.returning", place, days)
            }
        }

        fun nextTarget(o: TransferOrder): SectorEntityToken? = when (o.stage) {
            TransferStage.PICKING_UP -> Markets.byId(o.activeSourceId())?.primaryEntity
            TransferStage.RETURNING -> {
                val fleet = Fleets.byId(o.fleetId)
                val accessible = o.pendingReturnSources().mapNotNull { id ->
                    Markets.byId(id)?.takeIf { it.primaryEntity != null && Misc.playerHasStorageAccess(it) }
                }
                val chosen = if (fleet != null) accessible.minByOrNull { Misc.getDistanceLY(fleet, it.primaryEntity) } else accessible.firstOrNull()
                chosen?.primaryEntity ?: Markets.byId(o.returnSourceId())?.primaryEntity
            }
            TransferStage.DELIVERING ->
                if (o.destination == TransferDestination.PLAYER) Global.getSector().playerFleet else Markets.byId(o.destinationMarketId)?.primaryEntity
            else -> null
        }

        fun add(orderId: String) {
            val order = TransferManager.get().order(orderId) ?: return
            val name = Fleets.byId(order.fleetId)?.name ?: "?"
            Global.getSector().intelManager.addIntel(TransferIntel(orderId, name), true)
        }

        /** The entry of the transfer [orderId], if it has one. */
        fun of(orderId: String): TransferIntel? = Global.getSector().intelManager.getIntel(TransferIntel::class.java)
            .firstOrNull { (it as TransferIntel).orderId == orderId } as? TransferIntel

        fun end(order: TransferOrder, key: String) {
            of(order.id)?.markEnded(key, order)
        }
    }
}
