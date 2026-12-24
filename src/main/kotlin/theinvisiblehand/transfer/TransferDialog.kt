package theinvisiblehand.transfer

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.BaseCampaignEntityPickerListener
import com.fs.starfarer.api.campaign.CampaignFleetAPI
import com.fs.starfarer.api.campaign.CargoAPI
import com.fs.starfarer.api.campaign.CargoPickerListener
import com.fs.starfarer.api.campaign.CargoStackAPI
import com.fs.starfarer.api.campaign.FleetMemberPickerListener
import com.fs.starfarer.api.campaign.InteractionDialogAPI
import com.fs.starfarer.api.campaign.InteractionDialogPlugin
import com.fs.starfarer.api.campaign.OptionPanelAPI
import com.fs.starfarer.api.campaign.SectorEntityToken
import com.fs.starfarer.api.campaign.StarSystemAPI
import com.fs.starfarer.api.campaign.econ.MarketAPI
import com.fs.starfarer.api.campaign.rules.MemoryAPI
import com.fs.starfarer.api.combat.EngagementResultAPI
import com.fs.starfarer.api.fleet.FleetMemberAPI
import com.fs.starfarer.api.impl.campaign.fleets.RouteLocationCalculator
import com.fs.starfarer.api.impl.campaign.ids.Commodities
import com.fs.starfarer.api.ui.TooltipMakerAPI
import com.fs.starfarer.api.util.Misc
import org.lwjgl.input.Keyboard
import theinvisiblehand.config.ModSettings
import theinvisiblehand.core.dispatch.CargoKey
import theinvisiblehand.core.dispatch.CargoKind
import theinvisiblehand.core.dispatch.CargoRoom
import theinvisiblehand.core.dispatch.DispatchMode
import theinvisiblehand.core.dispatch.DispatchRules
import theinvisiblehand.core.logistics.FuelRangeBlockReason
import theinvisiblehand.core.logistics.PendingIntentKind
import theinvisiblehand.core.transfer.TransferDestination
import theinvisiblehand.core.transfer.TransferLine
import theinvisiblehand.core.transfer.TransferOrder
import theinvisiblehand.core.transfer.TransferShip
import theinvisiblehand.core.transfer.TransferShortfall
import theinvisiblehand.core.transfer.TransferStage
import theinvisiblehand.dispatch.Carrier
import theinvisiblehand.dispatch.DestinationMenu
import theinvisiblehand.dispatch.DestinationQuote
import theinvisiblehand.dispatch.DispatchPricing
import theinvisiblehand.dispatch.DispatchText
import theinvisiblehand.game.CargoRules
import theinvisiblehand.game.CommLinks
import theinvisiblehand.game.Markets
import theinvisiblehand.game.PlayerTreasury
import theinvisiblehand.game.StarsectorTradeMarkets
import theinvisiblehand.game.TravelTime
import theinvisiblehand.logistics.HandoverDialog
import theinvisiblehand.logistics.Logistics
import theinvisiblehand.logistics.Stockpiles
import theinvisiblehand.procurement.Counts
import theinvisiblehand.text.Text
import kotlin.math.ceil
import theinvisiblehand.ui.UiSounds

/**
 * The storage transfer menu of one task group: the source storage, the goods and ships to move (the game's
 * own cargo and ship pickers), where they go, and Confirm with the trips and days in its tooltip. For a
 * group already on a transfer it shows the transfer and lets the player call it off. [back] returns to the
 * menu this one came from; [done] runs instead once a transfer was placed or called off. [initialSource] is a
 * storage the player already chose in the storage overview.
 */
