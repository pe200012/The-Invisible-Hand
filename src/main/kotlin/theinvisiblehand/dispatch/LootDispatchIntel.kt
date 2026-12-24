package theinvisiblehand.dispatch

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
import theinvisiblehand.core.dispatch.CarrierKind
import theinvisiblehand.core.dispatch.DispatchRecord
import theinvisiblehand.core.dispatch.DispatchStage
import theinvisiblehand.game.CampaignClock
import theinvisiblehand.game.Fleets
import theinvisiblehand.game.IntelEnding
import theinvisiblehand.game.Markets
import theinvisiblehand.game.TravelTime
import theinvisiblehand.text.Text
import java.awt.Color

/**
 * Intel entry for one loot dispatch: where the cargo is, who carries it and where to. Saved by the intel
 * manager: never rename or move this class.
 */
class LootDispatchIntel(val recordId: String) : BaseIntelPlugin() {

    /** Text key of how the dispatch ended; null while it runs. */
    private var endKey: String? = null

    /** The destination's name, kept for the title once the dispatch has ended. */
    private var destination: String? = null

    /** The dispatch as it ended, for the summary; null while it runs. */
    private var result: DispatchRecord? = null

    private val record: DispatchRecord? get() = if (endKey == null) LootDispatchManager.get().record(recordId) else null

    fun markEnded(key: String, result: DispatchRecord) {
        endKey = key
        this.result = result
        IntelEnding.afterDelay(this)
    }

    override fun getName(): String {
        record?.targetMarketId?.let { id -> Markets.byId(id)?.name?.let { destination = it } }
        val title = destination?.let { Text.format("dispatch.intel.title", it) } ?: Text.get("dispatch.intel.titlePlain")
        val ended = endKey ?: return title
        return Text.format("dispatch.intel.titleEnded", title, Text.get(ended))
    }

