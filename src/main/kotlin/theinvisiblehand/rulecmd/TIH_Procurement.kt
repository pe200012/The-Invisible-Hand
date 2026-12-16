@file:Suppress("ClassName")

package theinvisiblehand.rulecmd

import com.fs.starfarer.api.campaign.CampaignFleetAPI
import com.fs.starfarer.api.campaign.InteractionDialogAPI
import com.fs.starfarer.api.campaign.rules.MemoryAPI
import com.fs.starfarer.api.impl.campaign.rulecmd.BaseCommandPlugin
import com.fs.starfarer.api.util.Misc
import theinvisiblehand.procurement.ProcurementDialog

/**
 * `TIH_Procurement menu`, from the logistics and trade submenu of [TIH_AutoTrade]: puts [ProcurementDialog] in
 * its place. Back returns to that submenu, placing or stopping an order to the task group command menu.
 */
class TIH_Procurement : BaseCommandPlugin() {

    override fun execute(
        ruleId: String?,
        dialog: InteractionDialogAPI,
        params: List<Misc.Token>,
        memoryMap: Map<String, MemoryAPI>,
    ): Boolean {
        val fleet = dialog.interactionTarget as? CampaignFleetAPI ?: return false
        val menu = dialog.plugin
        when (params.firstOrNull()?.getString(memoryMap)) {
            "menu" -> {
                val procurement = ProcurementDialog(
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
                dialog.plugin = procurement
                procurement.init(dialog)
            }
            else -> return false
        }
        return true
    }
}
