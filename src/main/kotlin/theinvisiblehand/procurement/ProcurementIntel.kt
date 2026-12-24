package theinvisiblehand.procurement

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.SectorEntityToken
import com.fs.starfarer.api.campaign.comm.IntelInfoPlugin
import com.fs.starfarer.api.impl.campaign.fleets.RouteLocationCalculator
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
import theinvisiblehand.core.procurement.Delivery
import theinvisiblehand.core.procurement.OrderStage
import theinvisiblehand.core.procurement.ProcurementOrder
import theinvisiblehand.game.CampaignClock
import theinvisiblehand.game.CommLinks
import theinvisiblehand.game.Fleets
import theinvisiblehand.game.IntelEnding
import theinvisiblehand.game.Markets
import theinvisiblehand.game.TravelTime
import theinvisiblehand.text.Text
import java.awt.Color

/**
 * Intel entry for one procurement order: what was bought, what is left and where the task group goes
 * next. Saved by the intel manager: never rename or move this class.
 */
class ProcurementIntel(val orderId: String, private val fleetName: String) : BaseIntelPlugin() {

    /** Text key of how the order ended; null while it runs. */
    private var endKey: String? = null

    /** The order as it ended, for the summary; null while it runs. */
    private var result: ProcurementOrder? = null

    private val order: ProcurementOrder? get() = if (endKey == null) ProcurementManager.get().order(orderId) else null

    fun markEnded(key: String, result: ProcurementOrder) {
        endKey = key
        this.result = result
        IntelEnding.afterDelay(this)
    }

    override fun getName(): String {
        val title = Text.format("proc.intel.title", fleetName)
        val ended = endKey ?: return title
        return Text.format("proc.intel.titleEnded", title, Text.get(ended))
    }