class TransferDialog(
    private val fleet: CampaignFleetAPI,
    private val back: () -> Unit,
    private val done: () -> Unit = back,
    private val initialSource: MarketAPI? = null,
) : InteractionDialogPlugin {

    private enum class Option { SOURCE, GOODS, SHIPS, EVERYTHING, DESTINATION, TO_PLAYER, TO_STOCKPILE, CONFIRM, CANCEL_ORDER, HANDOVER, BACK }

    private data class PickStockpile(val marketId: String)

    private lateinit var dialog: InteractionDialogAPI
    private lateinit var destinations: DestinationMenu
    private val manager get() = TransferManager.get()

    private var source: MarketAPI? = null
    private var goods: Map<CargoKey, Float> = emptyMap()
    private var ships: List<FleetMemberAPI> = emptyList()
    private var destination: TransferDestination? = null
    private var destinationMarket: MarketAPI? = null

    override fun init(dialog: InteractionDialogAPI) {
        this.dialog = dialog
        destinations = DestinationMenu(dialog, Destinations())
        if (manager.orderOf(fleet.id) != null) return showExisting()
        if (!Logistics.isFree(fleet)) {
            dialog.textPanel.addPara(Text.get("xfer.dialog.busy"), Misc.getNegativeHighlightColor())
            return showBackOnly()
        }
        restore()
        if (source == null) dialog.textPanel.addPara(Text.get("xfer.dialog.intro"))
        initialSource?.let { setSource(it) } ?: showMenu()
    }

    /** Picks up a transfer the player left unfinished, as far as its storages and ships are still there. */
    private fun restore() {
        val draft = manager.transferDraft(fleet.id) ?: return
        val market = Markets.byId(draft.sourceId)?.takeIf { Misc.playerHasStorageAccess(it) } ?: return
        source = market
        goods = draft.goods
        ships = storedShips(market).filter { it.id in draft.shipIds }
        destination = draft.destination
        destinationMarket = Markets.byId(draft.destinationMarketId)
    }

    /** Leaves the menu, keeping what was picked for the next time. */
    private fun leave() {
        manager.keepTransferDraft(fleet.id, TransferDraft(source?.id, goods, ships.map { it.id }, destination, destinationMarket?.id))
        back()
    }

    override fun optionSelected(optionText: String?, optionData: Any?) {
        if (destinations.handle(optionData)) return
        when (optionData) {
            Option.SOURCE -> pickSource()
            Option.GOODS -> pickGoods()
            Option.SHIPS -> pickShips()
            Option.EVERYTHING -> takeEverything()
            Option.DESTINATION -> destinations.show()
            Option.TO_PLAYER -> setDestination(TransferDestination.PLAYER, null)
            Option.TO_STOCKPILE -> showStockpiles()
            is PickStockpile -> Markets.byId(optionData.marketId)?.let { setDestination(TransferDestination.STOCKPILE, it) } ?: showMenu()
            Option.CONFIRM -> confirm()
            Option.CANCEL_ORDER -> {
                val order = manager.orderOf(fleet.id)
                when (val result = order?.let { manager.cancelOrQueue(it.id) }) {
                    is TransferManager.CommandResult.Queued ->
                        Text.para(dialog.textPanel, "xfer.dialog.cancelQueued", Text.days(result.delayDays))
                    TransferManager.CommandResult.Applied ->
                        dialog.textPanel.addPara(Text.get("xfer.dialog.cancelled"))
                    else -> dialog.textPanel.addPara(Text.get("xfer.dialog.cancelled"))
                }
                done()
            }
            Option.HANDOVER -> {
                val order = manager.orderOf(fleet.id) ?: return back()
                val handover = HandoverDialog(manager.handover(order.id), back = back)
                dialog.plugin = handover
                handover.init(dialog)
            }
            Option.BACK -> if (manager.orderOf(fleet.id) == null && Logistics.isFree(fleet)) leave() else back()
        }
    }

    // --- a new transfer ------------------------------------------------------------------------

    private fun storageCargo(market: MarketAPI?): CargoAPI? = market?.let { Misc.getStorageCargo(it) }

    private fun storedShips(market: MarketAPI?): List<FleetMemberAPI> = storageCargo(market)?.mothballedShips?.membersListCopy.orEmpty()

    private fun storedGoods(market: MarketAPI?): Map<CargoKey, Float> = storageCargo(market)?.let { CargoRules.quantities(it) }.orEmpty()

    private fun showMenu() {
        val options = dialog.optionPanel
        options.clearOptions()
        val src = source
        if (src == null) {
            options.addOption(Text.get("xfer.dialog.option.sourceNone"), Option.SOURCE, Text.get("xfer.dialog.option.sourceTip"))
        } else {
            options.addOption(Text.format("xfer.dialog.option.source", src.name), Option.SOURCE, Text.get("xfer.dialog.option.sourceTip"))
        }

        val inStorage = storedGoods(src)
        val goodsLabel = if (goods.isEmpty()) Text.get("xfer.dialog.option.goodsNone") else Text.format("xfer.dialog.option.goods", Counts.units(units(goods)))
        options.addOption(goodsLabel, Option.GOODS, Text.get("xfer.dialog.option.goodsTip"))
        if (inStorage.isEmpty()) disable(Option.GOODS, if (src == null) "xfer.dialog.problem.noSource" else "xfer.dialog.option.goodsNoneThere")

        val shipsInStorage = storedShips(src)
        val shipsLabel = if (ships.isEmpty()) Text.get("xfer.dialog.option.shipsNone") else Text.format("xfer.dialog.option.ships", Counts.ships(ships.size))
        options.addOption(shipsLabel, Option.SHIPS, Text.get("xfer.dialog.option.shipsTip"))
        if (shipsInStorage.isEmpty()) disable(Option.SHIPS, if (src == null) "xfer.dialog.problem.noSource" else "xfer.dialog.option.shipsNoneThere")

        options.addOption(Text.get("xfer.dialog.option.everything"), Option.EVERYTHING, Text.get("xfer.dialog.option.everythingTip"))
        if (inStorage.isEmpty() && shipsInStorage.isEmpty()) disable(Option.EVERYTHING, if (src == null) "xfer.dialog.problem.noSource" else "xfer.dialog.option.nothingThere")

        options.addOption(destinationLabel(), Option.DESTINATION, Text.get("xfer.dialog.option.destinationTip"))

        val problems = problems()
        options.addOption(Text.get("xfer.dialog.option.confirm"), Option.CONFIRM)
        options.addOptionTooltipAppender(Option.CONFIRM) { info, _ -> receipt(info, problems) }
        if (problems.isNotEmpty()) options.setEnabled(Option.CONFIRM, false)
        options.setShortcut(Option.CONFIRM, Keyboard.KEY_RETURN, false, false, false, false)

        options.addOption(Text.get("xfer.dialog.option.back"), Option.BACK)
        options.setShortcut(Option.BACK, Keyboard.KEY_ESCAPE, false, false, false, true)
    }

    private fun destinationLabel(): String = when (destination) {
        null -> Text.get("xfer.dialog.option.destinationNone")
        TransferDestination.PLAYER -> Text.get("xfer.dialog.option.toPlayer")
        TransferDestination.STORAGE -> Text.format("xfer.dialog.option.toStorage", destinationMarket?.name ?: "?")
        TransferDestination.SELL -> Text.format("xfer.dialog.option.toMarket", destinationMarket?.name ?: "?")
        TransferDestination.STOCKPILE -> Text.format("xfer.dialog.option.toStockpileSet", destinationMarket?.name ?: "?")
    }

    private fun units(items: Map<CargoKey, Float>): Int = items.values.sum().toInt()

    /** Greys [option] out with the reason in its tooltip. */
    private fun disable(option: Option, reasonKey: String) {
        dialog.optionPanel.setEnabled(option, false)
        dialog.optionPanel.setTooltip(option, Text.get(reasonKey))
    }

    // --- the source ----------------------------------------------------------------------------

    private fun pickSource() {
        val window = StorageWindow(onPick = { setSource(it) }, onClose = { showMenu() }, days = StorageWindow.daysFrom(fleet), confirmKey = "xfer.storages.select")
        if (window.isEmpty) {
            dialog.textPanel.addPara(Text.get("xfer.dialog.noSource"), Misc.getNegativeHighlightColor())
            return showMenu()
        }
        dialog.showCustomDialog(window.width, window.height, window)
    }

    private fun setSource(market: MarketAPI) {
        if (market != source) {
            goods = emptyMap()
            ships = emptyList()
            if (destination == TransferDestination.STORAGE && destinationMarket == market) {
                destination = null
                destinationMarket = null
            }
        }
        source = market
        Text.para(dialog.textPanel, "xfer.dialog.sourceSet", market.name, Counts.units(units(storedGoods(market))), Counts.ships(storedShips(market).size))
        showMenu()
    }

    // --- what to move --------------------------------------------------------------------------

    private fun pickGoods() {
        val stored = storedGoods(source)
        if (stored.isEmpty()) return showMenu()
        val offer = Global.getFactory().createCargo(true)
        for ((key, quantity) in stored) offer.addItems(CargoRules.itemType(key.kind), CargoRules.itemData(key), quantity)
        offer.sort()
        val room = Logistics.roomFor(fleet)
        val settings = Global.getSettings()
        dialog.showCargoPickerDialog(
            Text.get("xfer.dialog.goodsPicker.title"),
            Text.get("xfer.dialog.goodsPicker.confirm"),
            Text.get("xfer.dialog.goodsPicker.cancel"),
            false,
            PICKER_TEXT_WIDTH,
            settings.screenWidth * 0.75f,
            settings.screenHeight * 0.8f,
            offer,
            object : CargoPickerListener {
                override fun pickedCargo(cargo: CargoAPI) {
                    UiSounds.confirm()
                    goods = CargoRules.quantities(cargo)
                    listGoods()
                    showMenu()
                }

                override fun cancelledCargoSelection() = showMenu()

                override fun recreateTextPanel(
                    panel: TooltipMakerAPI,
                    cargo: CargoAPI,
                    pickedUp: CargoStackAPI?,
                    pickedUpFromSource: Boolean,
                    combined: CargoAPI,
                ) {
                    val load = CargoRoom(combined.spaceUsed, combined.fuel, combined.totalPersonnel.toFloat())
                    Text.para(panel, 0f, "xfer.dialog.goodsPicker.room", DispatchText.room(room))
                    if (destination == TransferDestination.PLAYER) {
                        val fits = room.holds(load)
                        panel.addPara(
                            Text.get(if (fits) "xfer.dialog.goodsPicker.oneTrip" else "xfer.dialog.goodsPicker.tooMuch"),
                            if (fits) Misc.getGrayColor() else Misc.getNegativeHighlightColor(), PARAGRAPH,
                        )
                    } else {
                        Text.para(panel, PARAGRAPH, "xfer.dialog.goodsPicker.trips", tripsFor(load, room))
                    }
                }
            },
        )
    }

    /** Trips needed for [load] with [room] free each time, by the fullest of hold, tanks and berths. */
    private fun tripsFor(load: CargoRoom, room: CargoRoom): Int {
        fun need(amount: Float, free: Float): Int = if (amount <= 0f) 0 else if (free <= 0f) Int.MAX_VALUE else ceil(amount / free).toInt()
        val trips = maxOf(need(load.cargo, room.cargo), need(load.fuel, room.fuel), need(load.personnel, room.personnel))
        return trips.coerceIn(1, MAX_TRIPS)
    }

    private fun listGoods() {
        if (goods.isEmpty()) {
            dialog.textPanel.addPara(Text.get("xfer.dialog.goodsCleared"))
            return
        }
        val info = dialog.textPanel.beginTooltip()
        info.addPara(Text.get("xfer.dialog.goodsTitle"), Misc.getHighlightColor(), 0f)
        for ((key, quantity) in goods.entries.take(LIST_LINES)) {
            Text.para(info, 2f, "xfer.dialog.goodsLine", DispatchPricing.displayName(key), Misc.getWithDGS(quantity))
        }
        if (goods.size > LIST_LINES) Text.para(info, 2f, "xfer.dialog.more", goods.size - LIST_LINES)
        dialog.textPanel.addTooltip()
    }

    private fun pickShips() {
        val pool = storedShips(source)
        if (pool.isEmpty()) return showMenu()
        // A picker narrower than a few icons wraps its title and puts its buttons over the ships.
        val columns = pool.size.coerceIn(MIN_SHIP_COLUMNS, SHIP_COLUMNS)
        val rows = (pool.size + columns - 1) / columns
        dialog.showFleetMemberPickerDialog(
            Text.get("xfer.dialog.shipsPicker.title"),
            Text.get("xfer.dialog.goodsPicker.confirm"),
            Text.get("xfer.dialog.goodsPicker.cancel"),
            minOf(rows, SHIP_ROWS), columns, SHIP_ICON, true, true, pool,
            object : FleetMemberPickerListener {
                override fun pickedFleetMembers(members: List<FleetMemberAPI>) {
                    UiSounds.confirm()
                    ships = members.toList()
                    listShips()
                    showMenu()
                }

                override fun cancelledFleetMemberPicking() = showMenu()
            },
        )
    }

    private fun listShips() {
        if (ships.isEmpty()) {
            dialog.textPanel.addPara(Text.get("xfer.dialog.shipsCleared"))
            return
        }
        val info = dialog.textPanel.beginTooltip()
        info.addPara(Text.get("xfer.dialog.shipsTitle"), Misc.getHighlightColor(), 0f)
        for (member in ships.take(LIST_LINES)) info.addPara(TransferText.shipLabel(member), 2f)
        if (ships.size > LIST_LINES) Text.para(info, 2f, "xfer.dialog.more", ships.size - LIST_LINES)
        dialog.textPanel.addTooltip()
    }

    private fun takeEverything() {
        goods = storedGoods(source)
        ships = storedShips(source)
        Text.para(dialog.textPanel, "xfer.dialog.everything", Counts.units(units(goods)), Counts.ships(ships.size))
        showMenu()
    }

    // --- where it goes -------------------------------------------------------------------------

    private fun setDestination(mode: TransferDestination, market: MarketAPI?) {
        destination = mode
        destinationMarket = market
        val text = dialog.textPanel
        when (mode) {
            TransferDestination.PLAYER -> text.addPara(Text.get("xfer.dialog.destinationPlayer"))
            TransferDestination.STORAGE -> Text.para(text, "xfer.dialog.destinationStorage", market?.name ?: "?")
            TransferDestination.SELL -> Text.para(text, "xfer.dialog.destinationMarket", market?.name ?: "?")
            TransferDestination.STOCKPILE -> {
                Text.para(text, "xfer.dialog.destinationStockpile", market?.name ?: "?")
                if (market != null && Stockpiles.needsShortageWarning(market)) {
                    Text.para(text, "xfer.dialog.stockpileUnused", market.name, highlight = Misc.getNegativeHighlightColor())
                }
            }
        }
        showMenu()
    }

    /** Why the cargo cannot go into a stockpile, or null. */
    private fun stockpileBlocked(): String? = when {
        Stockpiles.markets().isEmpty() -> Text.get("xfer.dialog.option.toStockpileNone")
        ships.isNotEmpty() || goods.keys.any { !Stockpiles.accepts(it) } -> Text.get("xfer.dialog.problem.stockpileGoods")
        else -> null
    }

    /** The player's colonies with a stockpile, as options with the days to each: there are rarely many. */
    private fun showStockpiles() {
        val options = dialog.optionPanel
        options.clearOptions()
        for (market in Stockpiles.markets().take(MAX_STOCKPILES)) {
            val option = PickStockpile(market.id)
            options.addOption(Text.format("xfer.dialog.option.stockpileAt", market.name, Counts.days(daysVia(market.primaryEntity))), option)
            if (Stockpiles.needsShortageWarning(market)) options.setTooltip(option, Text.format("xfer.dialog.stockpileUnused", market.name))
        }
        options.addOption(Text.get("xfer.dialog.option.back"), Option.DESTINATION)
        options.setShortcut(Option.DESTINATION, Keyboard.KEY_ESCAPE, false, false, false, true)
    }

    /** Why a sale cannot take the cargo as picked, or null. */
    private fun saleBlocked(): String? = when {
        ships.isNotEmpty() -> Text.get("xfer.dialog.problem.saleShips")
        goods.keys.any { !saleRules().allows(it, DispatchMode.SELL) } -> Text.get("xfer.dialog.problem.saleProtected")
        else -> null
    }

    private fun saleRules() = DispatchRules(ModSettings.current.dispatch.protectedCommodities)

    /** Days from the group to the source and on to [target]. */
    private fun daysVia(target: SectorEntityToken): Float {
        val scale = TravelTime.scale(fleet)
        val from = source?.primaryEntity ?: return RouteLocationCalculator.getTravelDays(fleet, target) * scale
        return (RouteLocationCalculator.getTravelDays(fleet, from) + RouteLocationCalculator.getTravelDays(from, target)) * scale
    }

    /** Markets for the destination submenu, with "bring it to me" ahead of them. */
    private inner class Destinations : DestinationMenu.Source {
        override val costKey = "dispatch.dialog.tripCost"

        override fun leadingOptions(options: OptionPanelAPI) {
            options.addOption(Text.get("xfer.dialog.option.deliverToMe"), Option.TO_PLAYER, Text.get("xfer.dialog.option.deliverToMeTip"))
            val blocked = stockpileBlocked()
            options.addOption(Text.get("xfer.dialog.option.toStockpile"), Option.TO_STOCKPILE, blocked ?: TransferText.stockpileTip("xfer.dialog.option.toStockpileTip"))
            if (blocked != null) options.setEnabled(Option.TO_STOCKPILE, false)
        }

        override fun quotes(mode: DispatchMode): List<DestinationQuote> {
            val src = source ?: return emptyList()
            return when (mode) {
                DispatchMode.STORE -> DispatchPricing.storageMarkets()
                    .filter { it.id != src.id && it.primaryEntity != null }
                    .map { DestinationQuote(it, daysVia(it.primaryEntity), 0f, null) }
                DispatchMode.SELL -> {
                    if (goods.isEmpty() || saleBlocked() != null) return emptyList()
                    DispatchPricing.rankMarkets(Carrier.TaskGroup(fleet), src.primaryEntity, goods).mapNotNull { choice ->
                        Markets.byId(choice.marketId)?.takeIf { it.primaryEntity != null }
                            ?.let { DestinationQuote(it, daysVia(it.primaryEntity), choice.travelCost, choice.estimatedProfit) }
                    }
                }
            }
        }

        override fun saleUnknown(): String? = if (goods.isEmpty() && ships.isEmpty()) Text.get("xfer.dialog.problem.empty") else null

        override fun noneLeft(mode: DispatchMode): String? = when (mode) {
            DispatchMode.SELL -> saleBlocked() ?: if (source == null) Text.get("xfer.dialog.problem.noSource") else null
            DispatchMode.STORE -> if (source == null) Text.get("xfer.dialog.problem.noSource") else Text.get("xfer.dialog.noOtherStorage")
        }

        override fun notes(mode: DispatchMode): List<String> =
            listOf(Text.get(if (mode == DispatchMode.STORE) "xfer.dialog.storeNote" else "xfer.dialog.sellNote"))

        override fun chosen(mode: DispatchMode, market: MarketAPI) =
            setDestination(if (mode == DispatchMode.STORE) TransferDestination.STORAGE else TransferDestination.SELL, market)

        override fun back() = showMenu()
    }

    // --- confirm -------------------------------------------------------------------------------

    private fun requestedFuelAmount(): Float =
        goods.entries.filter { it.key.kind == CargoKind.COMMODITY && it.key.id == Commodities.FUEL }
            .sumOf { it.value.toDouble() }.toFloat()

    private fun problems(): List<String> {
        val out = ArrayList<String>()
        val src = source
        if (src == null) out += Text.get("xfer.dialog.problem.noSource")
        if (goods.isEmpty() && ships.isEmpty()) out += Text.get("xfer.dialog.problem.empty")
        when (destination) {
            null -> out += Text.get("xfer.dialog.problem.noDestination")
            TransferDestination.STORAGE -> {
                val market = destinationMarket
                if (market == null || !Misc.playerHasStorageAccess(market)) out += Text.get("xfer.dialog.problem.noStorage")
                if (market != null && market == src) out += Text.get("xfer.dialog.problem.sameStorage")
            }
            TransferDestination.SELL -> saleBlocked()?.let { out += it }
            TransferDestination.PLAYER -> {
                val quote = CommLinks.handoverQuote(fleet)
                if (quote.fee > 0L && PlayerTreasury.credits() < quote.fee.toFloat()) {
                    out += Text.format("handover.problem.cannotAffordFee", Text.credits(quote.fee.toFloat()))
                }
                val fuelReq = requestedFuelAmount()
                if (fuelReq > 0f) {
                    val (range, nearestPort) = manager.evaluateFuelRange(fleet, src, emptyList(), lines(), transferShips())
                    if (!range.safe) {
                        val portName = nearestPort?.name ?: Text.get("handover.fuel.nearestStorageFallback")
                        out += if (range.reason == FuelRangeBlockReason.NO_RELIABLE_SUPPLY) {
                            Text.format("handover.fuel.noReliableSupply", portName)
                        } else {
                            Text.format("handover.fuel.exceedsRange", Math.round(range.maxDeliverableFuel), portName)
                        }
                    }
                }
            }
            TransferDestination.STOCKPILE -> {
                if (Stockpiles.market(destinationMarket?.id) == null) out += Text.get("xfer.dialog.problem.noStockpile")
                if (ships.isNotEmpty() || goods.keys.any { !Stockpiles.accepts(it) }) out += Text.get("xfer.dialog.problem.stockpileGoods")
            }
        }
        return out
    }

    private fun lines(): List<TransferLine> = goods.map { (key, quantity) -> TransferLine(key.kind, key.id, key.data, DispatchPricing.displayName(key), quantity) }

    private fun transferShips(): List<TransferShip> = ships.map { TransferShip(it.id, TransferText.shipLabel(it), it.fuelUse) }

    /** Trips the cargo takes and what the one trip to the player leaves behind, worked out as the order will. */
    private class Preview(val trips: Int, val leftBehind: List<String>)

    private fun preview(to: TransferDestination): Preview {
        val src = source ?: return Preview(1, emptyList())
        val order = TransferOrder("preview", fleet.id, 0L, src.id, lines(), emptyList()).apply { destination = to }
        val stock = goods.toMutableMap()
        val room = Logistics.roomFor(fleet)
        var trips = 0
        while (order.hasMoreToMove() && trips < MAX_TRIPS) {
            val loaded = order.loadTrip({ stock[it] ?: 0f }, room) { CargoRules.load(mapOf(it to 1f)) }
            if (loaded.isEmpty()) break
            for ((key, quantity) in loaded) stock[key] = (stock[key] ?: 0f) - quantity
            order.manifest.clear()
            trips++
        }
        val left = order.lines.filter { it.shortfall == TransferShortfall.NO_ROOM || it.remaining > 0f }.map { it.name }
        return Preview(maxOf(trips, 1), left)
    }

    private fun receipt(info: TooltipMakerAPI, problems: List<String>) {
        val bad = Misc.getNegativeHighlightColor()
        val from = source?.primaryEntity
        val to = destination
        val target = when (to) {
            TransferDestination.PLAYER -> Global.getSector().playerFleet
            TransferDestination.STORAGE, TransferDestination.SELL, TransferDestination.STOCKPILE -> destinationMarket?.primaryEntity
            null -> null
        }
        if (problems.isEmpty() && from != null && to != null && target != null) {
            val p = preview(to)
            val scale = TravelTime.scale(fleet)
            val toSource = RouteLocationCalculator.getTravelDays(fleet, from) * scale
            val leg = RouteLocationCalculator.getTravelDays(from, target) * scale
            Text.para(info, 0f, "xfer.dialog.receipt.load", source?.name ?: "?", Counts.units(units(goods)), Counts.ships(ships.size))
            Text.para(info, LINE, "xfer.dialog.receipt.firstDelivery", Counts.days(toSource + leg))
            if (p.trips > 1) Text.para(info, LINE, "xfer.dialog.receipt.allMoved", Counts.days(toSource + leg + (p.trips - 1) * 2f * leg), p.trips)
            val fuel = ships.sumOf { it.fuelUse.toDouble() }.toFloat() * Misc.getDistanceLY(from, target)
            // Within one system the towed ships burn nothing worth a line.
            if (Math.round(fuel) > 0) {
                val price = StarsectorTradeMarkets.forFaction(Global.getSector().playerFaction).unitCosts().fuel
                Text.para(info, PARAGRAPH, "xfer.dialog.receipt.tow", Math.round(fuel), Text.credits(fuel * price))
            }
            if (to == TransferDestination.SELL) {
                Destinations().quotes(DispatchMode.SELL).firstOrNull { it.market == destinationMarket }?.net?.let {
                    Text.para(info, LINE, "xfer.dialog.receipt.sale", Text.credits(it))
                }
            }
            if (to == TransferDestination.STOCKPILE && destinationMarket?.let(Stockpiles::usesLtv) == false) {
                info.addPara(Text.get("xfer.dialog.receipt.stockpile"), LINE)
            }
            if (to == TransferDestination.PLAYER) {
                val quote = CommLinks.handoverQuote(fleet)
                if (quote.isLocal) {
                    info.addPara(Text.get("handover.receipt.freeLocal"), Misc.getGrayColor(), LINE)
                } else {
                    Text.para(info, LINE, "handover.receipt.fee", Text.credits(quote.fee.toFloat()), Text.days(quote.followDays))
                }
                val fuelReq = requestedFuelAmount()
                if (fuelReq > 0f) {
                    val (range, _) = manager.evaluateFuelRange(fleet, source, emptyList(), lines(), transferShips())
                    if (range.safe && range.requiredReserveFuel > 0f) {
                        Text.para(info, LINE, "handover.fuel.maxSafe", Math.round(range.maxDeliverableFuel))
                    }
                }
            }
            for (name in p.leftBehind.take(LIST_LINES)) Text.para(info, LINE, "xfer.dialog.receipt.leftBehind", name, highlight = bad)
            info.addPara(Text.get("xfer.dialog.receipt.onArrival"), Misc.getGrayColor(), PARAGRAPH)
        }
        for ((i, problem) in problems.withIndex()) info.addPara(problem, bad, if (i == 0) 0f else LINE)
    }

    private fun confirm() {
        val src = source ?: return showMenu()
        val to = destination ?: return showMenu()
        if (problems().isNotEmpty()) return showMenu()
        val quote = if (to == TransferDestination.PLAYER) CommLinks.handoverQuote(fleet) else null
        val order = manager.place(fleet, src, lines(), transferShips(), to, destinationMarket?.id, handoverFee = quote?.fee ?: 0L)
        if (order == null) {
            dialog.textPanel.addPara(Text.format("handover.problem.cannotAffordFee", Text.credits((quote?.fee ?: 0L).toFloat())), Misc.getNegativeHighlightColor())
            return showMenu()
        }
        manager.keepTransferDraft(fleet.id, null)
        val text = dialog.textPanel
        when {
            order.pendingIntent?.kind == PendingIntentKind.START_ORDER ->
                Text.para(text, "xfer.dialog.placedQueued", Text.days(CommLinks.delayDays(fleet)))
            order.stage == TransferStage.WAITING_FOR_GROUP ->
                text.addPara(Text.get("xfer.dialog.placedWaiting"))
            else -> Text.para(text, "xfer.dialog.placed", src.name)
        }
        done()
    }

    // --- a transfer already running ------------------------------------------------------------

    private fun showExisting() {
        val order = manager.orderOf(fleet.id) ?: return showBackOnly()
        val text = dialog.textPanel
        Text.para(text, "xfer.dialog.existing", Markets.byId(order.sourceMarketId)?.name ?: order.sourceMarketId)
        manager.standing(order.standingId)?.let { Text.para(text, "xfer.dialog.existingStanding", StandingText.title(it)) }
        for (line in order.lines.take(LIST_LINES)) Text.para(text, "xfer.dialog.existingLine", line.name, Misc.getWithDGS(line.taken), Misc.getWithDGS(line.wanted))
        if (order.lines.size > LIST_LINES) Text.para(text, "xfer.dialog.more", order.lines.size - LIST_LINES)
        if (order.ships.isNotEmpty()) Text.para(text, "xfer.dialog.existingShips", Counts.ships(order.ships.size))
        val options = dialog.optionPanel
        options.clearOptions()
        // Nexerelin's command menu also works from afar; goods change hands only next to the player.
        if (manager.handover(order.id).haul() != null) options.addOption(Text.get("xfer.handover.option.open"), Option.HANDOVER)
        if (order.stage == TransferStage.WAITING_FOR_GROUP || order.stage == TransferStage.PICKING_UP || order.stage == TransferStage.DELIVERING) {
            options.addOption(Text.get("xfer.dialog.option.cancelOrder"), Option.CANCEL_ORDER, Text.get("xfer.dialog.option.cancelOrderTip"))
            options.addOptionConfirmation(
                Option.CANCEL_ORDER, Text.get("xfer.intel.cancelConfirm"), Text.get("xfer.dialog.option.cancelYes"), Text.get("xfer.dialog.option.back"),
            )
        }
        options.addOption(Text.get("xfer.dialog.option.back"), Option.BACK)
        options.setShortcut(Option.BACK, Keyboard.KEY_ESCAPE, false, false, false, true)
    }

    private fun showBackOnly() {
        val options = dialog.optionPanel
        options.clearOptions()
        options.addOption(Text.get("xfer.dialog.option.back"), Option.BACK)
        options.setShortcut(Option.BACK, Keyboard.KEY_ESCAPE, false, false, false, true)
    }

    override fun optionMousedOver(optionText: String?, optionData: Any?) = Unit

    override fun advance(amount: Float) = Unit

    override fun backFromEngagement(battleResult: EngagementResultAPI?) = Unit

    override fun getContext(): Any? = null

    override fun getMemoryMap(): MutableMap<String, MemoryAPI> = mutableMapOf()

    private companion object {
        const val LINE = 3f
        const val PARAGRAPH = 10f
        const val LIST_LINES = 12
        const val MAX_TRIPS = 99
        const val PICKER_TEXT_WIDTH = 320f
        const val SHIP_COLUMNS = 8
        const val MIN_SHIP_COLUMNS = 5
        const val SHIP_ROWS = 4
        const val SHIP_ICON = 80f
        const val MAX_STOCKPILES = 8
    }
}
