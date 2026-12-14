package theinvisiblehand.abilities

import com.fs.starfarer.api.EveryFrameScript
import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.CampaignFleetAPI
import com.fs.starfarer.api.campaign.InteractionDialogPlugin
import com.fs.starfarer.api.campaign.SectorEntityToken
import com.fs.starfarer.api.impl.campaign.abilities.BaseDurationAbility
import com.fs.starfarer.api.ui.TooltipMakerAPI
import com.fs.starfarer.api.util.Misc
import theinvisiblehand.config.ModSettings
import theinvisiblehand.dispatch.LootDispatchDialog
import theinvisiblehand.dispatch.LootDispatchManager
import theinvisiblehand.text.Text

/**
 * Opens the loot dispatch dialog. Abilities are saved with the player fleet: never rename or move this class.
 */
class LootDispatchAbilityPlugin : BaseDurationAbility() {

    override fun isUsable(): Boolean {
        val fleet = entity as? CampaignFleetAPI ?: return false
        if (!fleet.isPlayerFleet) return false
        return super.isUsable() && LootDispatchManager.get().activeCount() < ModSettings.current.dispatch.maxActive
    }

    /** The cooldown runs from the last booked dispatch, not from opening the dialog. */
    override fun getCooldownFraction(): Float {
        val days = ModSettings.current.dispatch.cooldownDays
        if (days <= 0f) return 1f
        return (LootDispatchManager.get().daysSinceLastBooking() / days).coerceIn(0f, 1f)
    }

    override fun activateImpl() {
        val fleet = entity as? CampaignFleetAPI ?: return
        if (fleet.isInHyperspace) {
            Global.getSector().campaignUI.showMessageDialog(Text.get("dispatch.ability.hyperspace"))
            return
        }
        Global.getSector().addTransientScript(OpenDialog(LootDispatchDialog(), fleet))
    }

    override fun applyEffect(amount: Float, level: Float) = Unit

    override fun deactivateImpl() = Unit

    override fun cleanupImpl() = Unit

    override fun createTooltip(tooltip: TooltipMakerAPI, expanded: Boolean) {
        super.createTooltip(tooltip, expanded)
        val settings = ModSettings.current.dispatch
        tooltip.addPara(Text.get("dispatch.ability.description"), 10f)
        Text.para(tooltip, 3f, "dispatch.ability.active", LootDispatchManager.get().activeCount(), settings.maxActive)
        if (getCooldownFraction() < 1f) {
            val left = settings.cooldownDays - LootDispatchManager.get().daysSinceLastBooking()
            Text.para(tooltip, 3f, "dispatch.ability.cooldown", Text.days(left.coerceAtLeast(0f)))
        }
        val fleet = entity as? CampaignFleetAPI
        if (fleet?.isInHyperspace == true) tooltip.addPara(Text.get("dispatch.ability.notInHyperspace"), Misc.getNegativeHighlightColor(), 3f)
    }

    /** Opens [plugin] once no other dialog is showing, after the campaign UI has finished with the button press. */
    private class OpenDialog(private val plugin: InteractionDialogPlugin, private val target: SectorEntityToken) : EveryFrameScript {
        private var done = false

        override fun advance(amount: Float) {
            if (done) return
            val ui = Global.getSector().campaignUI
            if (ui.currentInteractionDialog != null || ui.isShowingDialog) return
            ui.showInteractionDialog(plugin, target)
            done = true
        }

        override fun isDone(): Boolean = done

        override fun runWhilePaused(): Boolean = true
    }

    companion object {
        const val ABILITY_ID = "tih_loot_dispatch"
    }
}
