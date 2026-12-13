package theinvisiblehand.dispatch

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.BaseCampaignEntityPickerListener
import com.fs.starfarer.api.campaign.CampaignFleetAPI
import com.fs.starfarer.api.campaign.CargoAPI
import com.fs.starfarer.api.campaign.CargoPickerListener
import com.fs.starfarer.api.campaign.CargoStackAPI
import com.fs.starfarer.api.campaign.InteractionDialogAPI
import com.fs.starfarer.api.campaign.InteractionDialogPlugin
import com.fs.starfarer.api.campaign.SectorEntityToken
import com.fs.starfarer.api.campaign.StarSystemAPI
import com.fs.starfarer.api.campaign.econ.MarketAPI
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
import theinvisiblehand.core.dispatch.DispatchMode
import theinvisiblehand.core.dispatch.DispatchRules
import theinvisiblehand.core.dispatch.MarketChoice
import theinvisiblehand.game.CargoRules
import theinvisiblehand.game.Fleets
import theinvisiblehand.game.Markets
import theinvisiblehand.game.PlayerTreasury
import theinvisiblehand.text.Text

/**
 * The conversation with a dispatch fleet that reached the player: choose cargo, then a market to sell
 * at or one of the player's storages, and send the fleet off. The player pays the trip when it leaves.
 */
class LootDispatchDialog(private val recordId: String) : InteractionDialogPlugin {

    private enum class Option { CARGO, TARGET, BEST_ROUTE, STORAGE, DISPATCH, LATER, CANCEL }

    private lateinit var dialog: InteractionDialogAPI
    private val state = DispatchMenuState()
    private val rules get() = DispatchRules(ModSettings.current.dispatch.protectedCommodities)
    private val manager get() = LootDispatchManager.get()
    private val player get() = Global.getSector().playerFleet
    private val dispatchFleet: CampaignFleetAPI? get() = Fleets.byId(manager.record(recordId)?.fleetId)

    override fun init(dialog: InteractionDialogAPI) {
        this.dialog = dialog
        dialog.textPanel.addPara(Text.get("dispatch.dialog.greeting"))
        showOptions()
    }

