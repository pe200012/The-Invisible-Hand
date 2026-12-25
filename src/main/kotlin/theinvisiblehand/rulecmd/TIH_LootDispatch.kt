@file:Suppress("ClassName")

package theinvisiblehand.rulecmd

import com.fs.starfarer.api.campaign.CampaignFleetAPI
import com.fs.starfarer.api.campaign.InteractionDialogAPI
import com.fs.starfarer.api.campaign.rules.MemoryAPI
import com.fs.starfarer.api.impl.campaign.rulecmd.BaseCommandPlugin
import com.fs.starfarer.api.impl.campaign.rulecmd.FireBest
import com.fs.starfarer.api.util.Misc
import theinvisiblehand.dispatch.DispatchOrdersDialog
import theinvisiblehand.dispatch.LootDispatchDialog
import theinvisiblehand.dispatch.LootDispatchManager
import theinvisiblehand.text.Text

/**
 * `TIH_LootDispatch orders|direct`:
 * - `orders` opens [DispatchOrdersDialog] from a task group's comm link while carrying a dispatch.
 * - `direct` opens [LootDispatchDialog] for a face-to-face handover straight into the task group's holds.
 */
class TIH_LootDispatch : BaseCommandPlugin() {

    override fun execute(
        ruleId: String?,
        dialog: InteractionDialogAPI,
        params: List<Misc.Token>,
        memoryMap: Map<String, MemoryAPI>,
    ): Boolean {
        val fleet = dialog.interactionTarget as? CampaignFleetAPI ?: return false
        return when (params.firstOrNull()?.getString(memoryMap)) {
            "orders" -> {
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
                true
            }
            "direct" -> {
                val menu = dialog.plugin
                val direct = LootDispatchDialog(
                    directFleet = fleet,
                    back = {
                        dialog.plugin = menu
                        TIH_AutoTrade.showMenu(dialog, fleet, describe = false)
                    },
                )
                dialog.plugin = direct
                direct.init(dialog)
                true
            }
            else -> false
        }
    }
}
