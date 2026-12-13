package theinvisiblehand.abilities

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.CampaignFleetAPI
import com.fs.starfarer.api.impl.campaign.abilities.BaseDurationAbility
import com.fs.starfarer.api.loading.CampaignPingSpec
import com.fs.starfarer.api.ui.TooltipMakerAPI
import com.fs.starfarer.api.util.Misc
import theinvisiblehand.config.ModSettings
import theinvisiblehand.dispatch.LootDispatchManager
import theinvisiblehand.text.Text
import java.awt.Color

/**
 * Calls a loot dispatch fleet. Abilities are saved with the player fleet: never rename or move this class.
 */
class LootDispatchAbilityPlugin : BaseDurationAbility() {

    override fun isUsable(): Boolean {
        val fleet = entity as? CampaignFleetAPI ?: return false
        if (!fleet.isPlayerFleet) return false
        return super.isUsable() && LootDispatchManager.get().activeCount() < ModSettings.current.dispatch.maxActive
    }

    override fun activateImpl() {
        val fleet = entity as? CampaignFleetAPI ?: return
        val ui = Global.getSector().campaignUI
        when (LootDispatchManager.get().request()) {
            LootDispatchManager.RequestResult.REQUESTED -> {
                Global.getSoundPlayer().playUISound("ui_remote_survey_on", 1f, 1f)
                Global.getSector().addPing(fleet, ping())
                ui.addMessage(Text.get("dispatch.ability.requested"), Misc.getHighlightColor())
            }
            LootDispatchManager.RequestResult.LIMIT_REACHED ->
                ui.addMessage(Text.get("dispatch.ability.limit"), Misc.getNegativeHighlightColor())
        }
    }

    override fun applyEffect(amount: Float, level: Float) = Unit

    override fun deactivateImpl() = Unit

    override fun cleanupImpl() = Unit

    override fun createTooltip(tooltip: TooltipMakerAPI, expanded: Boolean) {
        super.createTooltip(tooltip, expanded)
        tooltip.addPara(Text.get("dispatch.ability.description"), 10f)
        Text.para(
            tooltip, 3f, "dispatch.ability.active",
            LootDispatchManager.get().activeCount(), ModSettings.current.dispatch.maxActive,
        )
    }

    private fun ping() = CampaignPingSpec().apply {
        id = "tih_loot_dispatch_ping"
        color = Color(100, 220, 255, 255)
        minRange = 300f
        range = 2400f
        duration = 1.2f
        delay = 0f
        width = 0.35f
        alphaMult = 1f
        inFraction = 0.15f
        num = 1
    }

    companion object {
        const val ABILITY_ID = "tih_loot_dispatch"
    }
}
