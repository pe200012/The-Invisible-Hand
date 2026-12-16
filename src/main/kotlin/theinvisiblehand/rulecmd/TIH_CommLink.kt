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
import theinvisiblehand.dispatch.LootDispatchManager
import theinvisiblehand.procurement.ProcurementManager
import theinvisiblehand.transfer.TransferManager
import theinvisiblehand.text.Text

/**
 * `TIH_CommLink applies|show`, our rule on a special task group's comm link in rules.csv. `applies` holds
 * while the group carries a loot dispatch or waits with the player's purchases or transferred cargo. `show`
 * draws Nexerelin's comm link menu and adds the options for those.
 */
class TIH_CommLink : BaseCommandPlugin() {

    private class Extra(val label: String, val id: String, val tip: String)

    override fun execute(
        ruleId: String?,
        dialog: InteractionDialogAPI,
        params: List<Misc.Token>,
        memoryMap: Map<String, MemoryAPI>,
    ): Boolean {
        val fleet = dialog.interactionTarget as? CampaignFleetAPI ?: return false
        val extras = extras(fleet)
        return when (params.firstOrNull()?.getString(memoryMap)) {
            "applies" -> extras.isNotEmpty()
            "show" -> {
                showNexCommLink(dialog, memoryMap)
                addBeforeCut(dialog.optionPanel, extras)
                true
            }
            else -> false
        }
    }

    private fun extras(fleet: CampaignFleetAPI): List<Extra> {
        val out = ArrayList<Extra>()
        if (LootDispatchManager.get().carriedBy(fleet) != null) {
            out += Extra(Text.get("dispatch.commLink.option"), OPTION_DISPATCH, Text.get("dispatch.commLink.optionTip"))
        }
        val procurement = ProcurementManager.get()
        if (procurement.orderOf(fleet.id)?.let { procurement.handover(it.id).haul() } != null) {
            out += Extra(Text.get("proc.handover.option.open"), OPTION_HANDOVER, Text.get("proc.handover.option.openTip"))
        }
        val transfers = TransferManager.get()
        if (transfers.orderOf(fleet.id)?.let { transfers.handover(it.id).haul() } != null) {
            out += Extra(Text.get("xfer.handover.option.open"), OPTION_HANDOVER, Text.get("proc.handover.option.openTip"))
        }
        return out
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

    /**
     * Adds [extras] before "Cut the comm link", which Nexerelin adds last, or last when the menu ends with
     * something else. Saved options are put back as they were saved, since the panel may hand out a new
     * copy of each option every time it is asked for them.
     */
    private fun addBeforeCut(options: OptionPanelAPI, extras: List<Extra>) {
        fun addAll() = extras.forEach { options.addOption(it.label, it.id, it.tip) }
        val before = options.savedOptionList.toList()
        if (before.isEmpty() || !options.hasOption(CUT_COMM_LINK)) return addAll()
        options.restoreSavedOptions(before.dropLast(1))
        if (options.hasOption(CUT_COMM_LINK)) {
            options.restoreSavedOptions(before)
            return addAll()
        }
        addAll()
        options.restoreSavedOptions(options.savedOptionList.toList() + before.last())
    }

    companion object {
        const val COMM_LINK_TRIGGER = "OpenCommLink"
        private const val CUT_COMM_LINK = "cutCommLink"

        /** Match `$option` in rules.csv. */
        private const val OPTION_DISPATCH = "tih_dispatch_orders"
        private const val OPTION_HANDOVER = "tih_handover"

        /** Set while Nexerelin's comm link rule runs; rules.csv holds our rule back while it is. */
        private const val MEM_INNER = "\$tih_commLinkInner"
    }
}
