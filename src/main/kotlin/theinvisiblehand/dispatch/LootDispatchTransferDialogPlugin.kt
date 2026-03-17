package theinvisiblehand.dispatch

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.BaseCampaignEntityPickerListener
import com.fs.starfarer.api.campaign.CargoAPI
import com.fs.starfarer.api.campaign.CargoPickerListener
import com.fs.starfarer.api.campaign.CargoStackAPI
import com.fs.starfarer.api.campaign.InteractionDialogAPI
import com.fs.starfarer.api.campaign.InteractionDialogPlugin
import com.fs.starfarer.api.campaign.OptionPanelAPI
import com.fs.starfarer.api.campaign.SectorEntityToken
import com.fs.starfarer.api.campaign.StarSystemAPI
import com.fs.starfarer.api.campaign.TextPanelAPI
import com.fs.starfarer.api.campaign.rules.MemoryAPI
import com.fs.starfarer.api.combat.EngagementResultAPI
import com.fs.starfarer.api.ui.TooltipMakerAPI
import com.fs.starfarer.api.util.Misc

class LootDispatchTransferDialogPlugin(
    private val dispatchId: String
) : InteractionDialogPlugin {
    private lateinit var dialog: InteractionDialogAPI
    private lateinit var textPanel: TextPanelAPI
    private lateinit var optionPanel: OptionPanelAPI

    private val menuState = LootDispatchMenuState()

    private enum class DialogOption {
        TARGET_MARKET,
        BEST_ROUTE,
        COMMODITY,
        DISPATCH,
        DISMISS
    }

    override fun init(dialog: InteractionDialogAPI) {
        this.dialog = dialog
        this.textPanel = dialog.textPanel
        this.optionPanel = dialog.optionPanel

        textPanel.addPara("A loot dispatch flotilla hails your fleet and requests transfer orders.")
        showMenuOptions()
    }

    private fun showMenuOptions() {
        optionPanel.clearOptions()
        optionPanel.addOption(LootDispatchDialogMenuOptions.labels()[0], DialogOption.TARGET_MARKET)
        optionPanel.addOption(LootDispatchDialogMenuOptions.labels()[1], DialogOption.BEST_ROUTE)
        optionPanel.addOption(LootDispatchDialogMenuOptions.labels()[2], DialogOption.COMMODITY)
        optionPanel.addOption(LootDispatchDialogMenuOptions.labels()[3], DialogOption.DISPATCH)
        optionPanel.addOption(LootDispatchDialogMenuOptions.labels()[4], DialogOption.DISMISS)
    }

    private fun showEstimatedProfit(choice: LootDispatchManager.MarketChoice) {
        val estimatedProfitText = LootDispatchTargetSelectionFormatter.estimatedProfitText(choice) ?: return
        val profitColor = if (choice.estimatedProfit >= 0f) {
            Misc.getPositiveHighlightColor()
        } else {
            Misc.getNegativeHighlightColor()
        }
        textPanel.addPara(
            "Estimated profit: %s",
            profitColor,
            estimatedProfitText
        )
    }

    private fun showSelectedTargetEstimatedProfit(choiceOverride: LootDispatchManager.MarketChoice? = null) {
        when (val plan = menuState.planTargetProfitFeedback()) {
            LootDispatchTargetProfitFeedbackPlan.Hidden -> return
            is LootDispatchTargetProfitFeedbackPlan.Ready -> {
                val choice = choiceOverride?.takeIf { it.marketId == plan.targetMarketId }
                    ?: LootDispatchManager.findMarketChoiceForDispatchTarget(
                        dispatchId = dispatchId,
                        marketId = plan.targetMarketId,
                        useSourceFleetCargo = plan.useSourceFleetCargo,
                        selectionSpec = plan.selectionSpec
                    )
                    ?: return
                showEstimatedProfit(choice)
            }
        }
    }

    private fun beginDestinationSelection() {
        val choices = LootDispatchManager.listMarketChoicesForDispatch(
            dispatchId,
            12,
            useSourceFleetCargo = menuState.shouldPreviewSourceCargoForMarketChoices(),
            selectionSpec = menuState.selectedCargo
        )
        if (choices.isEmpty()) {
            textPanel.addPara(
                "No valid market targets found.",
                Misc.getNegativeHighlightColor(),
                "No valid market targets found"
            )
            showMenuOptions()
            return
        }

        val entities = ArrayList<SectorEntityToken>()
        val choiceByEntityId = LinkedHashMap<String, LootDispatchManager.MarketChoice>()
        val starSystemsToShow = LinkedHashSet<StarSystemAPI>()

        for (choice in choices) {
            val market = LootDispatchManager.findMarketById(choice.marketId) ?: continue
            val entity = market.primaryEntity ?: continue
            entities += entity
            choiceByEntityId[entity.id] = choice
            entity.starSystem?.let { starSystemsToShow += it }
        }

        if (entities.isEmpty()) {
            textPanel.addPara(
                "No valid market entities found.",
                Misc.getNegativeHighlightColor(),
                "No valid market entities found"
            )
            showMenuOptions()
            return
        }

        dialog.showCampaignEntityPicker(
            "Select destination market",
            "Destination market",
            "Confirm destination",
            Global.getSector().playerFaction,
            entities,
            object : BaseCampaignEntityPickerListener() {
                override fun pickedEntity(entity: SectorEntityToken) {
                    val market = entity.market
                    val marketId = market?.id
                    if (marketId == null) {
                        textPanel.addPara(
                            "Selected destination is invalid.",
                            Misc.getNegativeHighlightColor(),
                            "invalid"
                        )
                        showMenuOptions()
                        return
                    }

                    val choice = choiceByEntityId[entity.id]
                    menuState.setTargetMarket(marketId, market.name)
                    val feedback = LootDispatchTargetSelectionFormatter.forManualSelection(
                        marketName = market.name,
                        choice = choice
                    )
                    textPanel.addPara(
                        feedback.selectionLine,
                        Misc.getHighlightColor(),
                        market.name
                    )
                    showSelectedTargetEstimatedProfit(choice)
                    showMenuOptions()
                }

                override fun cancelledEntityPicking() {
                    showMenuOptions()
                }

                override fun getSelectedTextOverrideFor(entity: SectorEntityToken): String {
                    val choice = choiceByEntityId[entity.id]
                    val marketName = choice?.marketName ?: entity.name
                    val systemName = entity.containingLocation.nameWithTypeShort
                    return "$marketName - $systemName"
                }

                override fun createInfoText(info: TooltipMakerAPI, entity: SectorEntityToken) {
                    val choice = choiceByEntityId[entity.id]
                    val market = entity.market
                    val marketName = choice?.marketName ?: market?.name ?: entity.name
                    val systemName = entity.containingLocation.nameWithTypeShort
                    val pickerInfo = LootDispatchPickerInfoFormatter.build(
                        marketName = marketName,
                        systemName = systemName,
                        choice = choice
                    )

                    info.addPara(pickerInfo.marketName, 0f)
                    info.addPara(pickerInfo.systemName, Misc.getGrayColor(), 3f)
                    pickerInfo.travelTimeDaysText?.let { travelTime ->
                        info.addPara(
                            "Estimated travel time: %s days",
                            6f,
                            Misc.getHighlightColor(),
                            travelTime
                        )
                    }
                }

                override fun canConfirmSelection(entity: SectorEntityToken): Boolean = true
                override fun getFuelColorAlphaMult(): Float = 0.5f
                override fun getFuelRangeMult(): Float = 1f
                override fun getStarSystemsToShow(): Set<StarSystemAPI> = starSystemsToShow
            }
        )
    }

    private fun chooseBestRoute() {
        when (val plan = menuState.planBestRoute()) {
            LootDispatchBestRoutePlan.MissingExplicitCargoSelection,
            LootDispatchBestRoutePlan.EmptyCargoSelection -> {
                textPanel.addPara(
                    "Select at least one commodity before using Best route.",
                    Misc.getNegativeHighlightColor(),
                    "one commodity"
                )
                showMenuOptions()
            }

            is LootDispatchBestRoutePlan.Ready -> {
                val choice = LootDispatchManager.findBestMarketChoiceForDispatch(
                    dispatchId = dispatchId,
                    useSourceFleetCargo = plan.useSourceFleetCargo,
                    selectionSpec = plan.selectionSpec
                )
                if (choice == null) {
                    textPanel.addPara(
                        "No valid market targets found for selected cargo.",
                        Misc.getNegativeHighlightColor(),
                        "No valid market targets found"
                    )
                    showMenuOptions()
                    return
                }

                menuState.setTargetMarket(choice.marketId, choice.marketName)
                val feedback = LootDispatchTargetSelectionFormatter.forBestRouteSelection(
                    marketName = choice.marketName,
                    choice = choice
                )
                textPanel.addPara(
                    feedback.selectionLine,
                    Misc.getHighlightColor(),
                    choice.marketName
                )
                showSelectedTargetEstimatedProfit(choice)
                showMenuOptions()
            }
        }
    }

    private fun openCommodityPicker() {
        val pickerCargo = LootDispatchManager.buildCommodityPickerCargo(
            dispatchId,
            useSourceFleetCargo = menuState.shouldPreviewSourceCargoForMarketChoices()
        )
        if (pickerCargo.isEmpty) {
            textPanel.addPara(
                "No sellable loot is available for dispatch.",
                Misc.getNegativeHighlightColor(),
                "No sellable loot"
            )
            showMenuOptions()
            return
        }

        val sideWidth = 230f
        val screenWidth = Global.getSettings().screenWidth * 0.75f
        val screenHeight = Global.getSettings().screenHeight * 0.8f
        dialog.showCargoPickerDialog(
            "Select cargo for dispatch",
            "Confirm",
            "Cancel",
            false,
            sideWidth,
            screenWidth,
            screenHeight,
            pickerCargo,
            object : CargoPickerListener {
                override fun pickedCargo(cargo: CargoAPI) {
                    val selection = LootDispatchManager.buildCargoSelectionSpec(cargo)
                    menuState.setSelectedCargo(selection)

                    val selectedStacks = cargo.stacksCopy.size
                    val selectedUnits = cargo.stacksCopy.sumOf { it.size.toDouble() }.toInt()
                    if (selection.isEmpty()) {
                        textPanel.addPara(
                            "No cargo selected. Dispatch will be blocked until at least one item is selected.",
                            Misc.getNegativeHighlightColor(),
                            "No cargo selected"
                        )
                    } else {
                        textPanel.addPara(
                            "Selected ${selectedUnits} units across ${selectedStacks} stacks for dispatch.",
                            Misc.getHighlightColor(),
                            selectedUnits.toString(),
                            selectedStacks.toString()
                        )
                        showSelectedTargetEstimatedProfit()
                    }
                    showMenuOptions()
                }

                override fun cancelledCargoSelection() {
                    showMenuOptions()
                }

                override fun recreateTextPanel(
                    panel: TooltipMakerAPI,
                    cargo: CargoAPI,
                    pickedUp: CargoStackAPI?,
                    pickedUpFromSource: Boolean,
                    combined: CargoAPI
                ) {
                    val selectedStacks = combined.stacksCopy.size
                    val selectedUnits = combined.stacksCopy.sumOf { it.size.toDouble() }.toInt()
                    panel.addPara("Select which loot to send with this dispatch.", 0f)
                    panel.addPara(
                        "Selected: %s units across %s stacks",
                        6f,
                        Misc.getHighlightColor(),
                        selectedUnits.toString(),
                        selectedStacks.toString()
                    )
                }
            }
        )
    }

    override fun optionSelected(optionText: String?, optionData: Any?) {
        when (optionData) {
            DialogOption.TARGET_MARKET -> beginDestinationSelection()
            DialogOption.BEST_ROUTE -> chooseBestRoute()
            DialogOption.COMMODITY -> openCommodityPicker()
            DialogOption.DISPATCH -> {
                when (val plan = menuState.planDispatch()) {
                    LootDispatchDispatchPlan.MissingTarget -> {
                        textPanel.addPara(
                            "Select a target market before dispatching.",
                            Misc.getNegativeHighlightColor(),
                            "target market"
                        )
                        showMenuOptions()
                    }

                    LootDispatchDispatchPlan.EmptyCargoSelection -> {
                        textPanel.addPara(
                            "Select at least one commodity before dispatching.",
                            Misc.getNegativeHighlightColor(),
                            "one commodity"
                        )
                        showMenuOptions()
                    }

                    is LootDispatchDispatchPlan.Ready -> {
                        if (plan.needsCargoTransfer) {
                            val transfer = LootDispatchManager.transferSellableLootFromSource(
                                dispatchId,
                                menuState.selectedCargo
                            )
                            if (!transfer.success) {
                                textPanel.addPara(
                                    "Transfer failed: ${transfer.message}",
                                    Misc.getNegativeHighlightColor(),
                                    "failed"
                                )
                                showMenuOptions()
                                return
                            }

                            menuState.markCargoTransferred()
                            textPanel.addPara(
                                "Transferred ${transfer.movedUnits} units across ${transfer.movedStacks} stacks.",
                                Misc.getHighlightColor(),
                                transfer.movedUnits.toString(),
                                transfer.movedStacks.toString()
                            )
                        }

                        val launched = LootDispatchManager.launchDispatchToMarket(dispatchId, plan.targetMarketId)
                        if (!launched) {
                            textPanel.addPara(
                                "Unable to launch dispatch to selected market.",
                                Misc.getNegativeHighlightColor(),
                                "Unable"
                            )
                            showMenuOptions()
                            return
                        }

                        val marketName = menuState.targetMarketName ?: plan.targetMarketId
                        textPanel.addPara("Dispatch fleet set course for $marketName.")
                        dialog.dismiss()
                    }
                }
            }

            DialogOption.DISMISS -> {
                val dismissPlan = menuState.planDismiss()
                if (dismissPlan.shouldMoveFleetAway) {
                    LootDispatchManager.dismissDispatch(
                        dispatchId,
                        dismissPlan.shouldReturnTransferredCargo,
                        "Dispatch dismissed"
                    )
                }
                dialog.dismissAsCancel()
            }
        }
    }

    override fun optionMousedOver(optionText: String?, optionData: Any?) {
        // No hover-specific behavior.
    }

    override fun advance(amount: Float) {
        // No per-frame dialog updates needed.
    }

    override fun backFromEngagement(battleResult: EngagementResultAPI?) {
        // Not used.
    }

    override fun getContext(): Any? = null

    override fun getMemoryMap(): MutableMap<String, MemoryAPI> = mutableMapOf()
}
