@file:Suppress("ClassName")

package theinvisiblehand.rulecmd

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.BaseCampaignEntityPickerListener
import com.fs.starfarer.api.campaign.CampaignFleetAPI
import com.fs.starfarer.api.campaign.InteractionDialogAPI
import com.fs.starfarer.api.campaign.SectorEntityToken
import com.fs.starfarer.api.campaign.StarSystemAPI
import com.fs.starfarer.api.campaign.rules.MemoryAPI
import com.fs.starfarer.api.impl.campaign.rulecmd.BaseCommandPlugin
import com.fs.starfarer.api.ui.TooltipMakerAPI
import com.fs.starfarer.api.util.Misc
import theinvisiblehand.autotrade.AutoTradeManager
import theinvisiblehand.autotrade.AutoTradeManager.StartResult
import theinvisiblehand.game.Markets
import theinvisiblehand.text.Text

/**
 * `TIH_AutoTrade start|startAt|stop`, used by the special task group command menu in rules.csv.
 * Found through `ruleCommandPackages` in data/config/settings.json.
 */
class TIH_AutoTrade : BaseCommandPlugin() {

    override fun execute(
        ruleId: String?,
        dialog: InteractionDialogAPI,
        params: List<Misc.Token>,
        memoryMap: Map<String, MemoryAPI>,
    ): Boolean {
        val fleet = dialog.interactionTarget as? CampaignFleetAPI ?: return false
        return when (params.firstOrNull()?.getString(memoryMap)) {
            "start" -> {
                report(dialog, AutoTradeManager.get().start(fleet, stagingMarketId = null), stagingName = null)
                true
            }
            "startAt" -> {
                pickStagingMarket(dialog, fleet)
                true
            }
            "stop" -> {
                AutoTradeManager.get().stop(fleet.id, AutoTradeManager.StopReason.PLAYER)
                dialog.textPanel.addPara(Text.get("command.stopped"))
                true
            }
            else -> false
        }
    }

    private fun report(dialog: InteractionDialogAPI, result: StartResult, stagingName: String?) {
        val text = dialog.textPanel
        when (result) {
            StartResult.STARTED ->
                if (stagingName == null) text.addPara(Text.get("command.started"))
                else Text.para(text, "command.startedAt", stagingName)
            StartResult.ALREADY_TRADING -> text.addPara(Text.get("command.alreadyTrading"))
            StartResult.NOT_A_TASK_GROUP -> text.addPara(Text.get("command.notTaskGroup"), Misc.getNegativeHighlightColor())
        }
    }

    private fun pickStagingMarket(dialog: InteractionDialogAPI, fleet: CampaignFleetAPI) {
        val entities = Markets.tradeable(fleet.faction).mapNotNull { it.primaryEntity }
        if (entities.isEmpty()) {
            dialog.textPanel.addPara(Text.get("command.noMarkets"), Misc.getNegativeHighlightColor())
            return
        }
        val systems: Set<StarSystemAPI> = entities.mapNotNull { it.starSystem }.toSet()
        dialog.showCampaignEntityPicker(
            Text.get("command.pickTitle"),
            Text.get("command.pickSelected"),
            Text.get("command.pickConfirm"),
            fleet.faction,
            entities,
            object : BaseCampaignEntityPickerListener() {
                override fun pickedEntity(entity: SectorEntityToken) {
                    val market = entity.market ?: return
                    report(dialog, AutoTradeManager.get().start(fleet, market.id), market.name)
                }

                override fun cancelledEntityPicking() = Unit

                override fun getSelectedTextOverrideFor(entity: SectorEntityToken): String =
                    "${entity.market?.name ?: entity.name} - ${entity.containingLocation.nameWithTypeShort}"

                override fun createInfoText(info: TooltipMakerAPI, entity: SectorEntityToken) {
                    info.addPara(entity.market?.name ?: entity.name, 0f)
                    info.addPara(entity.containingLocation.nameWithTypeShort, Misc.getGrayColor(), 3f)
                    Text.para(info, 6f, "command.pickDistance", Misc.getRoundedValueMaxOneAfterDecimal(Misc.getDistanceLY(fleet, entity)))
                }

                override fun canConfirmSelection(entity: SectorEntityToken): Boolean = true

                override fun getFuelColorAlphaMult(): Float = 0f

                override fun getFuelRangeMult(): Float = 0f

                override fun getStarSystemsToShow(): Set<StarSystemAPI> = systems
            },
        )
    }
}
