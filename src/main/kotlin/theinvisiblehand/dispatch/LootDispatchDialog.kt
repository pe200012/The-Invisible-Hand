package theinvisiblehand.dispatch

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.CampaignFleetAPI
import com.fs.starfarer.api.campaign.CargoAPI
import com.fs.starfarer.api.campaign.CargoPickerListener
import com.fs.starfarer.api.campaign.CargoStackAPI
import com.fs.starfarer.api.campaign.InteractionDialogAPI
import com.fs.starfarer.api.campaign.InteractionDialogPlugin
import com.fs.starfarer.api.campaign.SectorEntityToken
import com.fs.starfarer.api.campaign.econ.MarketAPI
import com.fs.starfarer.api.campaign.rules.MemoryAPI
import com.fs.starfarer.api.combat.EngagementResultAPI
import com.fs.starfarer.api.impl.campaign.ids.Conditions
import com.fs.starfarer.api.ui.Alignment
import com.fs.starfarer.api.ui.TooltipMakerAPI
import com.fs.starfarer.api.util.Misc
import org.lwjgl.input.Keyboard
import theinvisiblehand.autotrade.AutoTradeManager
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
import theinvisiblehand.game.CampaignClock
import theinvisiblehand.game.CargoRules
import theinvisiblehand.game.CombatReconciler
import theinvisiblehand.game.CommLinks
import theinvisiblehand.game.GameMode
import theinvisiblehand.game.Markets
import theinvisiblehand.game.PlayerTreasury
import theinvisiblehand.game.TravelTime
import theinvisiblehand.logistics.Hauls
import theinvisiblehand.text.Text
import theinvisiblehand.ui.UiSounds

/**
 * Books a loot dispatch: choose a carrier, the cargo, and a market to sell at or a storage. Opened by the
 * ability, the cargo comes from the player's holds and goes into a cache built at the planet or asteroid
 * [CacheRules] find, at the cost of [CacheCost]. Opened for a cache or drop nobody is coming for
 * ([orphanId]), at the site or from the intel entry, the cargo is the site's and costs nothing more.
 * Each option of the menu shows the current choice; hovering over Confirm shows the whole order and what
 * still keeps it from going out. [onLeave] runs once the dialog has closed. [introduced] skips the opening
 * lines when the dialog it replaces has already said where the cargo is and when salvagers find it.
 */
