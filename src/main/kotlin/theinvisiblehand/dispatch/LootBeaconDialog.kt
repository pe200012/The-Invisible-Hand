package theinvisiblehand.dispatch

import com.fs.starfarer.api.PluginPick
import com.fs.starfarer.api.campaign.BaseCampaignPlugin
import com.fs.starfarer.api.campaign.CampaignFleetAPI
import com.fs.starfarer.api.campaign.CampaignPlugin
import com.fs.starfarer.api.campaign.InteractionDialogAPI
import com.fs.starfarer.api.campaign.InteractionDialogPlugin
import com.fs.starfarer.api.campaign.SectorEntityToken
import com.fs.starfarer.api.campaign.rules.MemoryAPI
import com.fs.starfarer.api.combat.EngagementResultAPI
import com.fs.starfarer.api.impl.campaign.fleets.RouteLocationCalculator
import org.lwjgl.input.Keyboard
import theinvisiblehand.core.dispatch.CarrierKind
import theinvisiblehand.core.dispatch.DispatchRecord
import theinvisiblehand.core.dispatch.DispatchStage
import theinvisiblehand.game.Fleets
import theinvisiblehand.text.Text

/** Clicking a loot beacon: see its cargo and who is coming for it, take the cargo back, or call a carrier. */
class LootBeaconDialog : InteractionDialogPlugin {

    private enum class Option { RETRIEVE, CALL, LEAVE }

    private lateinit var dialog: InteractionDialogAPI
    private lateinit var beacon: SectorEntityToken
    private var recordId: String? = null

    /** The beacon belongs to no dispatch, e.g. one that ended while the beacon stayed behind. */
    private var stray = false

    private val record: DispatchRecord? get() = LootDispatchManager.get().record(recordId)

    override fun init(dialog: InteractionDialogAPI) {
        this.dialog = dialog
        beacon = dialog.interactionTarget
        beacon.customInteractionDialogImageVisual?.let { dialog.visualPanel.showImageVisual(it) }
        recordId = LootBeacons.recordIdOf(beacon)
        val r = record
        if (r == null) {
            stray = true
            dialog.textPanel.addPara(Text.get("dispatch.beacon.empty"))
            showOptions(null)
            return
        }
        describe(r)
        showOptions(r)
    }

    override fun optionSelected(optionText: String?, optionData: Any?) {
        when (optionData) {
            Option.RETRIEVE -> {
                val id = recordId ?: return
                val units = LootDispatchManager.get().retrieve(id)
                Text.para(dialog.textPanel, "dispatch.beacon.retrieved", units)
                showOptions(null)
            }
            Option.CALL -> {
                val next = LootDispatchDialog(recordId)
                dialog.plugin = next
                next.init(dialog)
            }
            Option.LEAVE -> {
                if (stray) LootBeacons.remove(beacon)
                dialog.dismiss()
            }
        }
    }

    private fun describe(r: DispatchRecord) {
        val panel = dialog.textPanel
        panel.addPara(Text.get("dispatch.beacon.holds"))
        DispatchText.manifest(panel, r.manifest)
        val carrier = Fleets.byId(r.fleetId)
        if (r.stage == DispatchStage.TO_BEACON && carrier != null) {
            Text.para(panel, "dispatch.beacon.carrierComing", carrier.name, Text.days(RouteLocationCalculator.getTravelDays(carrier, beacon)))
        } else {
            panel.addPara(Text.get("dispatch.beacon.noCarrier"))
        }
    }

    private fun showOptions(r: DispatchRecord?) {
        val options = dialog.optionPanel
        options.clearOptions()
        if (r != null) {
            options.addOption(Text.get("dispatch.beacon.option.retrieve"), Option.RETRIEVE, Text.get("dispatch.beacon.option.retrieveTip"))
            if (r.stage == DispatchStage.ORPHANED) options.addOption(Text.get("dispatch.beacon.option.call"), Option.CALL)
        }
        options.addOption(Text.get("dispatch.option.leave"), Option.LEAVE)
        options.setShortcut(Option.LEAVE, Keyboard.KEY_ESCAPE, false, false, false, true)
    }

    override fun optionMousedOver(optionText: String?, optionData: Any?) = Unit

    override fun advance(amount: Float) = Unit

    override fun backFromEngagement(battleResult: EngagementResultAPI?) = Unit

    override fun getContext(): Any? = null

    override fun getMemoryMap(): MutableMap<String, MemoryAPI> = mutableMapOf()
}

/**
 * Opens [LootBeaconDialog] for loot beacons and [DispatchOrdersDialog] for couriers. Task groups keep
 * Nexerelin's dialog. Transient: registered again on every game load.
 */
class LootDispatchCampaignPlugin : BaseCampaignPlugin() {
    override fun getId(): String = "tih_loot_dispatch"

    override fun isTransient(): Boolean = true

    override fun pickInteractionDialogPlugin(interactionTarget: SectorEntityToken?): PluginPick<InteractionDialogPlugin>? {
        if (LootBeacons.isBeacon(interactionTarget)) return PluginPick(LootBeaconDialog(), CampaignPlugin.PickPriority.MOD_SPECIFIC)
        val fleet = interactionTarget as? CampaignFleetAPI ?: return null
        val recordId = fleet.memoryWithoutUpdate.getString(LootDispatchManager.MEM_DISPATCH_ID) ?: return null
        val record = LootDispatchManager.get().record(recordId) ?: return null
        if (record.carrier != CarrierKind.COURIER || record.fleetId != fleet.id) return null
        return PluginPick(DispatchOrdersDialog(recordId), CampaignPlugin.PickPriority.MOD_SPECIFIC)
    }
}
