@file:Suppress("ClassName")

package theinvisiblehand.rulecmd

import com.fs.starfarer.api.campaign.CampaignFleetAPI
import com.fs.starfarer.api.campaign.InteractionDialogAPI
import com.fs.starfarer.api.campaign.rules.MemoryAPI
import com.fs.starfarer.api.impl.campaign.rulecmd.BaseCommandPlugin
import com.fs.starfarer.api.impl.campaign.rulecmd.FireBest
import com.fs.starfarer.api.util.Misc
import theinvisiblehand.logistics.HandoverDialog
import theinvisiblehand.procurement.ProcurementManager
import theinvisiblehand.transfer.TransferManager
import theinvisiblehand.text.Text

/**
 * `TIH_Handover`, from the comm link option [TIH_CommLink] adds while a task group waits with the player's
 * purchases or transferred cargo: puts [HandoverDialog] in place of the comm link, and Back returns to it.
 */
class TIH_Handover : BaseCommandPlugin() {

    override fun execute(
        ruleId: String?,
        dialog: InteractionDialogAPI,
        params: List<Misc.Token>,
        memoryMap: Map<String, MemoryAPI>,
    ): Boolean {
        val fleet = dialog.interactionTarget as? CampaignFleetAPI ?: return false
        val menu = dialog.plugin
        val backToCommLink: () -> Unit = {
            dialog.plugin = menu
            FireBest.fire(null, dialog, memoryMap, TIH_CommLink.COMM_LINK_TRIGGER)
        }
        val handover = ProcurementManager.get().orderOf(fleet.id)?.let { ProcurementManager.get().handover(it.id) }
            ?: TransferManager.get().orderOf(fleet.id)?.let { TransferManager.get().handover(it.id) }
        if (handover == null) {
            dialog.textPanel.addPara(Text.get("proc.handover.done"))
            backToCommLink()
            return true
        }
        val plugin = HandoverDialog(handover, back = backToCommLink)
        dialog.plugin = plugin
        plugin.init(dialog)
        return true
    }
}
