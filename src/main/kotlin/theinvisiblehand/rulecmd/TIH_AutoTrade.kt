@file:Suppress("ClassName")

package theinvisiblehand.rulecmd

import com.fs.starfarer.api.campaign.BaseCampaignEntityPickerListener
import com.fs.starfarer.api.campaign.CampaignFleetAPI
import com.fs.starfarer.api.campaign.InteractionDialogAPI
import com.fs.starfarer.api.campaign.SectorEntityToken
import com.fs.starfarer.api.campaign.StarSystemAPI
import com.fs.starfarer.api.campaign.econ.MarketAPI
import com.fs.starfarer.api.campaign.rules.MemoryAPI
import com.fs.starfarer.api.impl.campaign.rulecmd.BaseCommandPlugin
import com.fs.starfarer.api.impl.campaign.rulecmd.FireAll
import com.fs.starfarer.api.ui.TooltipMakerAPI
import com.fs.starfarer.api.util.Misc
import org.lwjgl.input.Keyboard
import theinvisiblehand.autotrade.AutoTradeManager
import theinvisiblehand.autotrade.AutoTradeManager.StartResult
import theinvisiblehand.config.ModSettings
import theinvisiblehand.dispatch.DispatchPricing
import theinvisiblehand.dispatch.LootDispatchManager
import theinvisiblehand.game.Markets
import theinvisiblehand.logistics.Hauls
import theinvisiblehand.logistics.Logistics
import theinvisiblehand.procurement.ProcurementManager
import theinvisiblehand.text.Text
import theinvisiblehand.transfer.TransferManager
import theinvisiblehand.ui.UiSounds

/**
 * `TIH_AutoTrade menu|start|startAt|stop|idle|setIdle|clearIdle|back`, used by the special task group
 * command menu in rules.csv. `menu` shows the logistics and trade submenu, `idle` the idle location's
 * submenu and `back` returns from it; the other commands are their options. The submenu's procurement and
 * transfer options go to [TIH_Procurement] and [TIH_Transfer].
 * Found through `ruleCommandPackages` in data/config/settings.json.
 */
class TIH_AutoTrade : BaseCommandPlugin() {

    private enum class Pick { START, IDLE }

    override fun execute(
        ruleId: String?,
        dialog: InteractionDialogAPI,
        params: List<Misc.Token>,
        memoryMap: Map<String, MemoryAPI>,
    ): Boolean {
        val fleet = dialog.interactionTarget as? CampaignFleetAPI ?: return false
        val manager = AutoTradeManager.get()
        return when (params.firstOrNull()?.getString(memoryMap)) {
            "menu" -> {
                showMenu(dialog, fleet, describe = true)
                true
            }
            "start" -> {
                report(dialog, manager.start(fleet, stagingMarketId = null), stagingName = null)
                showCommands(dialog, memoryMap)
                true
            }
            "startAt" -> {
                pickMarket(dialog, fleet, Pick.START, memoryMap)
                true
            }
            "stop" -> {
                manager.stop(fleet.id, AutoTradeManager.StopReason.PLAYER)
                val idle = manager.idleMarket(fleet)
                if (idle != null) Text.para(dialog.textPanel, "command.stoppedAt", idle.name) else dialog.textPanel.addPara(Text.get("command.stopped"))
                showCommands(dialog, memoryMap)
                true
            }
            "idle" -> {
                showIdleMenu(dialog)
                true
            }
            "back" -> {
                showMenu(dialog, fleet, describe = false)
                true
            }
            "setIdle" -> {
                pickMarket(dialog, fleet, Pick.IDLE, memoryMap)
                true
            }
            "clearIdle" -> {
                manager.setIdleMarket(fleet, null)
                dialog.textPanel.addPara(Text.get("command.idleCleared"))
                showMenu(dialog, fleet, describe = false)
                true
            }
            else -> false
        }
    }

    /** Another idle location, or none. */
    private fun showIdleMenu(dialog: InteractionDialogAPI) {
        val options = dialog.optionPanel
        options.clearOptions()
        options.addOption(Text.get("command.option.changeIdle"), OPTION_SET_IDLE, Text.get("command.option.setIdleTip"))
        options.addOption(Text.get("command.option.clearIdle"), OPTION_CLEAR_IDLE, Text.get("command.option.clearIdleTip"))
        options.addOption(Text.get("command.option.back"), OPTION_BACK)
        options.setShortcut(OPTION_BACK, Keyboard.KEY_ESCAPE, false, false, false, true)
    }