class LootDispatchDialog(
    private val orphanId: String? = null,
    private val onLeave: (() -> Unit)? = null,
    private val introduced: Boolean = false,
    /** When non-null, hands cargo directly to this nearby task group without building a cache. */
    private val directFleet: CampaignFleetAPI? = null,
    /** Replaces dialog.dismiss() when embedded inside another interaction dialog (such as Logistics & trade). */
    private val back: (() -> Unit)? = null,
) : InteractionDialogPlugin {

    private enum class Option { CARRIER, CARGO, DESTINATION, DISPATCH, LEAVE, BACK }

    private class PickCarrier(val index: Int)

    private val isDirect: Boolean get() = directFleet != null

    private lateinit var dialog: InteractionDialogAPI
    private lateinit var pickup: SectorEntityToken
    private lateinit var destinations: DestinationMenu
    private val state = DispatchMenuState()
    private var carriers: List<Carrier> = emptyList()
    private var carrier: Carrier? = null
    /** Courier generated once for this dialog session so switching options never re-rolls freighter composition. */
    private var cachedCourier: Carrier.Courier? = null
    private val rules get() = DispatchRules(ModSettings.current.dispatch.protectedCommodities)
    private val manager get() = LootDispatchManager.get()
    private val player get() = Global.getSector().playerFleet
    private val orphan get() = manager.record(orphanId)
    private val dispatchSettings get() = ModSettings.current.dispatch

    override fun init(dialog: InteractionDialogAPI) {
        this.dialog = dialog
        destinations = DestinationMenu(dialog, Destinations())
        DispatchOfficer.show(dialog)
        val record = orphan
        val direct = directFleet
        pickup = direct ?: record?.let { CargoSites.byId(it.siteId) } ?: player
        if (record != null) {
            state.selectCargo(CargoSelection(record.manifest.associate { it.key to it.quantity }))
            Markets.byId(record.targetMarketId)?.let { state.selectTarget(it.id, it.name, record.mode) }
        }
        if (direct != null) {
            val tg = Carrier.TaskGroup(direct)
            carriers = listOf(tg)
            carrier = tg
        } else {
            carriers = Carrier.available(pickup)
            cachedCourier = carriers.filterIsInstance<Carrier.Courier>().firstOrNull()
            carrier = carriers.firstOrNull { it.isAvailable() } ?: carriers.firstOrNull()
        }
        if (!introduced) {
            if (direct != null) {
                Text.para(dialog.textPanel, "dispatch.dialog.greetingDirect", direct.name)
            } else {
                val site = record?.let { CargoSites.byId(it.siteId) }
                dialog.textPanel.addPara(site?.let { Text.format("dispatch.dialog.greetingSite", CargoSites.where(it)) } ?: Text.get("dispatch.dialog.greeting"))
                describeSite()
            }
        }
        if (carrier == null) warn("dispatch.dialog.noCarrier", refresh = false) else if (!isDirect) describeCarrier()
        showOptions()
    }

    private fun refreshCarriers() {
        carriers = Carrier.available(pickup, cachedCourier)
        if (cachedCourier == null) cachedCourier = carriers.filterIsInstance<Carrier.Courier>().firstOrNull()
    }

    override fun optionSelected(optionText: String?, optionData: Any?) {
        if (destinations.handle(optionData)) return
        when (optionData) {
            is PickCarrier -> {
                carrier = carriers.getOrNull(optionData.index)
                describeCarrier()
                showOptions()
            }
            Option.CARRIER -> showCarrierOptions()
            Option.BACK -> showOptions()
            Option.CARGO -> pickCargo()
            Option.DESTINATION -> destinations.show()
            Option.DISPATCH -> dispatch()
            Option.LEAVE -> leave()
        }
    }

    private fun showOptions() {
        val options = dialog.optionPanel
        options.clearOptions()
        val c = carrier
        if (isDirect && c != null) {
            options.addOption(Text.format("dispatch.option.carrierDirect", c.name), Option.CARRIER, carrierTerms(c))
            options.setEnabled(Option.CARRIER, false)
        } else if (c != null) {
            val tip = carrierTerms(c) + "\n\n" + Text.get("dispatch.option.carrierTip")
            options.addOption(Text.format("dispatch.option.carrier", c.name, Text.days(c.daysTo(pickup))), Option.CARRIER, tip)
        } else {
            options.addOption(Text.get("dispatch.option.carrierNone"), Option.CARRIER, Text.get("dispatch.dialog.noCarrier"))
            options.setEnabled(Option.CARRIER, false)
        }

        val selection = state.selection?.takeUnless { it.isEmpty() }
        val cargoLabel = if (selection == null) Text.get("dispatch.option.cargoNone") else Text.format("dispatch.option.cargo", units(selection))
        if (orphan == null) {
            options.addOption(cargoLabel, Option.CARGO)
        } else {
            options.addOption(cargoLabel, Option.CARGO, Text.get("dispatch.option.cargoFixed"))
            options.setEnabled(Option.CARGO, false)
        }
        if (selection != null) listCargo(Option.CARGO, items(selection, state.mode))

        val market = Markets.byId(state.targetMarketId)
        val destination = when {
            market == null -> Text.get("dispatch.option.destination.none")
            state.mode == DispatchMode.STORE -> Text.format("dispatch.option.destination.store", market.name)
            else -> Text.format("dispatch.option.destination.sell", market.name)
        }
        options.addOption(destination, Option.DESTINATION)
        if (c == null) {
            options.setEnabled(Option.DESTINATION, false)
            options.setTooltip(Option.DESTINATION, Text.get("dispatch.option.destination.noCarrier"))
        }

        val problems = problems()
        options.addOption(Text.get("dispatch.option.confirm"), Option.DISPATCH)
        options.addOptionTooltipAppender(Option.DISPATCH) { info, _ -> receipt(info, problems) }
        if (problems.isNotEmpty()) options.setEnabled(Option.DISPATCH, false)
        options.setShortcut(Option.DISPATCH, Keyboard.KEY_RETURN, false, false, false, false)

        val leaveKey = if (back != null) "command.option.back" else "dispatch.option.leave"
        val leaveTip = if (back != null) null else Text.get("dispatch.option.leaveTip")
        if (leaveTip != null) options.addOption(Text.get(leaveKey), Option.LEAVE, leaveTip)
        else options.addOption(Text.get(leaveKey), Option.LEAVE)
        options.setShortcut(Option.LEAVE, Keyboard.KEY_ESCAPE, false, false, false, true)
    }

    /** The goods the cargo option stands for, largest stacks first. */
    private fun listCargo(option: Option, items: Map<CargoKey, Float>) {
        if (items.isEmpty()) return
        dialog.optionPanel.addOptionTooltipAppender(option) { info, hadOtherText ->
            val lines = items.entries.sortedByDescending { it.value }
            lines.take(CARGO_LINES).forEachIndexed { i, (key, quantity) ->
                val pad = when {
                    i > 0 -> LINE
                    hadOtherText -> PARAGRAPH
                    else -> 0f
                }
                Text.para(info, pad, "dispatch.intel.cargoLine", DispatchPricing.displayName(key), Math.round(quantity))
            }
            if (lines.size > CARGO_LINES) Text.para(info, LINE, "dispatch.intel.cargoMore", lines.size - CARGO_LINES)
        }
    }

    // --- carrier -------------------------------------------------------------------------------

    private fun showCarrierOptions() {
        refreshCarriers()
        val options = dialog.optionPanel
        options.clearOptions()
        carriers.forEachIndexed { i, c ->
            val opt = PickCarrier(i)
            options.addOption(carrierLabel(c), opt, carrierTerms(c))
            if (c is Carrier.TaskGroup && c.carryingTradeCargo) options.setEnabled(opt, false)
        }
        options.addOption(Text.get("dispatch.option.back"), Option.BACK)
        options.setShortcut(Option.BACK, Keyboard.KEY_ESCAPE, false, false, false, true)
    }

    private fun carrierLabel(c: Carrier): String {
        val days = Text.days(c.daysTo(pickup))
        return when (c) {
            is Carrier.Courier -> Text.format("dispatch.carrier.courierOption", c.origin.name, days)
            is Carrier.TaskGroup -> when {
                c.carryingTradeCargo -> Text.format("dispatch.carrier.carryingTradeOption", c.name, days)
                c.trading -> Text.format("dispatch.carrier.tradingGroupOption", c.name, days)
                else -> Text.format("dispatch.carrier.groupOption", c.name, days)
            }
        }
    }

    private fun activeTradeRate(c: Carrier): Float? {
        if (c !is Carrier.TaskGroup || !c.trading) return null
        return AutoTradeManager.get().agent(c.fleet.id)?.averageProfit(CampaignClock)?.perDay?.takeIf { it > 0f }
    }

    private fun carrierTerms(c: Carrier): String {
        val room = Text.format("dispatch.carrier.room", DispatchText.room(c.room()))
        val terms = when (c) {
            is Carrier.Courier -> {
                val base = Text.format("dispatch.carrier.courierTerms", percent(c.feeRate))
                if (c.escortFP > 0) base + "\n" + Text.format("dispatch.carrier.courierEscortTerms", c.escortFP) else base
            }
            is Carrier.TaskGroup -> {
                if (c.carryingTradeCargo) {
                    Text.get("dispatch.carrier.carryingTradeTerms")
                } else {
                    val base = Text.get(if (c.trading) "dispatch.carrier.tradingGroupTerms" else "dispatch.carrier.groupTerms")
                    val rate = activeTradeRate(c)
                    if (rate != null) base + "\n" + Text.format("dispatch.carrier.tradingRate", Text.credits(rate)) else base
                }
            }
        }
        return "$room\n\n$terms"
    }

    private fun describeCarrier() {
        val c = carrier ?: return
        val panel = dialog.textPanel
        Text.para(panel, "dispatch.dialog.carrier", c.name, Text.days(c.daysTo(pickup)))
        tooLate(c)?.let { panel.addPara(it, Misc.getNegativeHighlightColor()) }
        doesNotFit()?.let { panel.addPara(it, Misc.getNegativeHighlightColor()) }
    }

    /** The warning for a carrier that would reach a cache or drop only after salvagers have emptied it. */
    private fun tooLate(c: Carrier): String? {
        val left = orphan?.let { manager.daysUntilLooted(it) } ?: return null
        return if (c.daysTo(pickup) >= left) Text.format("dispatch.dialog.tooLate", c.name) else null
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
                    UiSounds.confirm()
                    val selection = CargoSelection(CargoRules.quantities(cargo))
                    state.selectCargo(selection)
                    if (selection.isEmpty()) {
                        warn("dispatch.dialog.noCargoSelected")
                        return
                    }
                    Text.para(dialog.textPanel, "dispatch.dialog.cargoSelected", units(selection))
                    doesNotFit()?.let { dialog.textPanel.addPara(it, Misc.getNegativeHighlightColor()) }
                    if (isDirect) showDirectPremium() else showCacheCost(items(selection, state.mode))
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
                    Text.para(panel, 10f, "dispatch.picker.selected", combined.stacksCopy.sumOf { it.size.toDouble() }.toInt())
                    val load = CargoRoom(combined.spaceUsed, combined.fuel, combined.totalPersonnel.toFloat())
                    if (room != null) {
                        Text.para(
                            panel, 10f, "dispatch.picker.room", DispatchText.room(room),
                            highlight = if (room.holds(load)) Misc.getHighlightColor() else Misc.getNegativeHighlightColor(),
                        )
                    }
                    if (orphan == null && !isDirect) {
                        val cost = CacheCost.of(load.totalSpace, dispatchSettings)
                        val materials = CacheRules.describe(cost)
                        if (materials.isNotEmpty()) Text.para(panel, 10f, "dispatch.receipt.materials", materials)
                        CacheRules.unaffordable(cost, player.cargo, CargoRules.quantities(combined))?.let {
                            panel.addPara(it, Misc.getNegativeHighlightColor(), 3f)
                        }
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

    /** Why the selected cargo does not fit in the carrier, or null when it does or nothing is chosen yet. */
    private fun doesNotFit(): String? {
        val c = carrier ?: return null
        val selection = state.selection?.takeUnless { it.isEmpty() } ?: return null
        if (fits(selection)) return null
        val load = CargoRules.load(items(selection, state.mode))
        return Text.format("dispatch.dialog.doesNotFit", DispatchText.room(load), c.name, DispatchText.room(c.room()))
    }

    // --- destination ---------------------------------------------------------------------------

    /** Markets for the destination submenu, priced for the chosen carrier and cargo. */
    private inner class Destinations : DestinationMenu.Source {
        override val costKey = if (isDirect) "dispatch.dialog.directInsurance" else "dispatch.dialog.tripCost"

        override fun quotes(mode: DispatchMode): List<DestinationQuote> {
            val c = carrier ?: return emptyList()
            val markets = when {
                mode == DispatchMode.STORE -> DispatchPricing.storageMarkets()
                // Before the cargo is chosen, any market will do; nothing says yet what a sale leaves.
                state.bestRouteCheck() == BestRouteCheck.MissingCargo -> Markets.tradeable(Global.getSector().playerFaction)
                else -> return estimates().mapNotNull { e ->
                    Markets.byId(e.marketId)?.takeIf { it.primaryEntity != null }?.let { DestinationQuote(it, e.days, e.travelCost, e.estimatedProfit) }
                }
            }
            return markets.filter { it.primaryEntity != null }.map {
                val selected = state.selection
                val cost = if (isDirect && selected != null) {
                    LootDispatchManager.directPremium(c.fleet, it, items(selected, mode)).toFloat()
                } else tripCost(c, it.primaryEntity, mode)
                DestinationQuote(it, tripDays(c, it.primaryEntity), cost, null)
            }
        }

        override fun saleUnknown(): String? =
            if (state.bestRouteCheck() == BestRouteCheck.MissingCargo) Text.get("dispatch.dialog.selectCargoFirst") else null

        override fun notes(mode: DispatchMode): List<String> =
            listOf(Text.get(if (mode == DispatchMode.STORE) "dispatch.destination.storeNote" else "dispatch.destination.sellNote"))

        override fun chosen(mode: DispatchMode, market: MarketAPI) {
            enterMode(mode)
            state.selectTarget(market.id, market.name, mode)
            val panel = dialog.textPanel
            val net = saleEstimate(market)?.estimatedProfit
            when {
                mode == DispatchMode.STORE -> Text.para(panel, "dispatch.dialog.destination.store", market.name)
                net == null -> Text.para(panel, "dispatch.dialog.destination.sell", market.name)
                else -> Text.para(panel, "dispatch.dialog.destination.sellNet", listOf(market.name to Misc.getHighlightColor(), Text.credits(net) to netColor(net)))
            }
            if (isDirect) showDirectPremium()
            showOptions()
        }

        override fun back() = showOptions()
    }

    /** Sale estimates for the selected cargo with the chosen carrier; empty before both are chosen. */
    private fun estimates(): List<MarketChoice> {
        val check = state.bestRouteCheck() as? BestRouteCheck.Ready ?: return emptyList()
        val c = carrier ?: return emptyList()
        // A site's cargo keeps protected goods, which a sale leaves for storage.
        val sellable = items(check.selection, DispatchMode.SELL).filterKeys { rules.allows(it, DispatchMode.SELL) }
        return DispatchPricing.rankMarkets(c, pickup, sellable, direct = isDirect)
    }

    /** What selling the chosen cargo at [market] brings in, or null when nothing can be estimated or the market buys none of it. */
    private fun saleEstimate(market: MarketAPI): MarketChoice? =
        if (state.canEstimateTarget()) estimates().firstOrNull { it.marketId == market.id } else null

    private fun tripDays(c: Carrier, target: SectorEntityToken): Float =
        c.daysTo(pickup) + TravelTime.days(c.fleet, pickup, target)

    private fun tripCost(c: Carrier, target: SectorEntityToken, mode: DispatchMode): Float {
        val units = state.selection?.let { items(it, mode).values.sum() } ?: 0f
        return c.tripCost(pickup, target, mode, units)
    }

    // --- the order -------------------------------------------------------------------------------

    private fun showDirectPremium() {
        val market = Markets.byId(state.targetMarketId) ?: return
        val selection = state.selection?.takeUnless { it.isEmpty() } ?: return
        val premium = directInsuranceEstimate(market, selection)
        if (premium > 0L) Text.para(dialog.textPanel, "dispatch.dialog.directInsurance", Text.credits(premium.toFloat()))
    }

    private fun directInsuranceEstimate(market: MarketAPI, selection: CargoSelection): Long =
        LootDispatchManager.directPremium(requireNotNull(directFleet), market, items(selection, state.mode))

    /** Everything that keeps the order from going out now; empty when Confirm may be pressed. */
    private fun problems(): List<String> {
        val c = carrier ?: return listOf(Text.get("dispatch.dialog.noCarrier"))
        val out = ArrayList<String>()
        if (c is Carrier.TaskGroup && c.carryingTradeCargo) out += Text.get("dispatch.dialog.carrierCarryingTrade")
        if (isDirect) {
            val fleet = directFleet!!
            if (!Hauls.nextToPlayer(fleet)) out += Text.get("command.option.handoverTooFar")
            if (manager.activeCount() >= dispatchSettings.maxActive) out += Text.get("command.option.handoverMaxActive")
            if (c is Carrier.TaskGroup && c.trading && !dispatchSettings.useTradingTaskGroups) {
                out += Text.get("command.option.handoverTradingDisabled")
            } else if (!c.isAvailable() && !(c is Carrier.TaskGroup && c.carryingTradeCargo)) {
                out += Text.get("command.option.handoverBusy")
            }
        } else if (orphan == null) {
            (CacheRules.site(player) as? CacheRules.Site.Unavailable)?.let { out += it.reason }
            CacheRules.watched(player)?.let { out += it }
        }
        val selection = state.selection?.takeUnless { it.isEmpty() }
        val market = Markets.byId(state.targetMarketId)
        if (selection == null) out += Text.get("dispatch.dialog.selectCargoFirst")
        if (market == null) out += Text.get("dispatch.dialog.selectTargetFirst")
        doesNotFit()?.let { out += it }
        if (orphan == null && !isDirect) {
            val items = selection?.let { items(it, state.mode) }.orEmpty()
            CacheRules.unaffordable(CacheRules.cost(items), player.cargo, items)?.let { out += it }
        }
        if (selection != null && market != null) {
            val cost = if (isDirect) directInsuranceEstimate(market, selection).toFloat() else tripCost(c, market.primaryEntity, state.mode)
            if (PlayerTreasury.credits() < cost) {
                val key = if (c is Carrier.Courier && c.escortFP > 0) "dispatch.dialog.cannotAffordTripEscort" else "dispatch.dialog.cannotAffordTrip"
                out += Text.format(key, Text.credits(cost))
            }
        }
        if (market != null && market.hasCondition(Conditions.BLOCKADED)) {
            out += Text.format("dispatch.dialog.marketBlockaded", market.name)
        }
        return out
    }

    /** The order as it stands: where the cargo waits and goes, what it costs and brings in, and [problems]. */
    private fun receipt(info: TooltipMakerAPI, problems: List<String>) {
        val faction = Global.getSector().playerFaction
        info.addSectionHeading(Text.get("dispatch.receipt.title"), faction.baseUIColor, faction.darkUIColor, Alignment.MID, 0f)
        val r = orphan
        if (isDirect) {
            info.addPara(Text.get("dispatch.receipt.directHandover"), PARAGRAPH)
        } else if (r != null) {
            manager.daysUntilLooted(r)?.let { Text.para(info, PARAGRAPH, "dispatch.site.lootedIn", Text.days(it)) }
        } else {
            val site = CacheRules.site(player)
            if (site is CacheRules.Site.At) {
                if (site.anchor != null) Text.para(info, PARAGRAPH, "dispatch.dialog.site", CargoSites.where(site.anchor))
                else info.addPara(Text.get("dispatch.dialog.siteInSpace"), PARAGRAPH)
                val lifetime = if (GameMode.isExtended()) dispatchSettings.extendedCacheLifetimeDays else dispatchSettings.cacheLifetimeDays
                if (lifetime > 0f) Text.para(info, LINE, "dispatch.ability.lifetime", Math.round(lifetime))
            }
        }

        val warnings = ArrayList<String>()
        val c = carrier
        val market = Markets.byId(state.targetMarketId)
        val selection = state.selection?.takeUnless { it.isEmpty() }
        if (c != null) {
            if (!isDirect) {
                val delayTarget = (c as? Carrier.Courier)?.origin?.primaryEntity ?: c.fleet
                if (!CommLinks.isInstant(delayTarget)) {
                    val delay = CommLinks.delayDays(delayTarget)
                    warnings += Text.format("dispatch.dialog.offlineWarning", Text.days(delay))
                }
            }
            tooLate(c)?.let { warnings += it }
            if (market?.starSystem != null && CombatReconciler.get().defeatWarningFor(c.fleet.id, market.starSystem.id)) {
                warnings += Text.format("combat.warning.recentDefeat", market.starSystem.nameWithLowercaseTypeShort)
            }
        }
        if (c != null && market != null) {
            val key = if (state.mode == DispatchMode.STORE) "dispatch.receipt.store" else "dispatch.receipt.sell"
            Text.para(info, PARAGRAPH, key, market.name, Text.days(tripDays(c, market.primaryEntity)))
            if (selection != null) {
                if (isDirect) {
                    val ins = directInsuranceEstimate(market, selection)
                    if (ins > 0L) Text.para(info, LINE, "dispatch.dialog.directInsurance", Text.credits(ins.toFloat()))
                } else {
                    Text.para(info, LINE, "dispatch.dialog.tripCost", Text.credits(tripCost(c, market.primaryEntity, state.mode)))
                }
                if (c is Carrier.Courier && c.escortFP > 0) {
                    val escortFee = c.escortFee(pickup, market.primaryEntity)
                    if (escortFee > 0f) {
                        Text.para(info, LINE, "dispatch.dialog.courierEscortFee", c.escortFP, Text.credits(escortFee))
                    }
                }
                val choice = saleEstimate(market)
                if (choice != null) {
                    if (choice.fee > 0f) Text.para(info, LINE, "dispatch.dialog.estimatedFee", Text.credits(choice.fee))
                    Text.para(info, LINE, "dispatch.dialog.estimatedProfit", listOf(Text.credits(choice.estimatedProfit) to netColor(choice.estimatedProfit)))
                } else if (state.mode == DispatchMode.SELL) {
                    warnings += Text.get("dispatch.dialog.targetBuysNothing")
                }
            }
            activeTradeRate(c)?.let { rate ->
                val missed = rate * tripDays(c, market.primaryEntity)
                if (missed > 0f) {
                    Text.para(info, LINE, "dispatch.dialog.opportunityCost", listOf(Text.credits(missed) to Misc.getHighlightColor()))
                }
            }
        }
        if (r == null && !isDirect && selection != null) {
            val cost = CacheRules.cost(items(selection, state.mode))
            if (!cost.isEmpty) Text.para(info, PARAGRAPH, "dispatch.receipt.materials", CacheRules.describe(cost))
        }

        (warnings + problems).forEachIndexed { i, line ->
            info.addPara(line, Misc.getNegativeHighlightColor(), if (i == 0) PARAGRAPH else LINE)
        }
    }

    // --- dispatch ------------------------------------------------------------------------------

    private fun dispatch() {
        val c = carrier ?: return warn("dispatch.dialog.noCarrier")
        when (val check = state.dispatchCheck(::fits)) {
            DispatchCheck.MissingTarget -> warn("dispatch.dialog.selectTargetFirst")
            DispatchCheck.MissingCargo -> warn("dispatch.dialog.selectCargoFirst")
            DispatchCheck.DoesNotFit -> {
                doesNotFit()?.let { dialog.textPanel.addPara(it, Misc.getNegativeHighlightColor()) }
                showOptions()
            }
            is DispatchCheck.Ready -> send(c, check)
        }
    }

    private fun send(c: Carrier, check: DispatchCheck.Ready) {
        val market: MarketAPI = Markets.byId(check.targetMarketId) ?: return warn("dispatch.dialog.selectTargetFirst")
        if (c is Carrier.TaskGroup && c.carryingTradeCargo) return warn("dispatch.dialog.carrierCarryingTrade")
        if (!c.isAvailable()) return warn("dispatch.dialog.carrierGone")
        val items = items(check.selection, check.mode)
        if (items.isEmpty()) return warn("dispatch.dialog.transferFailed")
        val direct = directFleet
        if (direct != null) {
            if (!Hauls.nextToPlayer(direct)) return warn("command.option.handoverTooFar")
            val premium = LootDispatchManager.directPremium(direct, market, items)
            if (PlayerTreasury.creditsLong() < premium) {
                Text.para(dialog.textPanel, "dispatch.dialog.cannotAffordTrip", Text.credits(premium.toFloat()))
                return showOptions()
            }
            val order = manager.bookDirect(items, direct, market.id, check.mode) ?: return warn("dispatch.dialog.transferFailed")
            val launched = if (check.mode == DispatchMode.STORE) "dispatch.dialog.directStore" else "dispatch.dialog.directSell"
            Text.para(dialog.textPanel, launched, c.name, market.name)
            if (order.insurancePaid > 0L) {
                Text.para(dialog.textPanel, "dispatch.dialog.directInsurancePaid", Text.credits(order.insurancePaid.toFloat()))
            }
            leave()
            return
        }
        val cost = c.tripCost(pickup, market.primaryEntity, check.mode, items.values.sum())
        val delayTarget = (c as? Carrier.Courier)?.origin?.primaryEntity ?: c.fleet
        val offline = !CommLinks.isInstant(delayTarget)
        if (!offline && PlayerTreasury.credits() < cost) {
            dialog.textPanel.addPara(Text.format("dispatch.dialog.cannotAffordTrip", Text.credits(cost)), Misc.getNegativeHighlightColor())
            return showOptions()
        }
        val courierOriginId = (c as? Carrier.Courier)?.origin?.id
        val courierFleetId = (c as? Carrier.TaskGroup)?.fleet?.id
        val escortFP = (c as? Carrier.Courier)?.escortFP ?: 0
        val escortFee = (c as? Carrier.Courier)?.escortFee(pickup, market.primaryEntity) ?: 0f
        val booked = if (orphanId == null) {
            // The fleet may have moved, or been seen, since the dialog opened.
            val site = CacheRules.site(player)
            val blocked = (site as? CacheRules.Site.Unavailable)?.reason
                ?: CacheRules.watched(player)
                ?: CacheRules.unaffordable(CacheRules.cost(items), player.cargo, items)
            if (blocked != null) {
                dialog.textPanel.addPara(blocked, Misc.getNegativeHighlightColor())
                return showOptions()
            }
            val anchor = (site as CacheRules.Site.At).anchor
            if (offline) {
                manager.bookOffline(items, anchor, c.kind, courierOriginId, courierFleetId, delayTarget, market.id, check.mode, cost, escortFP, escortFee) != null
            } else {
                manager.book(items, anchor, c, market.id, check.mode, cost) != null
            }
        } else {
            if (offline) {
                manager.reassignOffline(orphanId, c.kind, courierOriginId, courierFleetId, delayTarget, market.id, check.mode, cost, escortFP, escortFee)
            } else {
                manager.reassign(orphanId, c, market.id, check.mode, cost)
            }
        }
        if (!booked) return warn("dispatch.dialog.transferFailed")
        if (offline) {
            Text.para(dialog.textPanel, "dispatch.dialog.queued", market.name, Text.days(CommLinks.delayDays(delayTarget)))
        } else {
            val launched = if (check.mode == DispatchMode.STORE) "dispatch.dialog.launchedStore" else "dispatch.dialog.launched"
            Text.para(dialog.textPanel, launched, c.name, market.name)
        }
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
        if (orphan != null || isDirect) return
        val cost = CacheRules.cost(items)
        val needed = CacheRules.MATERIALS.zip(CacheRules.quantities(cost).toList()).filter { it.second > 0 }
        if (needed.isEmpty()) return
        val faction = Global.getSector().playerFaction
        // Without the "available" column, which would count the cargo about to be dispatched.
        Misc.showCost(
            dialog.textPanel, Text.get("dispatch.dialog.cacheCost"), false, faction.baseUIColor, faction.darkUIColor,
            needed.map { it.first }.toTypedArray(), needed.map { it.second }.toIntArray(),
        )
        CacheRules.unaffordable(cost, player.cargo, items)?.let { dialog.textPanel.addPara(it, Misc.getNegativeHighlightColor()) }
    }

    // --- helpers -------------------------------------------------------------------------------

    private fun leave() {
        val returnFn = back
        if (returnFn != null) {
            returnFn()
        } else {
            dialog.dismiss()
            onLeave?.invoke()
        }
    }

    private fun warn(key: String, refresh: Boolean = true) {
        dialog.textPanel.addPara(Text.get(key), Misc.getNegativeHighlightColor())
        if (refresh) showOptions()
    }

    private fun units(selection: CargoSelection): Int = selection.quantities.values.sum().toInt()

    private fun percent(rate: Float): String = "${Math.round(rate * 100f)}%"

    private fun netColor(net: Float) = if (net >= 0f) Misc.getPositiveHighlightColor() else Misc.getNegativeHighlightColor()

    override fun optionMousedOver(optionText: String?, optionData: Any?) = Unit

    override fun advance(amount: Float) = Unit

    override fun backFromEngagement(battleResult: EngagementResultAPI?) = Unit

    override fun getContext(): Any? = null

    override fun getMemoryMap(): MutableMap<String, MemoryAPI> = mutableMapOf()

    private companion object {
        const val TEXT_PANEL_WIDTH = 230f
        const val CARGO_LINES = 12
        const val LINE = 3f
        const val PARAGRAPH = 10f
    }
}
