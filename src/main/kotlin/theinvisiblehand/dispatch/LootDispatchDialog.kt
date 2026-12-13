package theinvisiblehand.dispatch

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.BaseCampaignEntityPickerListener
import com.fs.starfarer.api.campaign.CargoAPI
import com.fs.starfarer.api.campaign.CargoPickerListener
import com.fs.starfarer.api.campaign.CargoStackAPI
import com.fs.starfarer.api.campaign.InteractionDialogAPI
import com.fs.starfarer.api.campaign.InteractionDialogPlugin
import com.fs.starfarer.api.campaign.SectorEntityToken
import com.fs.starfarer.api.campaign.StarSystemAPI
import com.fs.starfarer.api.campaign.rules.MemoryAPI
import com.fs.starfarer.api.combat.EngagementResultAPI
import com.fs.starfarer.api.ui.TooltipMakerAPI
import com.fs.starfarer.api.util.Misc
import theinvisiblehand.config.ModSettings
import theinvisiblehand.core.dispatch.BestRouteCheck
import theinvisiblehand.core.dispatch.CargoKey
import theinvisiblehand.core.dispatch.CargoSelection
import theinvisiblehand.core.dispatch.DispatchCheck
import theinvisiblehand.core.dispatch.DispatchMenuState
import theinvisiblehand.core.dispatch.MarketChoice
import theinvisiblehand.core.dispatch.SellableRules
import theinvisiblehand.game.CargoRules
import theinvisiblehand.game.Fleets
import theinvisiblehand.game.Markets
import theinvisiblehand.text.Text

/** The conversation with a dispatch fleet that reached the player: choose cargo and a market, then send it off. */
class LootDispatchDialog(private val recordId: String) : InteractionDialogPlugin {

    private enum class Option { TARGET, BEST_ROUTE, CARGO, DISPATCH, LATER, CANCEL }

    private lateinit var dialog: InteractionDialogAPI
    private val state = DispatchMenuState()
    private val rules get() = SellableRules(ModSettings.current.dispatch.protectedCommodities)
    private val manager get() = LootDispatchManager.get()
    private val player get() = Global.getSector().playerFleet

    override fun init(dialog: InteractionDialogAPI) {
        this.dialog = dialog
        dialog.textPanel.addPara(Text.get("dispatch.dialog.greeting"))
        showOptions()
    }

    override fun optionSelected(optionText: String?, optionData: Any?) {
        when (optionData) {
            Option.TARGET -> pickTarget()
            Option.BEST_ROUTE -> chooseBestRoute()
            Option.CARGO -> pickCargo()
            Option.DISPATCH -> dispatch()
            Option.LATER -> dialog.dismiss()
            Option.CANCEL -> {
                manager.cancel(recordId)
                dialog.textPanel.addPara(Text.get("dispatch.dialog.cancelled"))
                dialog.dismiss()
            }
        }
    }

    private fun showOptions() {
        val options = dialog.optionPanel
        options.clearOptions()
        options.addOption(Text.get("dispatch.option.cargo"), Option.CARGO)
        options.addOption(Text.get("dispatch.option.target"), Option.TARGET)
        options.addOption(Text.get("dispatch.option.bestRoute"), Option.BEST_ROUTE)
        options.addOption(Text.get("dispatch.option.dispatch"), Option.DISPATCH, Text.get("dispatch.option.dispatchTip"))
        options.addOption(Text.get("dispatch.option.later"), Option.LATER, Text.get("dispatch.option.laterTip"))
        options.addOption(Text.get("dispatch.option.cancel"), Option.CANCEL, Text.get("dispatch.option.cancelTip"))
        options.setShortcut(Option.LATER, org.lwjgl.input.Keyboard.KEY_ESCAPE, false, false, false, true)
    }

    // --- cargo ---------------------------------------------------------------------------------