    private fun report(dialog: InteractionDialogAPI, result: StartResult, stagingName: String?) {
        val text = dialog.textPanel
        when (result) {
            StartResult.STARTED ->
                if (stagingName == null) text.addPara(Text.get("command.started"))
                else Text.para(text, "command.startedAt", stagingName)
            StartResult.ALREADY_TRADING -> text.addPara(Text.get("command.alreadyTrading"))
            StartResult.NOT_A_TASK_GROUP -> text.addPara(Text.get("command.notTaskGroup"), Misc.getNegativeHighlightColor())
            StartResult.BUYING -> text.addPara(Text.get("command.option.startBuying"), Misc.getNegativeHighlightColor())
            StartResult.DISPATCHING -> text.addPara(Text.get("command.option.startDispatching"), Misc.getNegativeHighlightColor())
        }
    }

    private fun pickMarket(dialog: InteractionDialogAPI, fleet: CampaignFleetAPI, pick: Pick, memoryMap: Map<String, MemoryAPI>) {
        val entities = Markets.tradeable(fleet.faction).mapNotNull { it.primaryEntity }
        if (entities.isEmpty()) {
            dialog.textPanel.addPara(Text.get("command.noMarkets"), Misc.getNegativeHighlightColor())
            return
        }
        val systems: Set<StarSystemAPI> = entities.mapNotNull { it.starSystem }.toSet()
        val idle = pick == Pick.IDLE
        dialog.showCampaignEntityPicker(
            Text.get(if (idle) "command.pickIdleTitle" else "command.pickTitle"),
            Text.get(if (idle) "command.pickIdleSelected" else "command.pickSelected"),
            Text.get("command.pickConfirm"),
            fleet.faction,
            entities,
            object : BaseCampaignEntityPickerListener() {
                override fun pickedEntity(entity: SectorEntityToken) {
                    UiSounds.confirm()
                    val market = entity.market ?: return showMenu(dialog, fleet, describe = false)
                    if (idle) {
                        AutoTradeManager.get().setIdleMarket(fleet, market)
                        Text.para(dialog.textPanel, "command.idleSet", market.name)
                        showMenu(dialog, fleet, describe = false)
                    } else {
                        report(dialog, AutoTradeManager.get().start(fleet, market.id), market.name)
                        showCommands(dialog, memoryMap)
                    }
                }

                override fun cancelledEntityPicking() = showMenu(dialog, fleet, describe = false)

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

    companion object {
        /** Option ids; rules.csv routes each to one of the commands above, or to TIH_Procurement and TIH_Transfer. */
        private const val OPTION_START = "tih_autoTrade_start"
        private const val OPTION_START_AT = "tih_autoTrade_startAt"
        private const val OPTION_STOP = "tih_autoTrade_stop"
        private const val OPTION_IDLE = "tih_autoTrade_idle"
        private const val OPTION_SET_IDLE = "tih_autoTrade_setIdle"
        private const val OPTION_CLEAR_IDLE = "tih_autoTrade_clearIdle"
        private const val OPTION_BACK = "tih_autoTrade_back"
        private const val OPTION_PROCURE = "tih_procure_menu"
        private const val OPTION_TRANSFER = "tih_transfer_menu"
        private const val OPTION_STORAGES = "tih_storages_menu"
        private const val OPTION_STANDING = "tih_standing_menu"
        private const val OPTION_HANDOVER_TO_GROUP = "tih_handover_to_group"

        /** Nexerelin's "Give orders" option and the trigger that fills its menu. */
        private const val NEX_COMMAND_MENU = "nex_commandSF_main"
        private const val NEX_COMMAND_OPTIONS = "Nex_CommandSFOptions"

        /**
         * Start or stop auto-trading, the idle location, procurement and transfers. [describe] first says where the task
         * group waits while idle.
         */
        fun showMenu(dialog: InteractionDialogAPI, fleet: CampaignFleetAPI, describe: Boolean) {
            val manager = AutoTradeManager.get()
            val idle = manager.idleMarket(fleet)
            if (describe) describeIdle(dialog, idle)
            val options = dialog.optionPanel
            options.clearOptions()
            // Every option keeps its place, so number keys stay the same; what cannot be used is greyed out.
            if (manager.isTrading(fleet.id)) {
                options.addOption(Text.get("command.option.stop"), OPTION_STOP, Text.get("command.option.stopTip"))
                options.addOption(Text.get("command.option.startAt"), OPTION_START_AT, Text.get("command.option.startAtTrading"))
                options.setEnabled(OPTION_START_AT, false)
            } else if (Logistics.isDispatched(fleet.id)) {
                val tip = Text.get("command.option.startDispatching")
                options.addOption(Text.get("command.option.start"), OPTION_START, tip)
                options.addOption(Text.get("command.option.startAt"), OPTION_START_AT, tip)
                options.setEnabled(OPTION_START, false)
                options.setEnabled(OPTION_START_AT, false)
            } else if (Logistics.holds(fleet.id) || Logistics.waitsFor(fleet.id)) {
                val tip = Text.get("command.option.startBuying")
                options.addOption(Text.get("command.option.start"), OPTION_START, tip)
                options.addOption(Text.get("command.option.startAt"), OPTION_START_AT, tip)
                options.setEnabled(OPTION_START, false)
                options.setEnabled(OPTION_START_AT, false)
            } else {
                options.addOption(Text.get("command.option.start"), OPTION_START, Text.get("command.option.startTip"))
                options.addOption(Text.get("command.option.startAt"), OPTION_START_AT, Text.get("command.option.startAtTip"))
            }
            if (idle == null) {
                options.addOption(Text.get("command.option.setIdle"), OPTION_SET_IDLE, Text.get("command.option.setIdleTip"))
            } else {
                options.addOption(Text.format("command.option.idle", idle.name), OPTION_IDLE, Text.get("command.option.idleTip"))
            }
            // An order of another kind blocks these; an order of their own kind opens its view, to watch or call it off.
            val procuring = ProcurementManager.get().orderOf(fleet.id) != null
            val transferring = TransferManager.get().orderOf(fleet.id) != null
            val stocked = DispatchPricing.storageMarkets().any { market ->
                Misc.getStorageCargo(market)?.let { !it.isEmpty || (it.mothballedShips?.numMembers ?: 0) > 0 } == true
            }
            options.addOption(Text.get("command.option.procure"), OPTION_PROCURE, Text.get("command.option.procureTip"))
            if (!procuring && !Logistics.isFree(fleet)) {
                options.setEnabled(OPTION_PROCURE, false)
                options.setTooltip(OPTION_PROCURE, Text.get("proc.dialog.busy"))
            }
            options.addOption(Text.get("command.option.transfer"), OPTION_TRANSFER, Text.get("command.option.transferTip"))
            if (!transferring && !Logistics.isFree(fleet)) {
                options.setEnabled(OPTION_TRANSFER, false)
                options.setTooltip(OPTION_TRANSFER, Text.get("xfer.dialog.busy"))
            } else if (!transferring && !stocked) {
                options.setEnabled(OPTION_TRANSFER, false)
                options.setTooltip(OPTION_TRANSFER, Text.get("xfer.dialog.noSource"))
            }
            options.addOption(Text.get("command.option.standing"), OPTION_STANDING, Text.get("command.option.standingTip"))
            options.addOption(Text.get("command.option.storages"), OPTION_STORAGES, Text.get("command.option.storagesTip"))
            if (!stocked) {
                options.setEnabled(OPTION_STORAGES, false)
                options.setTooltip(OPTION_STORAGES, Text.get("xfer.dialog.noSource"))
            }
            options.addOption(Text.get("command.option.handoverToGroup"), OPTION_HANDOVER_TO_GROUP, Text.get("command.option.handoverToGroupTip"))
            val handoverBlock = when {
                !Hauls.nextToPlayer(fleet) -> "command.option.handoverTooFar"
                LootDispatchManager.get().activeCount() >= ModSettings.current.dispatch.maxActive -> "command.option.handoverMaxActive"
                Logistics.sellingTradeCargo(fleet) -> "dispatch.dialog.carrierCarryingTrade"
                manager.isTrading(fleet.id) && !ModSettings.current.dispatch.useTradingTaskGroups -> "command.option.handoverTradingDisabled"
                !Logistics.canAcceptDispatch(fleet) -> "command.option.handoverBusy"
                else -> null
            }
            if (handoverBlock != null) {
                options.setEnabled(OPTION_HANDOVER_TO_GROUP, false)
                options.setTooltip(OPTION_HANDOVER_TO_GROUP, Text.get(handoverBlock))
            }
            options.addOption(Text.get("command.option.back"), NEX_COMMAND_MENU)
            options.setShortcut(NEX_COMMAND_MENU, Keyboard.KEY_ESCAPE, false, false, false, true)
        }

        /** Nexerelin's task group command menu, which the submenu came from. */
        fun showCommands(dialog: InteractionDialogAPI, memoryMap: Map<String, MemoryAPI>) {
            FireAll.fire(null, dialog, memoryMap, NEX_COMMAND_OPTIONS)
        }

        private fun describeIdle(dialog: InteractionDialogAPI, idle: MarketAPI?) {
            val text = dialog.textPanel
            val settings = ModSettings.current.idle
            when {
                idle != null -> Text.para(text, "command.idleAt", idle.name)
                settings.relocationEnabled -> Text.para(text, "command.idleNoneRelocates", Math.round(settings.relocateAfterDays))
                else -> text.addPara(Text.get("command.idleNone"))
            }
        }
    }
}