    override fun optionSelected(optionText: String?, optionData: Any?) {
        when (optionData) {
            Option.CARGO -> pickCargo()
            Option.TARGET -> pickMarket(DispatchMode.SELL)
            Option.BEST_ROUTE -> chooseBestRoute()
            Option.STORAGE -> pickMarket(DispatchMode.STORE)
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
        options.addOption(Text.get("dispatch.option.store"), Option.STORAGE, Text.get("dispatch.option.storeTip"))
        if (state.mode == DispatchMode.STORE) {
            options.addOption(Text.get("dispatch.option.dispatchStore"), Option.DISPATCH, Text.get("dispatch.option.dispatchStoreTip"))
        } else {
            options.addOption(Text.get("dispatch.option.dispatch"), Option.DISPATCH, Text.get("dispatch.option.dispatchTip"))
        }
        options.addOption(Text.get("dispatch.option.later"), Option.LATER, Text.get("dispatch.option.laterTip"))
        options.addOption(Text.get("dispatch.option.cancel"), Option.CANCEL, Text.get("dispatch.option.cancelTip"))
        options.setShortcut(Option.LATER, org.lwjgl.input.Keyboard.KEY_ESCAPE, false, false, false, true)
    }

    // --- cargo ---------------------------------------------------------------------------------

    /** Offers the stacks the current mode may take: everything for storage, sellable goods otherwise. */
    private fun pickCargo() {
        val mode = state.mode
        val offer = player.cargo.createCopy()
        for (stack in offer.stacksCopy) {
            val key = CargoRules.keyOf(stack)
            if (key == null || !rules.allows(key, mode)) offer.removeStack(stack)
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
                    showTargetSummary(null)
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
                    panel.addPara(Text.get(if (mode == DispatchMode.STORE) "dispatch.picker.helpStore" else "dispatch.picker.help"), 0f)
                    Text.para(
                        panel, 10f, "dispatch.picker.selected",
                        combined.stacksCopy.sumOf { it.size.toDouble() }.toInt(), combined.stacksCopy.size,
                    )
                }
            },
        )
    }

    /** Switching to a sale drops selected stacks a sale may not take, and says so. */
    private fun enterMode(mode: DispatchMode) {
        val selection = state.selection ?: return
        if (mode != DispatchMode.SELL) return
        val allowed = selection.quantities.filterKeys { rules.allows(it, mode) }
        if (allowed.size == selection.quantities.size) return
        state.selectCargo(CargoSelection(allowed))
        dialog.textPanel.addPara(Text.get("dispatch.dialog.protectedDropped"), Misc.getNegativeHighlightColor())
    }

    // --- destination ---------------------------------------------------------------------------

    private fun pickMarket(mode: DispatchMode) {
        val markets = if (mode == DispatchMode.STORE) DispatchPricing.storageMarkets() else Markets.tradeable(Global.getSector().playerFaction)
        if (markets.isEmpty()) {
            warn(if (mode == DispatchMode.STORE) "dispatch.dialog.noStorage" else "dispatch.dialog.noMarkets")
            return
        }
        val estimates = if (mode == DispatchMode.SELL) estimates().associateBy { it.marketId } else emptyMap()
        val entities = markets.mapNotNull { it.primaryEntity }
        val systems: Set<StarSystemAPI> = entities.mapNotNull { it.starSystem }.toSet()
        val store = mode == DispatchMode.STORE
        dialog.showCampaignEntityPicker(
            Text.get(if (store) "dispatch.picker.storeTitle" else "dispatch.picker.targetTitle"),
            Text.get(if (store) "dispatch.picker.storeSelected" else "dispatch.picker.targetSelected"),
            Text.get("dispatch.picker.targetConfirm"),
            Global.getSector().playerFaction,
            entities,
            object : BaseCampaignEntityPickerListener() {
                override fun pickedEntity(entity: SectorEntityToken) {
                    val market = entity.market ?: return showOptions()
                    enterMode(mode)
                    state.selectTarget(market.id, market.name, mode)
                    Text.para(dialog.textPanel, if (store) "dispatch.dialog.storeSelected" else "dispatch.dialog.targetSelected", market.name)
                    showTargetSummary(estimates[market.id])
                    showOptions()
                }

                override fun cancelledEntityPicking() = showOptions()

                override fun getSelectedTextOverrideFor(entity: SectorEntityToken): String =
                    "${entity.market?.name ?: entity.name} - ${entity.containingLocation.nameWithTypeShort}"

                override fun createInfoText(info: TooltipMakerAPI, entity: SectorEntityToken) {
                    info.addPara(entity.market?.name ?: entity.name, 0f)
                    info.addPara(entity.containingLocation.nameWithTypeShort, Misc.getGrayColor(), 3f)
                    val market = entity.market ?: return
                    val fleet = dispatchFleet ?: return
                    Text.para(info, 6f, "dispatch.dialog.tripCost", Text.credits(DispatchPricing.tripCost(fleet, market)))
                    val estimate = estimates[market.id] ?: return
                    Text.para(info, 3f, "dispatch.picker.travelDays", Text.days(estimate.days))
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
        enterMode(DispatchMode.SELL)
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
        state.selectTarget(best.marketId, name, DispatchMode.SELL)
        Text.para(dialog.textPanel, "dispatch.dialog.bestRoute", name)
        showTargetSummary(best)
        showOptions()
    }

    /** Sale estimates for the selected cargo; empty before cargo is chosen. */
    private fun estimates(): List<MarketChoice> {
        val check = state.bestRouteCheck() as? BestRouteCheck.Ready ?: return emptyList()
        val fleet = dispatchFleet ?: return emptyList()
        return DispatchPricing.rankMarkets(fleet, DispatchPricing.selectedItems(player.cargo, check.selection, rules, DispatchMode.SELL))
    }

    /** The trip cost of the chosen destination and, for a sale, the profit left after it. */
    private fun showTargetSummary(known: MarketChoice?) {
        val market = Markets.byId(state.targetMarketId) ?: return
        val fleet = dispatchFleet ?: return
        Text.para(dialog.textPanel, "dispatch.dialog.tripCost", Text.credits(DispatchPricing.tripCost(fleet, market)))
        if (!state.canEstimateTarget()) return
        val choice = known?.takeIf { it.marketId == market.id } ?: estimates().firstOrNull { it.marketId == market.id }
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
            is DispatchCheck.Ready -> send(check)
        }
    }

    private fun send(check: DispatchCheck.Ready) {
        val market: MarketAPI = Markets.byId(check.targetMarketId) ?: return warn("dispatch.dialog.selectTargetFirst")
        val fleet = dispatchFleet ?: return warn("dispatch.dialog.transferFailed")
        val cost = DispatchPricing.tripCost(fleet, market)
        if (PlayerTreasury.credits() < cost) {
            dialog.textPanel.addPara(Text.format("dispatch.dialog.cannotAffordTrip", Text.credits(cost)), Misc.getNegativeHighlightColor())
            return showOptions()
        }
        val items = DispatchPricing.selectedItems(player.cargo, check.selection, rules, check.mode)
        val moved = manager.transfer(recordId, items)
        if (moved <= 0) return warn("dispatch.dialog.transferFailed")
        PlayerTreasury.withdraw(cost)
        Text.para(dialog.textPanel, "dispatch.dialog.transferred", moved)
        manager.launch(recordId, market.id, check.mode, cost)
        val launched = if (check.mode == DispatchMode.STORE) "dispatch.dialog.launchedStore" else "dispatch.dialog.launched"
        dialog.textPanel.addPara(Text.format(launched, market.name))
        dialog.dismiss()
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
