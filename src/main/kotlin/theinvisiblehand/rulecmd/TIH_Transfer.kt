@file:Suppress("ClassName")

package theinvisiblehand.rulecmd

import com.fs.starfarer.api.campaign.CampaignFleetAPI
import com.fs.starfarer.api.campaign.InteractionDialogAPI
import com.fs.starfarer.api.campaign.rules.MemoryAPI
import com.fs.starfarer.api.impl.campaign.rulecmd.BaseCommandPlugin
import com.fs.starfarer.api.util.Misc
import theinvisiblehand.transfer.TransferDialog

/**
 * `TIH_Transfer menu`, from the logistics and trade submenu of [TIH_AutoTrade]: puts [TransferDialog] in its
 * place. Back returns to that submenu, placing or calling off a transfer to the task group command menu.
 */
class TIH_Transfer : BaseCommandPlugin() {

    override fun execute(
        ruleId: String?,
        dialog: InteractionDialogAPI,
        params: List<Misc.Token>,
        memoryMap: Map<String, MemoryAPI>,
    ): Boolean {
        val fleet = dialog.interactionTarget as? CampaignFleetAPI ?: return false
        if (params.firstOrNull()?.getString(memoryMap) != "menu") return false
        val menu = dialog.plugin
        val transfer = TransferDialog(
            fleet,
            back = {
                dialog.plugin = menu
                TIH_AutoTrade.showMenu(dialog, fleet, describe = false)
            },
            done = {
                dialog.plugin = menu
                TIH_AutoTrade.showCommands(dialog, memoryMap)
            },
        )
        dialog.plugin = transfer
        transfer.init(dialog)
        return true
    }
}
