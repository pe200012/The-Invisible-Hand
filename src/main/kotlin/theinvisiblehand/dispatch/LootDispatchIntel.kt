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
import theinvisiblehand.game.Fleets
import theinvisiblehand.game.IntelEnding
import theinvisiblehand.game.Markets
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

    private val record: DispatchRecord? get() = if (endKey == null) LootDispatchManager.get().record(recordId) else null

    fun markEnded(key: String) {
        endKey = key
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
        val r = record ?: return
        info.addPara(DispatchText.status(r), tc, initPad)
    }

    override fun createSmallDescription(info: TooltipMakerAPI, width: Float, height: Float) {
        val opad = 10f
        val pad = 3f
        val r = record ?: return

        info.addPara(DispatchText.status(r), opad)
        eta(r)?.let { Text.para(info, pad, "dispatch.intel.eta", Text.days(it)) }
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
        if (r.stage == DispatchStage.ORPHANED && LootBeacons.byId(r.beaconId) != null) {
            info.addPara(Text.get("dispatch.intel.orphanedHelp"), Misc.getHighlightColor(), opad)
            addGenericButton(info, width, Text.get("dispatch.beacon.option.call"), BUTTON_CALL)
        }
        if (LootDispatchManager.get().hasOrders(r)) addGenericButton(info, width, Text.get("dispatch.intel.button.orders"), BUTTON_ORDERS)
    }

    override fun buttonPressConfirmed(buttonId: Any?, ui: IntelUIAPI) {
        val refresh = { ui.updateUIForItem(this) }
        when (buttonId) {
            BUTTON_ORDERS -> ui.showDialog(null, DispatchOrdersDialog(recordId, refresh))
            BUTTON_CALL -> ui.showDialog(null, LootDispatchDialog(recordId, refresh))
            else -> super.buttonPressConfirmed(buttonId, ui)
        }
    }

    override fun getMapLocation(map: SectorMapAPI?): SectorEntityToken? = record?.let { LootDispatchManager.get().cargoLocation(it) }

    override fun getArrowData(map: SectorMapAPI?): MutableList<IntelInfoPlugin.ArrowData>? {
        val r = record ?: return null
        val fleet = Fleets.byId(r.fleetId) ?: return null
        val target = Markets.byId(r.targetMarketId)?.primaryEntity ?: return null
        val color = Global.getSector().playerFaction.baseUIColor
        val beacon = LootBeacons.byId(r.beaconId)
        return when {
            r.stage == DispatchStage.TO_BEACON && beacon != null ->
                mutableListOf(IntelInfoPlugin.ArrowData(10f, fleet, beacon, color), IntelInfoPlugin.ArrowData(10f, beacon, target, color))
            r.stage == DispatchStage.TRAVELING -> mutableListOf(IntelInfoPlugin.ArrowData(10f, fleet, target, color))
            else -> null
        }
    }

    override fun getCommMessageSound(): String? = null

    /** Days until the cargo reaches its destination, while a carrier has it in hand or is on its way. */
    private fun eta(r: DispatchRecord): Float? {
        val fleet = Fleets.byId(r.fleetId) ?: return null
        val target = Markets.byId(r.targetMarketId)?.primaryEntity ?: return null
        val beacon = LootBeacons.byId(r.beaconId)
        return when (r.stage) {
            DispatchStage.TO_BEACON ->
                beacon?.let { RouteLocationCalculator.getTravelDays(fleet, it) + RouteLocationCalculator.getTravelDays(it, target) }
            DispatchStage.TRAVELING -> RouteLocationCalculator.getTravelDays(fleet, target)
            else -> null
        }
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

        fun add(recordId: String) {
            Global.getSector().intelManager.addIntel(LootDispatchIntel(recordId), true)
        }

        /** Ends the entry of [recordId], if it has one; v2.0.0 dispatches have none. */
        fun end(recordId: String, key: String?) {
            val intel = Global.getSector().intelManager.getIntel(LootDispatchIntel::class.java)
                .firstOrNull { (it as LootDispatchIntel).recordId == recordId } as? LootDispatchIntel ?: return
            if (key != null) intel.markEnded(key) else intel.endImmediately()
        }
    }
}