    private fun pickCargo() {
        val offer = player.cargo.createCopy()
        for (stack in offer.stacksCopy) {
            val key = CargoRules.keyOf(stack)
            if (key == null || !rules.canDispatch(key)) offer.removeStack(stack)
        }
        offer.sort()
        if (offer.isEmpty) {
            warn("dispatch.dialog.nothingToSend")
            return
        }
        val settings = Global.getSettings()
        dialog.showCargoPickerDialog(
            Text.get("dispatch.picker.cargoTitle"),
            Text.get("dispatch.picker.confirm"),
            Text.get("dispatch.picker.cancel"),
            false,
            TEXT_PANEL_WIDTH,
            settings.screenWidth * 0.75f,
            settings.screenHeight * 0.8f,
            offer,
            object : CargoPickerListener {
                override fun pickedCargo(cargo: CargoAPI) {
                    val picked = LinkedHashMap<CargoKey, Float>()
                    for (stack in cargo.stacksCopy) {
                        val key = CargoRules.keyOf(stack) ?: continue
                        picked.merge(key, stack.size) { a, b -> a + b }
                    }
                    val selection = CargoSelection(picked)
                    state.selectCargo(selection)
                    if (selection.isEmpty()) {
                        warn("dispatch.dialog.noCargoSelected")
                        return
                    }
                    Text.para(dialog.textPanel, "dispatch.dialog.cargoSelected", units(selection), selection.quantities.size)
                    showTargetEstimate(null)
                    showOptions()
                }

                override fun cancelledCargoSelection() = showOptions()

                override fun recreateTextPanel(
                    panel: TooltipMakerAPI,
                    cargo: CargoAPI,
                    pickedUp: CargoStackAPI?,
                    pickedUpFromSource: Boolean,
                    combined: CargoAPI,
                ) {
                    panel.addPara(Text.get("dispatch.picker.help"), 0f)
                    Text.para(
                        panel, 10f, "dispatch.picker.selected",
                        combined.stacksCopy.sumOf { it.size.toDouble() }.toInt(), combined.stacksCopy.size,
                    )
                }
            },
        )
    }

    // --- target --------------------------------------------------------------------------------

    private fun pickTarget() {
        val markets = Markets.tradeable(Global.getSector().playerFaction)
        if (markets.isEmpty()) {
            warn("dispatch.dialog.noMarkets")
            return
        }
        val estimates = estimates().associateBy { it.marketId }
        val entities = markets.mapNotNull { it.primaryEntity }
        val systems: Set<StarSystemAPI> = entities.mapNotNull { it.starSystem }.toSet()
        dialog.showCampaignEntityPicker(
            Text.get("dispatch.picker.targetTitle"),
            Text.get("dispatch.picker.targetSelected"),
            Text.get("dispatch.picker.targetConfirm"),
            Global.getSector().playerFaction,
            entities,
            object : BaseCampaignEntityPickerListener() {
                override fun pickedEntity(entity: SectorEntityToken) {
                    val market = entity.market ?: return showOptions()
                    state.selectTarget(market.id, market.name)
                    Text.para(dialog.textPanel, "dispatch.dialog.targetSelected", market.name)
                    showTargetEstimate(estimates[market.id])
                    showOptions()
                }

                override fun cancelledEntityPicking() = showOptions()

                override fun getSelectedTextOverrideFor(entity: SectorEntityToken): String =
                    "${entity.market?.name ?: entity.name} - ${entity.containingLocation.nameWithTypeShort}"

                override fun createInfoText(info: TooltipMakerAPI, entity: SectorEntityToken) {
                    info.addPara(entity.market?.name ?: entity.name, 0f)
                    info.addPara(entity.containingLocation.nameWithTypeShort, Misc.getGrayColor(), 3f)
                    val estimate = entity.market?.id?.let(estimates::get) ?: return
                    Text.para(info, 6f, "dispatch.picker.travelDays", Text.days(estimate.days))
                    Text.para(info, 3f, "dispatch.dialog.estimatedProfit", listOf(Text.credits(estimate.estimatedProfit) to profitColor(estimate)))
                }

                override fun canConfirmSelection(entity: SectorEntityToken): Boolean = true

                override fun getFuelColorAlphaMult(): Float = 0f

                override fun getFuelRangeMult(): Float = 0f

                override fun getStarSystemsToShow(): Set<StarSystemAPI> = systems
            },
        )
    }

