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
import com.fs.starfarer.api.campaign.econ.MarketAPI
import com.fs.starfarer.api.campaign.rules.MemoryAPI
import com.fs.starfarer.api.combat.EngagementResultAPI
import com.fs.starfarer.api.impl.campaign.fleets.RouteLocationCalculator
import com.fs.starfarer.api.impl.campaign.ids.Commodities
import com.fs.starfarer.api.ui.TooltipMakerAPI
import com.fs.starfarer.api.util.Misc
import org.lwjgl.input.Keyboard
import theinvisiblehand.config.ModSettings
import theinvisiblehand.core.dispatch.BestRouteCheck
import theinvisiblehand.core.dispatch.CacheCost
import theinvisiblehand.core.dispatch.CargoKey
import theinvisiblehand.core.dispatch.CargoKind
import theinvisiblehand.core.dispatch.CargoRoom
import theinvisiblehand.core.dispatch.CargoSelection
import theinvisiblehand.core.dispatch.DispatchCheck
import theinvisiblehand.core.dispatch.DispatchMenuState
import theinvisiblehand.core.dispatch.DispatchMode
import theinvisiblehand.core.dispatch.DispatchRules
import theinvisiblehand.core.dispatch.MarketChoice
import theinvisiblehand.game.CargoRules
import theinvisiblehand.game.Markets
import theinvisiblehand.game.PlayerTreasury
import theinvisiblehand.text.Text

/**
 * Books a loot dispatch: choose a carrier, the cargo, and a market to sell at or a storage. Opened by the
 * ability, the cargo comes from the player's holds and goes into a cache built at the planet or asteroid
 * [CacheRules] find, at the cost of [CacheCost]. Opened for a cache or drop nobody is coming for
 * ([orphanId]), at the site or from the intel entry, the cargo is the site's and costs nothing more.
 * [onLeave] runs once the dialog has closed.
 */
class LootDispatchDialog(private val orphanId: String? = null, private val onLeave: (() -> Unit)? = null) : InteractionDialogPlugin {

    private enum class Option { CARRIER, CARGO, TARGET, BEST_ROUTE, STORAGE, DISPATCH, LEAVE, BACK }

    private class PickCarrier(val index: Int)

    private lateinit var dialog: InteractionDialogAPI
    private lateinit var pickup: SectorEntityToken
    private val state = DispatchMenuState()
    private var carriers: List<Carrier> = emptyList()
    private var carrier: Carrier? = null
    private val rules get() = DispatchRules(ModSettings.current.dispatch.protectedCommodities)
    private val manager get() = LootDispatchManager.get()
    private val player get() = Global.getSector().playerFleet
    private val orphan get() = manager.record(orphanId)
    private val dispatchSettings get() = ModSettings.current.dispatch

    override fun init(dialog: InteractionDialogAPI) {
        this.dialog = dialog
        DispatchOfficer.show(dialog)
        val record = orphan
        pickup = record?.let { CargoSites.byId(it.siteId) } ?: player
        if (record != null) {
            state.selectCargo(CargoSelection(record.manifest.associate { it.key to it.quantity }))
            Markets.byId(record.targetMarketId)?.let { state.selectTarget(it.id, it.name, record.mode) }
        }
        carriers = Carrier.available(pickup)
        carrier = carriers.firstOrNull()
        val site = record?.let { CargoSites.byId(it.siteId) }
        dialog.textPanel.addPara(site?.let { Text.format("dispatch.dialog.greetingSite", CargoSites.where(it)) } ?: Text.get("dispatch.dialog.greeting"))
        describeSite()
        if (carrier == null) warn("dispatch.dialog.noCarrier", refresh = false) else describeCarrier()
        showOptions()
    }

    override fun optionSelected(optionText: String?, optionData: Any?) {
        when (optionData) {
            is PickCarrier -> {
                carrier = carriers.getOrNull(optionData.index)
                describeCarrier()
                showOptions()
            }
            Option.CARRIER -> showCarrierOptions()
            Option.BACK -> showOptions()
            Option.CARGO -> pickCargo()
            Option.TARGET -> pickMarket(DispatchMode.SELL)
            Option.BEST_ROUTE -> chooseBestRoute()
            Option.STORAGE -> pickMarket(DispatchMode.STORE)
            Option.DISPATCH -> dispatch()
            Option.LEAVE -> leave()
        }
    }

