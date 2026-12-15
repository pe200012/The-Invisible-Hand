@file:Suppress("ClassName")

package theinvisiblehand.rulecmd

import com.fs.starfarer.api.campaign.CampaignFleetAPI
import com.fs.starfarer.api.campaign.InteractionDialogAPI
import com.fs.starfarer.api.campaign.OptionPanelAPI
import com.fs.starfarer.api.campaign.rules.MemKeys
import com.fs.starfarer.api.campaign.rules.MemoryAPI
import com.fs.starfarer.api.impl.campaign.rulecmd.BaseCommandPlugin
import com.fs.starfarer.api.impl.campaign.rulecmd.FireBest
import com.fs.starfarer.api.util.Misc
import theinvisiblehand.dispatch.DispatchOrdersDialog
import theinvisiblehand.dispatch.LootDispatchManager
import theinvisiblehand.text.Text

/**
 * `TIH_LootDispatch carrying|commLink|orders`, used by the special task group comm link in rules.csv.
 * `carrying` holds while the task group works on a loot dispatch. `commLink` shows Nexerelin's comm link
 * menu with the dispatch's orders added. `orders` puts [DispatchOrdersDialog] in place of that menu until
 * the player goes back.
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
            "commLink" -> {
                showNexCommLink(dialog, memoryMap)
                addOrdersOption(dialog.optionPanel)
                true
            }
            "orders" -> {
                if (record == null) {
                    dialog.textPanel.addPara(Text.get("dispatch.orders.ended"))
                    FireBest.fire(null, dialog, memoryMap, COMM_LINK_TRIGGER)
                } else {
                    val menu = dialog.plugin
                    val orders = DispatchOrdersDialog(record.id, back = {
                        dialog.plugin = menu
                        FireBest.fire(null, dialog, memoryMap, COMM_LINK_TRIGGER)
                    })
                    dialog.plugin = orders
                    orders.init(dialog)
                }
                true
            }
            else -> false
        }
    }

    /** Fires the comm link again with our rule held back, so Nexerelin's own rule draws its menu. */
    private fun showNexCommLink(dialog: InteractionDialogAPI, memoryMap: Map<String, MemoryAPI>) {
        val local = memoryMap.getValue(MemKeys.LOCAL)
        local.set(MEM_INNER, true)
        try {
            FireBest.fire(null, dialog, memoryMap, COMM_LINK_TRIGGER)
        } finally {
            local.unset(MEM_INNER)
        }
    }

    /** Adds the orders option before "Cut the comm link", or last when that option cannot be found. */
    private fun addOrdersOption(options: OptionPanelAPI) {
        val label = Text.get("dispatch.commLink.option")
        val tip = Text.get("dispatch.commLink.optionTip")
        if (!options.hasOption(CUT_COMM_LINK)) return options.addOption(label, OPTION_ORDERS, tip)
        val before = options.savedOptionList.toList()
        options.removeOption(CUT_COMM_LINK)
        val remaining = options.savedOptionList.toSet()
        val cut = before.filterNot { it in remaining }
        options.addOption(label, OPTION_ORDERS, tip)
        if (cut.size == 1) {
            options.restoreSavedOptions(options.savedOptionList + cut)
        } else {
            options.restoreSavedOptions(before)
            options.addOption(label, OPTION_ORDERS, tip)
        }
    }

    private companion object {
        const val COMM_LINK_TRIGGER = "OpenCommLink"
        const val CUT_COMM_LINK = "cutCommLink"

        /** Matches `$option` in rules.csv. */
        const val OPTION_ORDERS = "tih_dispatch_orders"

        /** Set while Nexerelin's comm link rule runs; rules.csv holds our rule back while it is. */
        const val MEM_INNER = "\$tih_commLinkInner"
    }
}
