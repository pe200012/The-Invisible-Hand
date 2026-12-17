@file:Suppress("ClassName")

package theinvisiblehand.rulecmd

import com.fs.starfarer.api.campaign.CampaignFleetAPI
import com.fs.starfarer.api.campaign.InteractionDialogAPI
import com.fs.starfarer.api.campaign.econ.MarketAPI
import com.fs.starfarer.api.campaign.rules.MemoryAPI
import com.fs.starfarer.api.impl.campaign.rulecmd.BaseCommandPlugin
import com.fs.starfarer.api.util.Misc
import theinvisiblehand.logistics.Logistics
import theinvisiblehand.text.Text
import theinvisiblehand.transfer.StandingDialog
import theinvisiblehand.transfer.StorageWindow
import theinvisiblehand.transfer.TransferDialog

/**
 * From the logistics and trade submenu of [TIH_AutoTrade]:
 * - `TIH_Transfer menu` puts [TransferDialog] in its place. Back returns to that submenu, placing or calling
 *   off a transfer to the task group command menu.
 * - `TIH_Transfer storages` opens the storage overview; its Transfer button goes on to [TransferDialog] with
 *   that storage as the source. A task group on another order only shows the overview.
 * - `TIH_Transfer standing` puts [StandingDialog] in its place; Back returns to that submenu.
 */
class TIH_Transfer : BaseCommandPlugin() {

    override fun execute(
        ruleId: String?,
        dialog: InteractionDialogAPI,
        params: List<Misc.Token>,
        memoryMap: Map<String, MemoryAPI>,
    ): Boolean {
        val fleet = dialog.interactionTarget as? CampaignFleetAPI ?: return false
        return when (params.firstOrNull()?.getString(memoryMap)) {
            "menu" -> {
                openTransfer(dialog, fleet, memoryMap, source = null)
                true
            }
            "storages" -> {
                openStorages(dialog, fleet, memoryMap)
                true
            }
            "standing" -> {
                val menu = dialog.plugin
                val standing = StandingDialog(fleet) {
                    dialog.plugin = menu
                    TIH_AutoTrade.showMenu(dialog, fleet, describe = false)
                }
                dialog.plugin = standing
                standing.init(dialog)
                true
            }
            else -> false
        }
    }

    private fun openTransfer(dialog: InteractionDialogAPI, fleet: CampaignFleetAPI, memoryMap: Map<String, MemoryAPI>, source: MarketAPI?) {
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
            initialSource = source,
        )
        dialog.plugin = transfer
        transfer.init(dialog)
    }

    private fun openStorages(dialog: InteractionDialogAPI, fleet: CampaignFleetAPI, memoryMap: Map<String, MemoryAPI>) {
        val free = Logistics.isFree(fleet)
        val window = StorageWindow(
            onPick = if (free) { market -> openTransfer(dialog, fleet, memoryMap, market) } else null,
            onClose = { TIH_AutoTrade.showMenu(dialog, fleet, describe = false) },
            days = StorageWindow.daysFrom(fleet),
        )
        if (window.isEmpty) {
            dialog.textPanel.addPara(Text.get("xfer.dialog.noSource"), Misc.getGrayColor())
            return
        }
        if (!free) dialog.textPanel.addPara(Text.get("xfer.storages.busy"), Misc.getGrayColor())
        dialog.showCustomDialog(window.width, window.height, window)
    }
}