    private fun showOptions() {
        val options = dialog.optionPanel
        options.clearOptions()
        val chosen = carrier
        if (chosen != null) {
            options.addOption(Text.format("dispatch.option.carrier", chosen.name), Option.CARRIER, Text.get("dispatch.option.carrierTip"))
        }
        if (orphan == null) options.addOption(Text.get("dispatch.option.cargo"), Option.CARGO)
        options.addOption(Text.get("dispatch.option.target"), Option.TARGET)
        options.addOption(Text.get("dispatch.option.bestRoute"), Option.BEST_ROUTE)
        options.addOption(Text.get("dispatch.option.store"), Option.STORAGE, Text.get("dispatch.option.storeTip"))
        if (state.mode == DispatchMode.STORE) {
            options.addOption(Text.get("dispatch.option.dispatchStore"), Option.DISPATCH, Text.get("dispatch.option.dispatchStoreTip"))
        } else {
            options.addOption(Text.get("dispatch.option.dispatch"), Option.DISPATCH, Text.get("dispatch.option.dispatchTip"))
        }
        if (chosen == null) options.setEnabled(Option.DISPATCH, false)
        options.addOption(Text.get("dispatch.option.leave"), Option.LEAVE, Text.get("dispatch.option.leaveTip"))
        options.setShortcut(Option.LEAVE, Keyboard.KEY_ESCAPE, false, false, false, true)
    }

    // --- carrier -------------------------------------------------------------------------------

    private fun showCarrierOptions() {
        val options = dialog.optionPanel
        options.clearOptions()
        carriers.forEachIndexed { i, c -> options.addOption(carrierLabel(c), PickCarrier(i), carrierTerms(c)) }
        options.addOption(Text.get("dispatch.option.back"), Option.BACK)
        options.setShortcut(Option.BACK, Keyboard.KEY_ESCAPE, false, false, false, true)
    }

    private fun carrierLabel(c: Carrier): String {
        val days = Text.days(c.daysTo(pickup))
        return when (c) {
            is Carrier.Courier -> Text.format("dispatch.carrier.courierOption", c.origin.name, days)
            is Carrier.TaskGroup -> Text.format(if (c.trading) "dispatch.carrier.tradingGroupOption" else "dispatch.carrier.groupOption", c.name, days)
        }
    }

    private fun carrierTerms(c: Carrier): String {
        val room = Text.format("dispatch.carrier.room", DispatchText.room(c.room()))
        val terms = when (c) {
            is Carrier.Courier -> Text.format("dispatch.carrier.courierTerms", percent(c.feeRate))
            is Carrier.TaskGroup -> Text.get(if (c.trading) "dispatch.carrier.tradingGroupTerms" else "dispatch.carrier.groupTerms")
        }
        return "$room\n\n$terms"
    }