    override fun getIcon(): String = ProcurementManager.ICON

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
            Text.para(info, initPad, "proc.intel.result.spent", Text.credits(ended.spent), color = tc)
            for (line in delivered(ended)) info.addPara(line, tc, 0f)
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
            heading(info, "proc.intel.section.result")
            Text.para(info, opad, "proc.intel.result.spent", Text.credits(ended.spent))
            for (line in delivered(ended)) info.addPara(line, pad)
            if (ended.towFeePaid > 0f) Text.para(info, pad, "proc.intel.towFeePaid", Text.credits(ended.towFeePaid))
            lines(info, ended)
            return
        }
        val o = order ?: return
        info.addPara(status(o), opad)
        val paused = o.pausedReason
        if (paused != null) {
            when {
                paused.startsWith(ProcurementManager.EXTERNAL_UNKNOWN_PREFIX) -> {
                    info.addPara(Text.get("combat.intel.pausedExternalUnknown"), Misc.getNegativeHighlightColor(), pad)
                    addGenericButton(info, width, Text.get("combat.intel.button.ackExternal"), BUTTON_ACK_EXTERNAL)
                }
                paused == ProcurementManager.PAUSE_NO_STORAGE -> {
                    info.addPara(Text.get("combat.intel.pausedNoStorage"), Misc.getNegativeHighlightColor(), pad)
                    addGenericButton(info, width, Text.get("combat.intel.button.resume"), BUTTON_RESUME_PAUSE)
                }
                paused == ProcurementManager.PAUSE_FUEL_RANGE -> {
                    info.addPara(Text.get("handover.intel.pausedFuelRange"), Misc.getNegativeHighlightColor(), pad)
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
        eta(o)?.let { Text.para(info, pad, "proc.intel.eta", Counts.days(it)) }
        Text.para(info, pad, "proc.intel.spentSoFar", Text.credits(o.spent))
        if (o.handoverFeePaid > 0L) Text.para(info, pad, "handover.intel.feePaid", Text.credits(o.handoverFeePaid.toFloat()))
        if (o.towFuel > 0f) Text.para(info, pad, "proc.intel.towFuel", Math.round(o.towFuel))
        if (o.stage == OrderStage.DELIVERING && o.delivery == Delivery.PLAYER) {
            HandoverRules.daysRemaining(CampaignClock.now(), o.pursuitDeadlineAt)?.let { left ->
                Text.para(info, pad, "handover.intel.pursuitLeft", Text.days(left))
            }
        }
        if (o.stage == OrderStage.WITH_PLAYER) {
            HandoverRules.daysRemaining(CampaignClock.now(), o.followDeadlineAt)?.let { left ->
                Text.para(info, pad, "handover.intel.followLeft", Text.days(left))
            }
            info.addPara(Text.get("proc.intel.withPlayerHelp"), Misc.getHighlightColor(), opad)
        }
        lines(info, o)
        if (o.stops.isNotEmpty()) {
            heading(info, "proc.intel.section.route")
            for ((i, stop) in o.stops.withIndex()) {
                val name = Markets.byId(stop.marketId)?.name ?: stop.marketId
                Text.para(info, if (i == 0) opad else pad, "proc.intel.stop", name, Counts.units(stop.purchases.sumOf { it.quantity }))
            }
        }
        if (canOfferRendezvousChange(o)) {
            addGenericButton(info, width, Text.get("handover.intel.button.changeRendezvous"), BUTTON_CHANGE_RENDEZVOUS)
        }
        if (o.stage == OrderStage.WAITING_FOR_GROUP || o.stage == OrderStage.BUYING || o.stage == OrderStage.DELIVERING) {
            addGenericButton(info, width, Text.get("proc.intel.button.cancel"), BUTTON_CANCEL)
        }
    }

    private fun canOfferRendezvousChange(o: ProcurementOrder): Boolean =
        o.delivery == Delivery.PLAYER &&
            o.stage != OrderStage.RETURNING &&
            o.stage != OrderStage.WITH_PLAYER &&
            !CommLinks.isPlayerAtRendezvous(o.rendezvousSystemId, o.rendezvousHyperX, o.rendezvousHyperY)

    private fun lines(info: TooltipMakerAPI, o: ProcurementOrder) {
        heading(info, "proc.intel.section.order")
        val bad = Misc.getNegativeHighlightColor()
        val black = o.purchases.filter { it.blackMarket }.groupBy { it.lineId }
        for ((i, line) in o.lines.withIndex()) {
            val pad = if (i == 0) 10f else 3f
            val why = line.shortfall
            val replaced = line.replacementName
            if (replaced != null) {
                Text.para(
                    info, pad, "proc.intel.lineReplaced",
                    listOf(line.name to Misc.getTextColor(), line.bought to hl(), line.wanted to hl(), replaced to hl()),
                )
            } else if (why != null && line.dropped > 0) {
                Text.para(
                    info, pad, "proc.intel.lineShort",
                    listOf(line.name to Misc.getTextColor(), line.bought to hl(), line.wanted to hl(), Text.get("proc.shortfall.${why.name}") to bad),
                )
            } else {
                Text.para(info, pad, "proc.intel.line", listOf(line.name to Misc.getTextColor(), line.bought to hl(), line.wanted to hl()))
            }
            val purchases = black[line.id] ?: continue
            bullet(info)
            for (purchase in purchases) {
                Text.para(info, 2f, "proc.intel.blackMarket", purchase.marketName, purchase.quantity, Text.credits(purchase.cost))
            }
            unindent(info)
        }
    }

    override fun doesButtonHaveConfirmDialog(buttonId: Any?): Boolean =
        buttonId == BUTTON_CANCEL || buttonId == BUTTON_CHANGE_RENDEZVOUS

    override fun createConfirmationPrompt(buttonId: Any?, prompt: TooltipMakerAPI) {
        if (buttonId == BUTTON_CHANGE_RENDEZVOUS) {
            val quote = ProcurementManager.get().quoteRendezvousChange(orderId)
            val delta = quote?.deltaFee ?: 0L
            Text.para(prompt, 0f, "handover.intel.changeRendezvousConfirm", Text.credits(delta.toFloat()))
            return
        }
        prompt.addPara(Text.get("proc.intel.cancelConfirm"), 0f)
    }

    override fun buttonPressConfirmed(buttonId: Any?, ui: IntelUIAPI) {
        when (buttonId) {
            BUTTON_CANCEL -> {
                ProcurementManager.get().cancelOrQueue(orderId)
                ui.updateUIForItem(this)
            }
            BUTTON_CHANGE_RENDEZVOUS -> {
                ProcurementManager.get().changeRendezvousOrQueue(orderId)
                ui.updateUIForItem(this)
            }
            BUTTON_ACK_EXTERNAL -> {
                ProcurementManager.get().acknowledgeExternalUnknown(orderId)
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

    private fun status(o: ProcurementOrder): String = when (o.stage) {
        OrderStage.WAITING_FOR_GROUP -> Text.get("proc.status.waiting")
        // The group buys the moment it arrives, so while buying it is always on its way to the next market.
        OrderStage.BUYING -> {
            val next = o.stops.firstOrNull()?.let { Markets.byId(it.marketId) }
            val fleet = Fleets.byId(o.fleetId)
            if (next == null || fleet == null) {
                Text.get("proc.status.planning")
            } else {
                val days = TravelTime.days(fleet, fleet, next.primaryEntity)
                Text.format("proc.status.buying", next.name, Counts.days(days), Counts.markets(o.stops.size))
            }
        }
        OrderStage.DELIVERING -> if (o.delivery == Delivery.PLAYER) {
            Text.get("proc.status.toPlayer")
        } else {
            Text.format("proc.status.toStorage", Markets.byId(o.storageMarketId)?.name ?: "?")
        }
        OrderStage.WITH_PLAYER -> Text.get("proc.status.withPlayer")
        OrderStage.RETURNING -> Text.format("proc.status.returning", Markets.byId(o.storageMarketId)?.name ?: "?")
    }

    private fun nextTarget(o: ProcurementOrder): SectorEntityToken? = when (o.stage) {
        OrderStage.BUYING -> o.stops.firstOrNull()?.let { Markets.byId(it.marketId)?.primaryEntity }
        OrderStage.DELIVERING ->
            if (o.delivery == Delivery.PLAYER) Global.getSector().playerFleet else Markets.byId(o.storageMarketId)?.primaryEntity
        OrderStage.RETURNING -> Markets.byId(o.storageMarketId)?.primaryEntity
        else -> null
    }

    /** Days until the group reaches the player or the storage, over the remaining stops. */
    private fun eta(o: ProcurementOrder): Float? {
        val fleet = Fleets.byId(o.fleetId) ?: return null
        if (o.stage != OrderStage.BUYING && o.stage != OrderStage.DELIVERING && o.stage != OrderStage.RETURNING) return null
        val points = o.stops.mapNotNull { Markets.byId(it.marketId)?.primaryEntity } +
            listOfNotNull(if (o.delivery == Delivery.PLAYER) Global.getSector().playerFleet else Markets.byId(o.storageMarketId)?.primaryEntity)
        var days = 0f
        var from: SectorEntityToken = fleet
        for (to in points) {
            days += RouteLocationCalculator.getTravelDays(from, to)
            from = to
        }
        return days * TravelTime.scale(fleet)
    }

    /** What reached the player in person and what went into a storage, one line each. */
    private fun delivered(o: ProcurementOrder): List<String> = listOfNotNull(
        delivered(o.handedUnits, o.handedShips, Text.get("proc.intel.toYou")),
        o.storedAtName?.let { delivered(o.storedUnits, o.storedShips, it) },
    )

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

    private fun hl() = Misc.getHighlightColor()

    companion object {
        private const val serialVersionUID = 1L
        private const val BUTTON_CANCEL = "tih_procurement_cancel"
        private const val BUTTON_CHANGE_RENDEZVOUS = "tih_procurement_change_rendezvous"
        private const val BUTTON_ACK_EXTERNAL = "tih_procurement_ack_external"
        private const val BUTTON_RESUME_PAUSE = "tih_procurement_resume_pause"

        fun add(orderId: String) {
            val order = ProcurementManager.get().order(orderId) ?: return
            val name = Fleets.byId(order.fleetId)?.name ?: "?"
            Global.getSector().intelManager.addIntel(ProcurementIntel(orderId, name), true)
        }

        /** The entry of the order [orderId], if it has one. */
        fun of(orderId: String): ProcurementIntel? = Global.getSector().intelManager.getIntel(ProcurementIntel::class.java)
            .firstOrNull { (it as ProcurementIntel).orderId == orderId } as? ProcurementIntel

        fun end(order: ProcurementOrder, key: String) {
            of(order.id)?.markEnded(key, order)
        }
    }
}
