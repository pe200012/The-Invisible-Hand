package theinvisiblehand.abilities

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.CampaignFleetAPI
import com.fs.starfarer.api.impl.campaign.abilities.BaseDurationAbility
import com.fs.starfarer.api.loading.CampaignPingSpec
import com.fs.starfarer.api.ui.TooltipMakerAPI
import com.fs.starfarer.api.util.Misc
import theinvisiblehand.dispatch.LootDispatchManager
import java.awt.Color

class LootDispatchAbilityPlugin : BaseDurationAbility() {
    companion object {
        const val ABILITY_ID = "tih_loot_dispatch"
    }

    override fun isUsable(): Boolean {
        val fleet = entity as? CampaignFleetAPI ?: return false
        if (fleet !== Global.getSector().playerFleet) {
            return false
        }
        return super.isUsable()
    }

    override fun activateImpl() {
        val fleet = entity as? CampaignFleetAPI ?: return
        val result = LootDispatchManager.requestDispatchFromPlayer(fleet)
        val ui = Global.getSector().campaignUI

        if (result.success) {
            Global.getSoundPlayer().playUISound("ui_remote_survey_on", 1f, 1f)

            val ping = CampaignPingSpec()
            ping.id = "tih_loot_dispatch_ping"
            ping.color = Color(100, 220, 255, 255)
            ping.minRange = 300f
            ping.range = 2400f
            ping.duration = 1.2f
            ping.delay = 0f
            ping.width = 0.35f
            ping.alphaMult = 1f
            ping.inFraction = 0.15f
            ping.num = 1
            Global.getSector().addPing(fleet, ping)

            ui.addMessage(result.message, Misc.getHighlightColor())
        } else {
            ui.addMessage("Loot dispatch failed: ${result.message}", Misc.getNegativeHighlightColor())
        }
    }

    override fun applyEffect(amount: Float, level: Float) {
        // Instant command ability; no persistent effect.
    }

    override fun deactivateImpl() {
        // No-op for instant dispatch.
    }

    override fun cleanupImpl() {
        // No-op for instant dispatch.
    }

    override fun createTooltip(tooltip: TooltipMakerAPI, expanded: Boolean) {
        super.createTooltip(tooltip, expanded)

        val active = LootDispatchManager.activeDispatchCount()
        tooltip.addPara(
            "Dispatches a temporary fleet to sell loot and return to your fleet.",
            10f
        )
        tooltip.addPara(
            "Active dispatch fleets: %s",
            3f,
            Misc.getHighlightColor(),
            active.toString()
        )
    }
}