    private fun describeCarrier() {
        val c = carrier ?: return
        val panel = dialog.textPanel
        Text.para(panel, "dispatch.dialog.carrier", c.name, Text.days(c.daysTo(pickup)))
        Text.para(panel, "dispatch.carrier.room", DispatchText.room(c.room()))
        when (c) {
            is Carrier.Courier -> Text.para(panel, "dispatch.carrier.courierTerms", percent(c.feeRate))
            is Carrier.TaskGroup -> panel.addPara(Text.get(if (c.trading) "dispatch.carrier.tradingGroupTerms" else "dispatch.carrier.groupTerms"))
        }
        val left = orphan?.let { manager.daysUntilLooted(it) }
        if (left != null && c.daysTo(pickup) >= left) {
            panel.addPara(Text.format("dispatch.dialog.tooLate", c.name), Misc.getNegativeHighlightColor())
        }
        val selection = state.selection ?: return
        if (!fits(selection)) warnDoesNotFit(selection)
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
        val room = carrier?.room()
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
                    val selection = CargoSelection(CargoRules.quantities(cargo))
                    state.selectCargo(selection)
                    if (selection.isEmpty()) {
                        warn("dispatch.dialog.noCargoSelected")
                        return
                    }
                    Text.para(dialog.textPanel, "dispatch.dialog.cargoSelected", units(selection), selection.quantities.size)
                    if (!fits(selection)) warnDoesNotFit(selection)
                    showCacheCost(items(selection, state.mode))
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
                    if (room != null) {
                        val load = CargoRoom(combined.spaceUsed, combined.fuel, combined.totalPersonnel.toFloat())
                        Text.para(
                            panel, 10f, "dispatch.picker.room", DispatchText.room(room),
                            highlight = if (room.holds(load)) Misc.getHighlightColor() else Misc.getNegativeHighlightColor(),
                        )
                    }
                }
            },
        )
    }

    /** Switching to a sale drops selected stacks a sale may not take, and says so. */
    private fun enterMode(mode: DispatchMode) {
        if (orphan != null) return // the site's cargo is fixed; what does not sell goes to storage afterwards
        val selection = state.selection ?: return
        if (mode != DispatchMode.SELL) return
        val allowed = selection.quantities.filterKeys { rules.allows(it, mode) }
        if (allowed.size == selection.quantities.size) return
        state.selectCargo(CargoSelection(allowed))
        dialog.textPanel.addPara(Text.get("dispatch.dialog.protectedDropped"), Misc.getNegativeHighlightColor())
        showCacheCost(items(CargoSelection(allowed), mode))
    }

    /** The goods [selection] stands for: the site's manifest, or what the player still holds of it. */
    private fun items(selection: CargoSelection, mode: DispatchMode): Map<CargoKey, Float> {
        if (orphan != null) return selection.quantities
        return DispatchPricing.selectedItems(player.cargo, selection, rules, mode)
    }

    private fun fits(selection: CargoSelection): Boolean {
        val c = carrier ?: return false
        return c.room().holds(CargoRules.load(items(selection, state.mode)))
    }

    private fun warnDoesNotFit(selection: CargoSelection) {
        val c = carrier ?: return
        val load = CargoRules.load(items(selection, state.mode))
        dialog.textPanel.addPara(
            Text.format("dispatch.dialog.doesNotFit", DispatchText.room(load), c.name, DispatchText.room(c.room())),
            Misc.getNegativeHighlightColor(),
        )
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
                    val c = carrier ?: return
                    Text.para(info, 3f, "dispatch.picker.travelDays", Text.days(tripDays(c, entity)))
                    Text.para(info, 6f, "dispatch.dialog.tripCost", Text.credits(tripCost(c, entity, mode)))
                    val estimate = estimates[entity.market?.id] ?: return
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

    /** Sale estimates for the selected cargo with the chosen carrier; empty before both are chosen. */
    private fun estimates(): List<MarketChoice> {
        val check = state.bestRouteCheck() as? BestRouteCheck.Ready ?: return emptyList()
        val c = carrier ?: return emptyList()
        // A site's cargo keeps protected goods, which a sale leaves for storage.
        val sellable = items(check.selection, DispatchMode.SELL).filterKeys { rules.allows(it, DispatchMode.SELL) }
        return DispatchPricing.rankMarkets(c, pickup, sellable)
    }

    private fun tripDays(c: Carrier, target: SectorEntityToken): Float =
        c.daysTo(pickup) + RouteLocationCalculator.getTravelDays(pickup, target)

    private fun tripCost(c: Carrier, target: SectorEntityToken, mode: DispatchMode): Float {
        val units = state.selection?.let { items(it, mode).values.sum() } ?: 0f
        return c.tripCost(pickup, target, mode, units)
    }

    /** The trip cost of the chosen destination and, for a sale, what the player keeps. */
    private fun showTargetSummary(known: MarketChoice?) {
        val market = Markets.byId(state.targetMarketId) ?: return
        val c = carrier ?: return
        Text.para(dialog.textPanel, "dispatch.dialog.tripCost", Text.credits(tripCost(c, market.primaryEntity, state.mode)))
        if (!state.canEstimateTarget()) return
        val choice = known?.takeIf { it.marketId == market.id } ?: estimates().firstOrNull { it.marketId == market.id }
        if (choice == null) {
            warn("dispatch.dialog.targetBuysNothing", refresh = false)
            return
        }
        if (choice.fee > 0f) Text.para(dialog.textPanel, "dispatch.dialog.estimatedFee", Text.credits(choice.fee))
        Text.para(dialog.textPanel, "dispatch.dialog.estimatedProfit", listOf(Text.credits(choice.estimatedProfit) to profitColor(choice)))
    }

    // --- dispatch ------------------------------------------------------------------------------

    private fun dispatch() {
        val c = carrier ?: return warn("dispatch.dialog.noCarrier")
        when (val check = state.dispatchCheck(::fits)) {
            DispatchCheck.MissingTarget -> warn("dispatch.dialog.selectTargetFirst")
            DispatchCheck.MissingCargo -> warn("dispatch.dialog.selectCargoFirst")
            DispatchCheck.DoesNotFit -> {
                state.selection?.let { warnDoesNotFit(it) }
                showOptions()
            }
            is DispatchCheck.Ready -> send(c, check)
        }
    }

    private fun send(c: Carrier, check: DispatchCheck.Ready) {
        val market: MarketAPI = Markets.byId(check.targetMarketId) ?: return warn("dispatch.dialog.selectTargetFirst")
        if (!c.isAvailable()) return warn("dispatch.dialog.carrierGone")
        val items = items(check.selection, check.mode)
        if (items.isEmpty()) return warn("dispatch.dialog.transferFailed")
        val cost = c.tripCost(pickup, market.primaryEntity, check.mode, items.values.sum())
        if (PlayerTreasury.credits() < cost) {
            dialog.textPanel.addPara(Text.format("dispatch.dialog.cannotAffordTrip", Text.credits(cost)), Misc.getNegativeHighlightColor())
            return showOptions()
        }
        val booked = if (orphanId == null) {
            // The fleet may have moved, or been seen, since the dialog opened.
            val site = CacheRules.site(player)
            val blocked = (site as? CacheRules.Site.Unavailable)?.reason
                ?: CacheRules.watched(player)
                ?: CacheRules.unaffordable(CacheCost.of(items.values.sum(), dispatchSettings), player.cargo, items)
            if (blocked != null) {
                dialog.textPanel.addPara(blocked, Misc.getNegativeHighlightColor())
                return showOptions()
            }
            val anchor = (site as CacheRules.Site.At).anchor
            val record = manager.book(items, anchor, c, market.id, check.mode, cost)
            if (record != null) CacheRules.consume(CacheCost.of(record.manifestUnits().toFloat(), dispatchSettings), player.cargo)
            record != null
        } else {
            manager.reassign(orphanId, c, market.id, check.mode, cost)
        }
        if (!booked) return warn("dispatch.dialog.transferFailed")
        PlayerTreasury.withdraw(cost)
        val launched = if (check.mode == DispatchMode.STORE) "dispatch.dialog.launchedStore" else "dispatch.dialog.launched"
        Text.para(dialog.textPanel, launched, c.name, market.name)
        leave()
    }

    // --- the cache -----------------------------------------------------------------------------

    /**
     * Where the cache goes and anything that keeps it from being built, which the moments since the ability
     * charged may have changed. For a cache or drop that exists: when salvagers will find it.
     */
    private fun describeSite() {
        val panel = dialog.textPanel
        orphan?.let { r ->
            manager.daysUntilLooted(r)?.let { Text.para(panel, "dispatch.site.lootedIn", Text.days(it)) }
            return
        }
        val site = CacheRules.site(player)
        if (site is CacheRules.Site.At) {
            if (site.anchor != null) Text.para(panel, "dispatch.dialog.site", CargoSites.where(site.anchor))
            else panel.addPara(Text.get("dispatch.dialog.siteInSpace"))
        }
        CacheRules.problems(player).forEach { panel.addPara(it, Misc.getNegativeHighlightColor()) }
    }

    /** What building the cache for [items] uses up, and what is missing once [items] have left the holds. */
    private fun showCacheCost(items: Map<CargoKey, Float>) {
        if (orphan != null) return
        val cost = CacheCost.of(items.values.sum(), dispatchSettings)
        val faction = Global.getSector().playerFaction
        // Without the "available" column, which would count the cargo about to be dispatched.
        Misc.showCost(
            dialog.textPanel, Text.get("dispatch.dialog.cacheCost"), false, faction.baseUIColor, faction.darkUIColor,
            CacheRules.MATERIALS, CacheRules.quantities(cost),
        )
        CacheRules.unaffordable(cost, player.cargo, items)?.let { dialog.textPanel.addPara(it, Misc.getNegativeHighlightColor()) }
    }

    // --- helpers -------------------------------------------------------------------------------

    private fun leave() {
        dialog.dismiss()
        onLeave?.invoke()
    }

    private fun warn(key: String, refresh: Boolean = true) {
        dialog.textPanel.addPara(Text.get(key), Misc.getNegativeHighlightColor())
        if (refresh) showOptions()
    }

    private fun units(selection: CargoSelection): Int = selection.quantities.values.sum().toInt()

    private fun percent(rate: Float): String = "${Math.round(rate * 100f)}%"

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