    private fun chooseBestRoute() {
        if (state.bestRouteCheck() == BestRouteCheck.MissingCargo) {
            warn("dispatch.dialog.selectCargoFirst")
            return
        }
        val best = estimates().firstOrNull()
        if (best == null) {
            warn("dispatch.dialog.noBuyer")
            return
        }
        val name = Markets.byId(best.marketId)?.name ?: best.marketId
        state.selectTarget(best.marketId, name)
        Text.para(dialog.textPanel, "dispatch.dialog.bestRoute", name)
        showTargetEstimate(best)
        showOptions()
    }

    /** Estimates for the selected cargo; empty before cargo is chosen. */
    private fun estimates(): List<MarketChoice> {
        val check = state.bestRouteCheck() as? BestRouteCheck.Ready ?: return emptyList()
        val fleet = Fleets.byId(manager.record(recordId)?.fleetId) ?: return emptyList()
        return DispatchPricing.rankMarkets(fleet, DispatchPricing.selectedItems(player.cargo, check.selection, rules))
    }

    private fun showTargetEstimate(known: MarketChoice?) {
        if (!state.canEstimateTarget()) return
        val choice = known?.takeIf { it.marketId == state.targetMarketId }
            ?: estimates().firstOrNull { it.marketId == state.targetMarketId }
        if (choice == null) {
            warn("dispatch.dialog.targetBuysNothing", refresh = false)
            return
        }
        Text.para(dialog.textPanel, "dispatch.dialog.estimatedProfit", listOf(Text.credits(choice.estimatedProfit) to profitColor(choice)))
    }

    // --- dispatch ------------------------------------------------------------------------------

    private fun dispatch() {
        when (val check = state.dispatchCheck()) {
            DispatchCheck.MissingTarget -> warn("dispatch.dialog.selectTargetFirst")
            DispatchCheck.MissingCargo -> warn("dispatch.dialog.selectCargoFirst")
            is DispatchCheck.Ready -> {
                val items = DispatchPricing.selectedItems(player.cargo, check.selection, rules)
                val moved = manager.transfer(recordId, items)
                if (moved <= 0) {
                    warn("dispatch.dialog.transferFailed")
                    return
                }
                Text.para(dialog.textPanel, "dispatch.dialog.transferred", moved)
                manager.launch(recordId, check.targetMarketId)
                dialog.textPanel.addPara(Text.format("dispatch.dialog.launched", state.targetMarketName ?: check.targetMarketId))
                dialog.dismiss()
            }
        }
    }

    // --- helpers -------------------------------------------------------------------------------

    private fun warn(key: String, refresh: Boolean = true) {
        dialog.textPanel.addPara(Text.get(key), Misc.getNegativeHighlightColor())
        if (refresh) showOptions()
    }

    private fun units(selection: CargoSelection): Int = selection.quantities.values.sum().toInt()

    private fun profitColor(choice: MarketChoice) =
        if (choice.estimatedProfit >= 0f) Misc.getPositiveHighlightColor() else Misc.getNegativeHighlightColor()

    override fun optionMousedOver(optionText: String?, optionData: Any?) = Unit

    override fun advance(amount: Float) = Unit

    override fun backFromEngagement(battleResult: EngagementResultAPI?) = Unit

    override fun getContext(): Any? = null

    override fun getMemoryMap(): MutableMap<String, MemoryAPI> = mutableMapOf()

    private companion object {
        const val TEXT_PANEL_WIDTH = 230f
    }
}