    override fun getIcon(): String = LootDispatchManager.ICON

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
            for ((key, args) in outcomes(ended, detailed = false)) {
                Text.para(info, pad, key, *args, color = tc)
                pad = 0f
            }
            return
        }
        val r = record ?: return
        info.addPara(DispatchText.status(r), tc, initPad)
    }

    override fun createSmallDescription(info: TooltipMakerAPI, width: Float, height: Float) {
        val opad = 10f
        val pad = 3f
        endKey?.let { return describeEnded(info, it) }
        val r = record ?: return

        info.addPara(DispatchText.status(r), opad)
        val paused = r.pausedReason
        if (paused != null) {
            when {
                paused.startsWith(LootDispatchManager.EXTERNAL_UNKNOWN_PREFIX) -> {
                    info.addPara(Text.get("combat.intel.pausedExternalUnknown"), Misc.getNegativeHighlightColor(), pad)
                    addGenericButton(info, width, Text.get("combat.intel.button.ackExternal"), BUTTON_ACK_EXTERNAL)
                }
                paused.startsWith(LootDispatchManager.STORE_FREIGHT_DUE_PREFIX) -> {
                    val parts = paused.removePrefix(LootDispatchManager.STORE_FREIGHT_DUE_PREFIX).split(':')
                    val due = parts.getOrNull(1)?.toFloatOrNull() ?: 0f
                    val destName = Markets.byId(parts.getOrNull(0))?.name ?: (parts.getOrNull(0) ?: "?")
                    Text.para(info, pad, "dispatch.intel.storeFreightDue", listOf(destName to Misc.getHighlightColor(), Text.credits(due) to Misc.getNegativeHighlightColor()))
                    addGenericButton(info, width, Text.get("dispatch.intel.button.payStoreFreight"), BUTTON_PAY_STORE_FREIGHT)
                    addGenericButton(info, width, Text.get("dispatch.intel.button.cancelPaused"), BUTTON_CANCEL_PAUSED)
                }
                paused.startsWith("retreat_repair:") -> {
                    info.addPara(Text.get("combat.intel.pausedRetreat"), Misc.getNegativeHighlightColor(), pad)
                    addGenericButton(info, width, Text.get("combat.intel.button.resume"), BUTTON_RESUME_PAUSE)
                }
                paused == "nex_rebuild_paused" -> info.addPara(Text.get("combat.intel.pausedRebuild"), Misc.getNegativeHighlightColor(), pad)
                paused == "nex_disband_pending" -> info.addPara(Text.get("combat.intel.pausedDisband"), Misc.getNegativeHighlightColor(), pad)
                paused == "missing_grace" -> info.addPara(Text.get("combat.intel.pausedMissingGrace"), Misc.getNegativeHighlightColor(), pad)
                else -> {
                    info.addPara(Text.get("dispatch.intel.pausedGeneric"), Misc.getNegativeHighlightColor(), pad)
                    addGenericButton(info, width, Text.get("combat.intel.button.resume"), BUTTON_RESUME_PAUSE)
                    addGenericButton(info, width, Text.get("dispatch.intel.button.cancelPaused"), BUTTON_CANCEL_PAUSED)
                }
            }
        }
        r.pendingIntent?.let { intent ->
            val left = (0f).coerceAtLeast(((intent.deliverAt - CampaignClock.now()).toDouble() / theinvisiblehand.core.logistics.CommDelayRules.MS_PER_DAY).toFloat())
            Text.para(info, pad, "dispatch.intel.pendingIntent", Text.days(left))
        }
        eta(r)?.let { Text.para(info, pad, "dispatch.intel.eta", Text.days(it)) }
        LootDispatchManager.get().daysUntilLooted(r)?.let { Text.para(info, pad, "dispatch.site.lootedIn", Text.days(it)) }
        val carrier = Fleets.byId(r.fleetId)
        if (carrier != null) Text.para(info, pad, "dispatch.intel.carrier", carrier.name)
        if (r.carrier == CarrierKind.COURIER && r.feeRate > 0f) {
            Text.para(info, pad, "dispatch.intel.fee", "${Math.round(r.feeRate * 100f)}%")
        }

        heading(info, "dispatch.intel.section.cargo")
        for (line in r.manifest.sortedByDescending { it.quantity }.take(MANIFEST_LINES)) {
            Text.para(info, pad, "dispatch.intel.cargoLine", DispatchPricing.displayName(line.key), Math.round(line.quantity))
        }
        if (r.manifest.size > MANIFEST_LINES) Text.para(info, pad, "dispatch.intel.cargoMore", r.manifest.size - MANIFEST_LINES)
        if (r.stage == DispatchStage.ORPHANED && CargoSites.byId(r.siteId) != null) {
            info.addPara(Text.get("dispatch.intel.orphanedHelp"), Misc.getHighlightColor(), opad)
            addGenericButton(info, width, Text.get("dispatch.site.option.call"), BUTTON_CALL)
        }
        if (LootDispatchManager.get().hasOrders(r)) addGenericButton(info, width, Text.get("dispatch.intel.button.orders"), BUTTON_ORDERS)
    }

    override fun buttonPressConfirmed(buttonId: Any?, ui: IntelUIAPI) {
        val refresh = { ui.updateUIForItem(this) }
        when (buttonId) {
            BUTTON_ORDERS -> ui.showDialog(null, DispatchOrdersDialog(recordId, refresh))
            BUTTON_CALL -> ui.showDialog(null, LootDispatchDialog(recordId, refresh))
            BUTTON_ACK_EXTERNAL -> {
                LootDispatchManager.get().acknowledgeExternalUnknown(recordId)
                refresh()
            }
            BUTTON_PAY_STORE_FREIGHT -> {
                LootDispatchManager.get().payStoreFreightAndReroute(recordId)
                refresh()
            }
            BUTTON_CANCEL_PAUSED -> {
                LootDispatchManager.get().cancelPausedDispatch(recordId)
                refresh()
            }
            BUTTON_RESUME_PAUSE -> {
                record?.fleetId?.let { theinvisiblehand.game.CombatReconciler.get().resumeFromPause(it) }
                refresh()
            }
            else -> super.buttonPressConfirmed(buttonId, ui)
        }
    }

    override fun getMapLocation(map: SectorMapAPI?): SectorEntityToken? = record?.let { LootDispatchManager.get().cargoLocation(it) }

    override fun getArrowData(map: SectorMapAPI?): MutableList<IntelInfoPlugin.ArrowData>? {
        val r = record ?: return null
        val fleet = Fleets.byId(r.fleetId) ?: return null
        val target = Markets.byId(r.targetMarketId)?.primaryEntity ?: return null
        val color = Global.getSector().playerFaction.baseUIColor
        val site = CargoSites.byId(r.siteId)
        return when {
            r.stage == DispatchStage.TO_SITE && site != null ->
                mutableListOf(IntelInfoPlugin.ArrowData(10f, fleet, site, color), IntelInfoPlugin.ArrowData(10f, site, target, color))
            r.stage == DispatchStage.TRAVELING -> mutableListOf(IntelInfoPlugin.ArrowData(10f, fleet, target, color))
            else -> null
        }
    }

    override fun getCommMessageSound(): String? = null

    /** Days until the cargo reaches its destination, while a carrier has it in hand or is on its way. */
    private fun eta(r: DispatchRecord): Float? {
        val fleet = Fleets.byId(r.fleetId) ?: return null
        val target = Markets.byId(r.targetMarketId)?.primaryEntity ?: return null
        val site = CargoSites.byId(r.siteId)
        val scale = TravelTime.scale(fleet)
        return when (r.stage) {
            DispatchStage.TO_SITE ->
                site?.let { (RouteLocationCalculator.getTravelDays(fleet, it) + RouteLocationCalculator.getTravelDays(it, target)) * scale }
            DispatchStage.TRAVELING -> RouteLocationCalculator.getTravelDays(fleet, target) * scale
            else -> null
        }
    }

    /**
     * What became of the cargo, one line per outcome the dispatch had. [detailed] adds what was sold and
     * what the carrier was paid.
     */
    private fun outcomes(r: DispatchRecord, detailed: Boolean): List<Pair<String, Array<Any>>> {
        val lines = ArrayList<Pair<String, Array<Any>>>()
        if (detailed && r.unitsSold > 0) {
            lines += "dispatch.intel.result.sold" to arrayOf(r.unitsSold, r.soldGoodsLabel() ?: Text.get("dispatch.mixedGoods"))
        }
        if (r.revenue > 0f) lines += "dispatch.intel.result.received" to arrayOf(Text.credits(r.revenue))
        if (detailed && r.feePaid > 0f) lines += "dispatch.intel.result.fee" to arrayOf(Text.credits(r.feePaid))
        if (r.storedUnits > 0) lines += "dispatch.intel.result.stored" to arrayOf(r.storedUnits, r.storedAtName ?: "?")
        if (r.returnedUnits > 0) lines += "dispatch.intel.result.returned" to arrayOf(r.returnedUnits)
        val left = r.manifestUnits()
        when {
            left <= 0 -> Unit
            endKey == END_GROUP_GONE -> lines += "dispatch.intel.result.withGroup" to arrayOf(left)
            endKey == END_LOST || endKey == END_LOOTED -> lines += "dispatch.intel.result.lost" to arrayOf(left)
        }
        if (detailed && r.prepaid > 0f) lines += "dispatch.intel.result.prepaid" to arrayOf(Text.credits(r.prepaid))
        return lines
    }

    private fun describeEnded(info: TooltipMakerAPI, key: String) {
        val opad = 10f
        val pad = 3f
        when (key) {
            END_LOST -> info.addPara(Text.get("dispatch.intel.ended.lost"), opad)
            END_GROUP_GONE -> info.addPara(Text.get("dispatch.intel.ended.groupGone"), opad)
            END_LOOTED -> info.addPara(Text.get("dispatch.intel.ended.looted"), opad)
        }
        val r = result ?: return
        heading(info, "dispatch.intel.section.result")
        outcomes(r, detailed = true).forEachIndexed { i, (line, args) -> Text.para(info, if (i == 0) opad else pad, line, *args) }
        // Only a sale paid for up front has a net that no line above already shows.
        if (r.revenue > 0f && r.prepaid > 0f) {
            val net = r.revenue - r.prepaid
            val color = if (net >= 0f) Misc.getPositiveHighlightColor() else Misc.getNegativeHighlightColor()
            Text.para(info, pad, "dispatch.intel.result.net", listOf(Text.credits(net) to color))
        }
        if (r.bookedManifest.isEmpty()) return
        heading(info, "dispatch.intel.section.booked")
        for (line in r.bookedManifest.sortedByDescending { it.quantity }.take(MANIFEST_LINES)) {
            Text.para(info, pad, "dispatch.intel.cargoLine", DispatchPricing.displayName(line.key), Math.round(line.quantity))
        }
        if (r.bookedManifest.size > MANIFEST_LINES) Text.para(info, pad, "dispatch.intel.cargoMore", r.bookedManifest.size - MANIFEST_LINES)
    }

    private fun heading(info: TooltipMakerAPI, key: String) {
        val faction = Global.getSector().playerFaction
        info.addSectionHeading(Text.get(key), faction.baseUIColor, faction.darkUIColor, Alignment.MID, 10f)
    }

    companion object {
        private const val serialVersionUID = 1L
        private const val MANIFEST_LINES = 12
        private const val BUTTON_ORDERS = "tih_dispatch_orders"
        private const val BUTTON_CALL = "tih_dispatch_call"
        private const val BUTTON_ACK_EXTERNAL = "tih_dispatch_ack_external"
        private const val BUTTON_RESUME_PAUSE = "tih_dispatch_resume_pause"
        private const val BUTTON_PAY_STORE_FREIGHT = "tih_dispatch_pay_store_freight"
        private const val BUTTON_CANCEL_PAUSED = "tih_dispatch_cancel_paused"
        private const val END_LOST = "dispatch.intel.end.lost"
        private const val END_GROUP_GONE = "dispatch.intel.end.groupGone"
        private const val END_LOOTED = "dispatch.intel.end.looted"

        fun add(recordId: String) {
            Global.getSector().intelManager.addIntel(LootDispatchIntel(recordId), true)
        }

        /** Ends the entry of [record], if it has one; v2.0.0 dispatches have none. */
        fun end(record: DispatchRecord, key: String?) {
            val intel = Global.getSector().intelManager.getIntel(LootDispatchIntel::class.java)
                .firstOrNull { (it as LootDispatchIntel).recordId == record.id } as? LootDispatchIntel ?: return
            if (key != null) intel.markEnded(key, record) else intel.endImmediately()
        }
    }
}
