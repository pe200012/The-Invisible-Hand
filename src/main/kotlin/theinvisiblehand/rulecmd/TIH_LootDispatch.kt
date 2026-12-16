@file:Suppress("ClassName")

package theinvisiblehand.rulecmd

import com.fs.starfarer.api.campaign.CampaignFleetAPI
import com.fs.starfarer.api.campaign.InteractionDialogAPI
import com.fs.starfarer.api.campaign.rules.MemoryAPI
import com.fs.starfarer.api.impl.campaign.rulecmd.BaseCommandPlugin
import com.fs.starfarer.api.impl.campaign.rulecmd.FireBest
import com.fs.starfarer.api.util.Misc
import theinvisiblehand.dispatch.DispatchOrdersDialog
import theinvisiblehand.dispatch.LootDispatchManager
import theinvisiblehand.text.Text

/**
 * `TIH_LootDispatch orders`, the dispatch option [TIH_CommLink] adds to a special task group's comm link:
 * puts [DispatchOrdersDialog] in place of that menu until the player goes back.
 */
class TIH_LootDispatch : BaseCommandPlugin() {

    override fun execute(
        ruleId: String?,
        dialog: InteractionDialogAPI,
        params: List<Misc.Token>,
        memoryMap: Map<String, MemoryAPI>,
    ): Boolean {
        val fleet = dialog.interactionTarget as? CampaignFleetAPI ?: return false
        if (params.firstOrNull()?.getString(memoryMap) != "orders") return false
        val record = LootDispatchManager.get().carriedBy(fleet)
        if (record == null) {
            dialog.textPanel.addPara(Text.get("dispatch.orders.ended"))
            FireBest.fire(null, dialog, memoryMap, TIH_CommLink.COMM_LINK_TRIGGER)
        } else {
            val menu = dialog.plugin
            val orders = DispatchOrdersDialog(record.id, back = {
                dialog.plugin = menu
                FireBest.fire(null, dialog, memoryMap, TIH_CommLink.COMM_LINK_TRIGGER)
            })
            dialog.plugin = orders
            orders.init(dialog)
        }
        return true
    }
}
