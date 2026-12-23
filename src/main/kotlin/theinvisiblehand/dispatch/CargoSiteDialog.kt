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
import org.lwjgl.input.Keyboard
import theinvisiblehand.core.dispatch.CarrierKind
import theinvisiblehand.core.dispatch.DispatchRecord
import theinvisiblehand.core.dispatch.DispatchStage
import theinvisiblehand.game.Fleets
import theinvisiblehand.game.TravelTime
import theinvisiblehand.text.Text

/** Clicking a cache or a drop: see its cargo, who is coming for it and when salvagers will find it; take the cargo back, or call a carrier. */
class CargoSiteDialog : InteractionDialogPlugin {

    private enum class Option { RETRIEVE, CALL, LEAVE }

    private lateinit var dialog: InteractionDialogAPI
    private lateinit var site: SectorEntityToken
    private var recordId: String? = null

    /** The cache or drop belongs to no dispatch, e.g. one that ended while it stayed behind. */
    private var stray = false

    private val record: DispatchRecord? get() = LootDispatchManager.get().record(recordId)

    override fun init(dialog: InteractionDialogAPI) {
        this.dialog = dialog
        site = dialog.interactionTarget
        site.customInteractionDialogImageVisual?.let { dialog.visualPanel.showImageVisual(it) }
        recordId = CargoSites.recordIdOf(site)
        val r = record
        if (r == null) {
            stray = true
            dialog.textPanel.addPara(Text.get("dispatch.site.empty"))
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
                Text.para(dialog.textPanel, "dispatch.site.retrieved", units)
                showOptions(null)
            }
            Option.CALL -> {
                val next = LootDispatchDialog(recordId, introduced = true)
                dialog.plugin = next
                next.init(dialog)
            }
            Option.LEAVE -> {
                if (stray) CargoSites.remove(site)
                dialog.dismiss()
            }
        }
    }

    private fun describe(r: DispatchRecord) {
        val panel = dialog.textPanel
        panel.addPara(Text.get("dispatch.site.holds"))
        DispatchText.manifest(panel, r.manifest)
        val carrier = Fleets.byId(r.fleetId)
        when {
            r.stage == DispatchStage.TO_SITE && carrier != null ->
                Text.para(panel, "dispatch.site.carrierComing", carrier.name, Text.days(TravelTime.days(carrier, carrier, site)))
            r.stage == DispatchStage.AWAITING_DISPATCH ->
                panel.addPara(Text.get("dispatch.site.awaitingDispatch"))
            else -> panel.addPara(Text.get("dispatch.site.noCarrier"))
        }
        LootDispatchManager.get().daysUntilLooted(r)?.let { Text.para(panel, "dispatch.site.lootedIn", Text.days(it)) }
    }

    private fun showOptions(r: DispatchRecord?) {
        val options = dialog.optionPanel
        options.clearOptions()
        if (r != null) {
            options.addOption(Text.get("dispatch.site.option.retrieve"), Option.RETRIEVE, Text.get("dispatch.site.option.retrieveTip"))
            if (r.stage == DispatchStage.ORPHANED) options.addOption(Text.get("dispatch.site.option.call"), Option.CALL)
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
 * Opens [CargoSiteDialog] for loot sites and [DispatchOrdersDialog] for couriers. Task groups keep
 * Nexerelin's dialog, whose comm link offers [DispatchOrdersDialog] (rules.csv). Transient: registered
 * again on every game load.
 */
class LootDispatchCampaignPlugin : BaseCampaignPlugin() {
    override fun getId(): String = "tih_loot_dispatch"

    override fun isTransient(): Boolean = true

    override fun pickInteractionDialogPlugin(interactionTarget: SectorEntityToken?): PluginPick<InteractionDialogPlugin>? {
        if (CargoSites.isSite(interactionTarget)) return PluginPick(CargoSiteDialog(), CampaignPlugin.PickPriority.MOD_SPECIFIC)
        val fleet = interactionTarget as? CampaignFleetAPI ?: return null
        val record = LootDispatchManager.get().carriedBy(fleet)?.takeIf { it.carrier == CarrierKind.COURIER } ?: return null
        return PluginPick(DispatchOrdersDialog(record.id), CampaignPlugin.PickPriority.MOD_SPECIFIC)
    }
}
