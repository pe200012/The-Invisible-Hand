@file:Suppress("ClassName")

package theinvisiblehand.rulecmd

import com.fs.starfarer.api.campaign.CampaignFleetAPI
import com.fs.starfarer.api.campaign.InteractionDialogAPI
import com.fs.starfarer.api.campaign.rules.MemoryAPI
import com.fs.starfarer.api.impl.campaign.rulecmd.BaseCommandPlugin
import com.fs.starfarer.api.impl.campaign.rulecmd.FireAll
import com.fs.starfarer.api.impl.campaign.rulecmd.ShowDefaultVisual
import com.fs.starfarer.api.util.Misc
import theinvisiblehand.dispatch.DispatchOrdersDialog
import theinvisiblehand.dispatch.LootDispatchManager
import theinvisiblehand.text.Text

/**
 * `TIH_LootDispatch carrying|orders`, used by the special task group command menu in rules.csv. `carrying`
 * holds while the task group works on a loot dispatch. `orders` puts [DispatchOrdersDialog] in place of the
 * menu until the player goes back.
 */
class TIH_LootDispatch : BaseCommandPlugin() {

    override fun execute(
        ruleId: String?,
        dialog: InteractionDialogAPI,
        params: List<Misc.Token>,
        memoryMap: Map<String, MemoryAPI>,
    ): Boolean {
        val fleet = dialog.interactionTarget as? CampaignFleetAPI ?: return false
        val record = LootDispatchManager.get().carriedBy(fleet)
        return when (params.firstOrNull()?.getString(memoryMap)) {
            "carrying" -> record != null
            "orders" -> {
                if (record == null) {
                    dialog.textPanel.addPara(Text.get("dispatch.orders.ended"))
                    showMenu(dialog, memoryMap)
                } else {
                    val menu = dialog.plugin
                    val orders = DispatchOrdersDialog(record.id, back = {
                        dialog.plugin = menu
                        showMenu(dialog, memoryMap)
                    })
                    dialog.plugin = orders
                    orders.init(dialog)
                }
                true
            }
            else -> false
        }
    }

    /** What Nexerelin's "Give orders" option shows. */
    private fun showMenu(dialog: InteractionDialogAPI, memoryMap: Map<String, MemoryAPI>) {
        ShowDefaultVisual().execute(null, dialog, emptyList(), memoryMap)
        FireAll.fire(null, dialog, memoryMap, MENU_TRIGGER)
    }

    private companion object {
        const val MENU_TRIGGER = "Nex_CommandSFOptions"
    }
}
