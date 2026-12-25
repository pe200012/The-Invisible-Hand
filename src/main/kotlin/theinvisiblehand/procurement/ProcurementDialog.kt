package theinvisiblehand.procurement

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.CampaignFleetAPI
import com.fs.starfarer.api.campaign.InteractionDialogAPI
import com.fs.starfarer.api.campaign.InteractionDialogPlugin
import com.fs.starfarer.api.campaign.econ.MarketAPI
import com.fs.starfarer.api.campaign.rules.MemoryAPI
import com.fs.starfarer.api.combat.EngagementResultAPI
import com.fs.starfarer.api.impl.campaign.CoreCampaignPluginImpl
import com.fs.starfarer.api.impl.campaign.fleets.RouteLocationCalculator
import com.fs.starfarer.api.impl.campaign.ids.Commodities
import com.fs.starfarer.api.ui.TooltipMakerAPI
import com.fs.starfarer.api.util.Misc
import org.lwjgl.input.Keyboard
import theinvisiblehand.autotrade.AutoTradeManager
import theinvisiblehand.config.ModSettings
import theinvisiblehand.core.dispatch.CargoKind
import theinvisiblehand.core.logistics.FuelRangeBlockReason
import theinvisiblehand.core.logistics.PendingIntentKind
import theinvisiblehand.core.procurement.Cart
import theinvisiblehand.core.procurement.Delivery
import theinvisiblehand.core.procurement.NearMissReason
import theinvisiblehand.core.procurement.OrderLine
import theinvisiblehand.core.procurement.OrderStage
import theinvisiblehand.core.procurement.PlannedRoute
import theinvisiblehand.core.procurement.WishQueryBudget
import theinvisiblehand.core.procurement.WishState
import theinvisiblehand.core.procurement.WishlistRules
import theinvisiblehand.dispatch.DispatchPricing
import theinvisiblehand.game.BalancePolicy
import theinvisiblehand.game.CampaignClock
import theinvisiblehand.game.CommLinks
import theinvisiblehand.game.GameMode
import theinvisiblehand.game.Markets
import theinvisiblehand.game.PlayerTreasury
import theinvisiblehand.game.TravelTime
import theinvisiblehand.logistics.HandoverDialog
import theinvisiblehand.logistics.Logistics
import theinvisiblehand.text.Text
import theinvisiblehand.transfer.StorageWindow

/**
 * The procurement order menu of one task group: the goods (opening [ProcurementWindow]), where they go,
 * and Confirm with the planned route in its tooltip. For a group already on an order it shows the order
 * and lets the player call the purchases off. [back] returns to the menu this one came from; [done] runs
 * instead once an order was placed or stopped.
 */
class ProcurementDialog(
    private val fleet: CampaignFleetAPI,
    private val back: () -> Unit,
    private val done: () -> Unit = back,
) : InteractionDialogPlugin {

    private enum class Option {
        GOODS, DESTINATION, CONFIRM, BACK, MENU, TO_PLAYER, TO_NEAREST, TO_PICK, CANCEL_ORDER, HANDOVER,
        WISHES, WISH_CREATE_FROM_CART, WISH_ADD_STATIC,
    }

    private lateinit var dialog: InteractionDialogAPI
    private val manager get() = ProcurementManager.get()
    private var listing: StockListing? = null
    private var cart = Cart()
    private var allowBlackMarkets = false
    private var delivery = Delivery.PLAYER
    private var storageMarketId: String? = null

    /** The route for the cart and destination as they are now; null while the cart is empty. */
    private var route: PlannedRoute? = null

    override fun init(dialog: InteractionDialogAPI) {
        this.dialog = dialog
        val existing = manager.orderOf(fleet.id)
        if (existing != null) return showExisting()
        if (!Logistics.isFree(fleet)) {
            dialog.textPanel.addPara(Text.get("proc.dialog.busy"), Misc.getNegativeHighlightColor())
            return showBackOnly()
        }
        val kept = manager.draft(fleet.id)
        if (kept == null) dialog.textPanel.addPara(Text.get("proc.dialog.intro"))
        if (kept != null) {
            // Actively prune unauthorized/stale snapshots before validating any cached draft or black-market table (M19).
            if (BalancePolicy.rareIntelGating()) Stock.pruneAllInvalidIntel(manager.portIntel())
            val curIntelVer = manager.portIntel().version
            val curDigest = Stock.accessDigest(allowBlackMarkets = true)
            val draftValid = kept.listing != null &&
                CampaignClock.daysSince(kept.at) < 1f &&
                kept.intelVersion == curIntelVer &&
                kept.accessDigest == curDigest
            val stock = if (draftValid) kept.listing!! else Stock.scan(fleet)
            allowBlackMarkets = kept.allowBlackMarkets
            val onSale = stock.catalog(allowBlackMarkets).entries.map { it.lineId }.toSet()
            val maxById = stock.catalog(allowBlackMarkets).entries.associate { it.lineId to if (stock.catalog(allowBlackMarkets).ships.containsKey(it.lineId)) 1 else it.stock }
            listing = stock
            cart = Cart(kept.cart.lines().filter { it.first in onSale }.associate { (id, qty) -> id to minOf(qty, maxById[id] ?: 0) }.filterValues { it > 0 })
            delivery = kept.delivery
            storageMarketId = kept.storageMarketId
            replan()
        }
        showMenu()
    }

    override fun optionSelected(optionText: String?, optionData: Any?) {
        when (optionData) {
            Option.GOODS -> openWindow()
            Option.DESTINATION -> showDestinations()
            Option.TO_PLAYER -> setDestination(Delivery.PLAYER, null)
            Option.TO_NEAREST -> nearestStorage()?.let { setDestination(Delivery.STORAGE, it.market.id) } ?: showMenu()
            Option.TO_PICK -> pickStorage()
            Option.MENU -> showMenu()
            Option.CONFIRM -> confirm()
            Option.CANCEL_ORDER -> {
                val order = manager.orderOf(fleet.id)
                when (val result = order?.let { manager.cancelOrQueue(it.id) }) {
                    is ProcurementManager.CommandResult.Queued ->
                        Text.para(dialog.textPanel, "proc.dialog.cancelQueued", Text.days(result.delayDays))
                    ProcurementManager.CommandResult.Applied ->
                        dialog.textPanel.addPara(Text.get("proc.dialog.cancelled"))
                    else -> dialog.textPanel.addPara(Text.get("proc.dialog.cancelled"))
                }
                done()
            }
            Option.HANDOVER -> {
                val order = manager.orderOf(fleet.id) ?: return back()
                val handover = HandoverDialog(manager.handover(order.id), back = back)
                dialog.plugin = handover
                handover.init(dialog)
            }
            Option.WISHES -> showWishes()
            Option.WISH_CREATE_FROM_CART -> createWishesFromCart()
            Option.WISH_ADD_STATIC -> openWishSpecWindow()
            Option.BACK -> {
                // An order put together and left waits for the player's return, tagged with intel version & access digest (M19).
                if (manager.orderOf(fleet.id) == null) {
                    val curIntelVer = manager.portIntel().version
                    val curDigest = Stock.accessDigest(allowBlackMarkets = true)
                    val draft = ProcurementDraft(CampaignClock.now(), listing, cart.copy(), allowBlackMarkets, delivery, storageMarketId, curIntelVer, curDigest)
                    manager.keepDraft(fleet.id, draft)
                }
                back()
            }
            else -> {
                val key = optionData as? String
                if (key != null && key.startsWith(WISH_CANCEL_DATA_PREFIX)) {
                    val wishId = key.removePrefix(WISH_CANCEL_DATA_PREFIX)
                    if (manager.cancelWish(wishId)) {
                        dialog.textPanel.addPara(Text.get("proc.wish.cancelled"))
                    }
                    showWishes()
                }
            }
        }
    }

    // --- a new order ---------------------------------------------------------------------------

    private fun showMenu() {
        val options = dialog.optionPanel
        options.clearOptions()
        val lines = cart.lines()
        val goodsLabel = if (lines.isEmpty()) {
            Text.get("proc.dialog.option.goodsNone")
        } else {
            Text.format("proc.dialog.option.goods", Counts.kinds(lines.size), Text.credits(estimate()))
        }
        options.addOption(goodsLabel, Option.GOODS, Text.get("proc.dialog.option.goodsTip"))
        options.addOption(destinationLabel(), Option.DESTINATION)

        val problems = problems()
        options.addOption(Text.get("proc.dialog.option.confirm"), Option.CONFIRM)
        options.addOptionTooltipAppender(Option.CONFIRM) { info, _ -> receipt(info, problems) }
        if (problems.isNotEmpty()) options.setEnabled(Option.CONFIRM, false)
        options.setShortcut(Option.CONFIRM, Keyboard.KEY_RETURN, false, false, false, false)

        if (BalancePolicy.rareIntelGating()) {
            val activeCount = manager.activeWishes().size
            val wishLabel = if (activeCount > 0) Text.format("proc.wish.option.openCount", activeCount) else Text.get("proc.wish.option.open")
            options.addOption(wishLabel, Option.WISHES, Text.get("proc.wish.option.openTip"))
        }

        options.addOption(Text.get("proc.dialog.option.back"), Option.BACK)
        options.setShortcut(Option.BACK, Keyboard.KEY_ESCAPE, false, false, false, true)
    }

    private fun destinationLabel(): String = when (delivery) {
        Delivery.PLAYER -> Text.get("proc.dialog.option.toPlayer")
        Delivery.STORAGE -> Text.format("proc.dialog.option.toStorage", Markets.byId(storageMarketId)?.name ?: "?")
    }

    private fun openWindow() {
        if (BalancePolicy.rareIntelGating()) Stock.pruneAllInvalidIntel(manager.portIntel())
        val curIntelVer = manager.portIntel().version
        val curDigest = Stock.accessDigest(allowBlackMarkets = true)
        val stock = listing?.takeIf { it.intelVersion == curIntelVer && it.accessDigest == curDigest }
            ?: Stock.scan(fleet).also { listing = it }
        val activeCatalog = stock.catalog(allowBlackMarkets)
        val onSale = activeCatalog.entries.map { it.lineId }.toSet()
        cart = Cart(cart.lines().filter { it.first in onSale }.toMap())
        val window = ProcurementWindow(
            fleet.name, stock, Logistics.roomFor(fleet), cart, allowBlackMarkets,
            onDone = { picked, blackMarkets ->
                allowBlackMarkets = blackMarkets
                cart = picked
                replan()
                listCart()
                showMenu()
            },
            onCancel = { showMenu() },
        )
        dialog.showCustomDialog(window.width, window.height, window)
    }

    /** One line per picked item in the text panel, so the order stays readable after the window closes. */
    private fun listCart() {
        val stock = listing?.catalog(allowBlackMarkets) ?: return
        val lines = cart.lines()
        if (lines.isEmpty()) {
            dialog.textPanel.addPara(Text.get("proc.dialog.cartEmpty"))
            return
        }
        val info = dialog.textPanel.beginTooltip()
        info.addPara(Text.get("proc.dialog.cartTitle"), Misc.getHighlightColor(), 0f)
        for ((lineId, quantity) in lines.take(CART_LINES)) {
            val name = stock.goods[lineId]?.name ?: stock.ships[lineId]?.name ?: continue
            Text.para(info, 2f, "proc.dialog.cartLine", name, Misc.getWithDGS(quantity.toFloat()))
        }
        if (lines.size > CART_LINES) Text.para(info, 2f, "proc.dialog.cartMore", lines.size - CART_LINES)
        dialog.textPanel.addTooltip()
    }

    /** Cart total at the displayed unit prices, even when filling a line takes several suppliers. */
    private fun estimate(): Float {
        val stock = listing?.catalog(allowBlackMarkets) ?: return 0f
        val prices = stock.entries.associate { it.lineId to it.unitPrice }
        return cart.lines().sumOf { (id, n) -> ((prices[id] ?: 0f) * n).toDouble() }.toFloat()
    }

    /** Order lines for the cart; [quotes] are the prices per unit the player agrees to, 0 while planning. */
    private fun orderLines(quotes: Map<String, Float>): List<OrderLine> {
        val stock = listing?.catalog(allowBlackMarkets) ?: return emptyList()
        return cart.lines().mapNotNull { (lineId, quantity) ->
            val goods = stock.goods[lineId]
            val ship = stock.ships[lineId]
            val quote = quotes[lineId] ?: 0f
            when {
                goods != null -> OrderLine(lineId, goods.key.kind, goods.key.id, goods.key.data, goods.name, quantity, quote, null, 0f)
                ship != null -> OrderLine(
                    lineId, null, ship.memberId, ship.baseHullId, ship.name, 1, quote, ship.marketId,
                    ship.fuelPerLy,
                )
                else -> null
            }
        }
    }

    private fun replan() {
        route = if (cart.isEmpty()) null else manager.plan(fleet, orderLines(emptyMap()), delivery, storageMarketId, allowBlackMarkets)
    }

    private fun requestedFuelAmount(): Float =
        orderLines(emptyMap()).filter { it.kind == CargoKind.COMMODITY && it.itemId == Commodities.FUEL }
            .sumOf { it.wanted.toDouble() }.toFloat()

    private fun problems(): List<String> {
        val out = ArrayList<String>()
        if (cart.isEmpty()) out += Text.get("proc.dialog.problem.empty")
        val r = route
        if (r != null && r.isEmpty) out += Text.get("proc.dialog.problem.nothingPlanned")
        if (delivery == Delivery.STORAGE && Markets.byId(storageMarketId)?.let { Misc.playerHasStorageAccess(it) } != true) {
            out += Text.get("proc.dialog.problem.noStorage")
        }
        if (r != null && !r.isEmpty) {
            val fee = if (delivery == Delivery.PLAYER) CommLinks.handoverQuote(fleet).fee.toFloat() else 0f
            val freeCash = AutoTradeManager.get().currentBudgetSnapshot().freeCash
            if (freeCash < r.goodsCost + fee) {
                out += Text.format("proc.dialog.problem.insufficientPool", Text.credits(r.goodsCost + fee), Text.credits(freeCash))
            }
        }
        if (delivery == Delivery.PLAYER && !cart.isEmpty()) {
            val quote = CommLinks.handoverQuote(fleet)
            val need = (r?.goodsCost ?: 0f) + quote.fee.toFloat()
            if (quote.fee > 0L && PlayerTreasury.credits() < quote.fee.toFloat()) {
                out += Text.format("handover.problem.cannotAffordFee", Text.credits(quote.fee.toFloat()))
            } else if (quote.fee > 0L && r != null && PlayerTreasury.credits() < need) {
                out += Text.format("handover.problem.cannotAffordTotal", Text.credits(need))
            }
            val fuelReq = requestedFuelAmount()
            if (fuelReq > 0f) {
                val (range, nearestPort) = manager.evaluateFuelRange(fleet, orderLines(emptyMap()), r)
                if (!range.safe) {
                    val portName = nearestPort?.name ?: Text.get("handover.fuel.nearestStorageFallback")
                    val key = if (range.reason == FuelRangeBlockReason.NO_RELIABLE_SUPPLY) {
                        "handover.fuel.noReliableSupply"
                    } else {
                        "handover.fuel.exceedsRange"
                    }
                    out += if (range.reason == FuelRangeBlockReason.NO_RELIABLE_SUPPLY) {
                        Text.format(key, portName)
                    } else {
                        Text.format(key, Math.round(range.maxDeliverableFuel), portName)
                    }
                }
            }
        }
        return out
    }

    private fun receipt(info: TooltipMakerAPI, problems: List<String>) {
        val r = route
        val bad = Misc.getNegativeHighlightColor()
        if (r != null && !r.isEmpty) {
            Text.para(info, 0f, "proc.dialog.receipt.stops", r.stops.size)
            var omitted = 0
            var blackMarkets = false
            for ((i, stop) in r.stops.withIndex()) {
                val black = stop.purchases.sumOf { if (it.blackMarket) it.quantity else 0 }
                if (i >= STOPS_SHOWN && black == 0) {
                    omitted++
                    continue
                }
                val market = Markets.byId(stop.marketId)
                val name = market?.name ?: stop.marketId
                val total = stop.purchases.sumOf { it.quantity }
                val units = Counts.units(total, "stopUnits")
                if (black == 0) {
                    Text.para(info, 2f, "proc.dialog.receipt.stop", i + 1, name, units)
                    continue
                }
                blackMarkets = true
                val level = market?.let { suspicion(it) } ?: "?"
                if (black == total) {
                    Text.para(info, 2f, "proc.dialog.receipt.blackStop", i + 1, name, units, level)
                } else {
                    Text.para(info, 2f, "proc.dialog.receipt.mixedStop", i + 1, name, units, Counts.units(black, "stopShare"), level)
                }
            }
            if (omitted > 0) Text.para(info, 2f, "proc.dialog.receipt.stopsMore", omitted)
            if (blackMarkets) info.addPara(Text.get("proc.dialog.receipt.blackNote"), Misc.getGrayColor(), 5f)
            Text.para(info, 10f, "proc.dialog.receipt.days", Counts.days(r.days))
            Text.para(info, 3f, "proc.dialog.receipt.cost", Text.credits(r.goodsCost))
            if (delivery == Delivery.PLAYER) {
                val quote = CommLinks.handoverQuote(fleet)
                if (quote.isLocal) {
                    info.addPara(Text.get("handover.receipt.freeLocal"), Misc.getGrayColor(), 3f)
                } else {
                    Text.para(info, 3f, "handover.receipt.fee", Text.credits(quote.fee.toFloat()), Text.days(quote.followDays))
                }
                val fuelReq = requestedFuelAmount()
                if (fuelReq > 0f) {
                    val (range, _) = manager.evaluateFuelRange(fleet, orderLines(emptyMap()), r)
                    if (range.safe && range.requiredReserveFuel > 0f) {
                        Text.para(info, 3f, "handover.fuel.maxSafe", Math.round(range.maxDeliverableFuel))
                    }
                }
            }
            val credits = PlayerTreasury.credits()
            if (credits < r.goodsCost) {
                Text.para(info, 3f, "proc.dialog.receipt.short", Text.credits(credits), highlight = bad)
            } else {
                Text.para(info, 3f, "proc.dialog.receipt.credits", Text.credits(credits))
            }
            val towed = orderLines(emptyMap()).filter { it.isShip }.sumOf { it.fuelPerLy.toDouble() }.toFloat()
            if (towed > 0f) {
                Text.para(info, 3f, "proc.dialog.receipt.tow", Misc.getRoundedValueMaxOneAfterDecimal(towed))
                info.addPara(Text.get("proc.dialog.receipt.replacement"), Misc.getGrayColor(), 3f)
            }
            val tolerance = Math.round(ModSettings.current.procurement.priceTolerance * 100f)
            info.addPara(Text.format("proc.dialog.receipt.tolerance", tolerance), Misc.getGrayColor(), 10f)
            val names = orderLines(emptyMap()).associate { it.id to it.name }
            for ((lineId, units) in r.unsold) Text.para(info, 3f, "proc.dialog.receipt.unsold", names[lineId] ?: lineId, units, highlight = bad)
            for ((lineId, units) in r.noRoom) Text.para(info, 3f, "proc.dialog.receipt.noRoom", names[lineId] ?: lineId, units, highlight = bad)
        }
        for ((i, problem) in problems.withIndex()) info.addPara(problem, bad, if (i == 0 && (r == null || r.isEmpty)) 0f else 3f)
    }

    private fun suspicion(market: MarketAPI): String {
        val level = CoreCampaignPluginImpl.computeSmugglingSuspicionLevel(market)
        return Text.get(
            when {
                level < 0.05f -> "proc.suspicion.none"
                level < 0.1f -> "proc.suspicion.minimal"
                level < 0.2f -> "proc.suspicion.medium"
                level < 0.3f -> "proc.suspicion.high"
                level < 0.5f -> "proc.suspicion.veryHigh"
                else -> "proc.suspicion.extreme"
            },
        )
    }

    private fun confirm() {
        val r = route ?: return showMenu()
        if (problems().isNotEmpty() || r.isEmpty) return showMenu()
        val lines = orderLines(r.quotes() + fallbackQuotes())
        val quote = if (delivery == Delivery.PLAYER) CommLinks.handoverQuote(fleet) else null
        val order = manager.place(fleet, lines, r, delivery, storageMarketId, allowBlackMarkets, handoverFee = quote?.fee ?: 0L)
        if (order == null) {
            dialog.textPanel.addPara(Text.format("handover.problem.cannotAffordFee", Text.credits((quote?.fee ?: 0L).toFloat())), Misc.getNegativeHighlightColor())
            return showMenu()
        }
        manager.keepDraft(fleet.id, null)
        val text = dialog.textPanel
        when {
            order.pendingIntent?.kind == PendingIntentKind.START_ORDER ->
                Text.para(text, "proc.dialog.placedQueued", Text.days(CommLinks.delayDays(fleet)))
            order.stage == OrderStage.WAITING_FOR_GROUP ->
                text.addPara(Text.get("proc.dialog.placedWaiting"))
            else -> {
                val first = order.stops.firstOrNull()?.let { Markets.byId(it.marketId)?.name } ?: "?"
                Text.para(text, "proc.dialog.placed", first)
            }
        }
        done()
    }

    /** For lines the route buys none of, the listed price; they are dropped as soon as the order is placed. */
    private fun fallbackQuotes(): Map<String, Float> {
        val stock = listing?.catalog(allowBlackMarkets) ?: return emptyMap()
        val planned = route?.quotes().orEmpty()
        return stock.entries.filter { it.lineId !in planned }.associate { it.lineId to it.unitPrice }
    }

    // --- destination ---------------------------------------------------------------------------

    private class StorageChoice(val market: MarketAPI, val days: Float)

    private fun nearestStorage(): StorageChoice? {
        val player = Global.getSector().playerFleet
        val scale = TravelTime.scale(player)
        return DispatchPricing.storageMarkets()
            .map { StorageChoice(it, RouteLocationCalculator.getTravelDays(player, it.primaryEntity) * scale) }
            .minByOrNull { it.days }
    }

    private fun showDestinations() {
        val options = dialog.optionPanel
        options.clearOptions()
        options.addOption(Text.get("proc.dialog.option.deliverToMe"), Option.TO_PLAYER, Text.get("proc.dialog.option.deliverToMeTip"))
        val nearest = nearestStorage()
        if (nearest != null) {
            options.addOption(
                Text.format("dispatch.destination.nearestStorage", nearest.market.name, Counts.days(nearest.days)),
                Option.TO_NEAREST, Text.get("proc.dialog.option.storageTip"),
            )
            options.addOption(Text.get("proc.dialog.option.pickStorage"), Option.TO_PICK, Text.get("proc.dialog.option.storageTip"))
        } else {
            options.addOption(Text.get("proc.dialog.option.noStorage"), Option.TO_NEAREST)
            options.setEnabled(Option.TO_NEAREST, false)
        }
        options.addOption(Text.get("proc.dialog.option.back"), Option.MENU)
        options.setShortcut(Option.MENU, Keyboard.KEY_ESCAPE, false, false, false, true)
    }

    private fun setDestination(mode: Delivery, marketId: String?) {
        delivery = mode
        storageMarketId = marketId
        val text = dialog.textPanel
        if (mode == Delivery.PLAYER) text.addPara(Text.get("proc.dialog.destinationPlayer")) else Text.para(text, "proc.dialog.destinationStorage", Markets.byId(marketId)?.name ?: "?")
        replan()
        showMenu()
    }

    private fun pickStorage() {
        val window = StorageWindow(
            onPick = { setDestination(Delivery.STORAGE, it.id) },
            onClose = { showDestinations() },
            days = StorageWindow.daysFrom(Global.getSector().playerFleet),
            withEmpty = true,
            confirmKey = "xfer.storages.select",
            distanceKey = "xfer.storages.whereFromYou",
        )
        dialog.showCustomDialog(window.width, window.height, window)
    }

    // --- an order already running --------------------------------------------------------------

    private fun showExisting() {
        val order = manager.orderOf(fleet.id) ?: return showBackOnly()
        val text = dialog.textPanel
        text.addPara(Text.get("proc.dialog.existing"))
        for (line in order.lines.take(CART_LINES)) {
            Text.para(text, "proc.dialog.existingLine", line.name, line.bought, line.wanted)
        }
        if (order.lines.size > CART_LINES) Text.para(text, "proc.dialog.cartMore", order.lines.size - CART_LINES)
        val options = dialog.optionPanel
        options.clearOptions()
        // Nexerelin's command menu also works from afar; goods change hands only next to the player.
        if (manager.handover(order.id).haul() != null) {
            options.addOption(Text.get("proc.handover.option.open"), Option.HANDOVER)
        }
        if (order.stage == OrderStage.WAITING_FOR_GROUP || order.stage == OrderStage.BUYING) {
            options.addOption(Text.get("proc.dialog.option.cancelOrder"), Option.CANCEL_ORDER, Text.get("proc.dialog.option.cancelOrderTip"))
            options.addOptionConfirmation(
                Option.CANCEL_ORDER, Text.get("proc.intel.cancelConfirm"), Text.get("proc.dialog.option.cancelYes"), Text.get("proc.dialog.option.back"),
            )
        }
        if (BalancePolicy.rareIntelGating()) {
            options.addOption(Text.get("proc.wish.option.open"), Option.WISHES, Text.get("proc.wish.option.openTip"))
        }
        options.addOption(Text.get("proc.dialog.option.back"), Option.BACK)
        options.setShortcut(Option.BACK, Keyboard.KEY_ESCAPE, false, false, false, true)
    }

    private fun showWishes() {
        val text = dialog.textPanel
        val options = dialog.optionPanel
        options.clearOptions()
        if (!BalancePolicy.rareIntelGating()) {
            text.addPara(Text.get("proc.wish.disabledInNormal"), Misc.getGrayColor())
            options.addOption(Text.get("proc.dialog.option.back"), Option.MENU)
            options.setShortcut(Option.MENU, Keyboard.KEY_ESCAPE, false, false, false, true)
            return
        }
        val now = CampaignClock.now()
        val interval = ModSettings.current.procurement.wishIntervalDays
        val waitDays = manager.wishBudget().remainingDays(now, interval)
        if (waitDays > 0f) {
            Text.para(text, "proc.wish.pollIn", Counts.days(waitDays))
        } else {
            text.addPara(Text.get("proc.wish.pollReady"), Misc.getGrayColor())
        }
        val list = manager.wishes()
        if (list.isEmpty()) {
            text.addPara(Text.get("proc.wish.none"), Misc.getGrayColor())
        } else {
            for (w in list.take(CART_LINES)) {
                val stateText = Text.get("proc.wish.state.${w.state.name}")
                val priceText = if (w.maxAllInPrice > 0f) Text.credits(w.maxAllInPrice) else Text.get("proc.wish.noCap")
                val expDays = ((w.expiresAt - now).coerceAtLeast(0L).toDouble() / WishQueryBudget.MS_PER_DAY).toFloat()
                Text.para(text, "proc.wish.line", w.displayName, w.boughtTotal, w.quantity, priceText, stateText, Counts.days(expDays))
                if (w.isShip && (w.minDMods > 0 || w.maxDMods >= 0)) {
                    val maxText = if (w.maxDMods >= 0) w.maxDMods.toString() else Text.get("proc.wish.staticDModAny")
                    Text.para(text, "proc.wish.dmodRange", w.minDMods, maxText)
                }
                if (w.nearMisses.isNotEmpty()) {
                    val summary = w.nearMisses.joinToString(", ") { miss ->
                        val why = when (miss.reason) {
                            NearMissReason.BLACK_MARKET -> Text.get("proc.wish.nearMiss.blackMarket")
                            NearMissReason.TOO_MANY_DMODS -> Text.format("proc.wish.nearMiss.dmods", miss.detail)
                            NearMissReason.TOO_FEW_DMODS -> Text.format("proc.wish.nearMiss.dmods", miss.detail)
                            NearMissReason.OVER_PRICE_CAP -> Text.format("proc.wish.nearMiss.price", Text.credits(miss.detail.toFloat()))
                        }
                        Text.format("proc.wish.nearMiss.entry", miss.marketName, why)
                    }
                    Text.para(text, "proc.wish.nearMisses", summary)
                }
                if (w.state == WishState.ACTIVE) {
                    options.addOption(Text.format("proc.wish.option.cancel", w.displayName), WISH_CANCEL_DATA_PREFIX + w.id)
                }
            }
        }
        options.addOption(Text.get("proc.wish.option.addStatic"), Option.WISH_ADD_STATIC, Text.get("proc.wish.option.addStaticTip"))
        if (!cart.isEmpty()) {
            options.addOption(Text.get("proc.wish.option.createFromCart"), Option.WISH_CREATE_FROM_CART, Text.get("proc.wish.option.createFromCartTip"))
        }
        options.addOption(Text.get("proc.dialog.option.back"), Option.MENU)
        options.setShortcut(Option.MENU, Keyboard.KEY_ESCAPE, false, false, false, true)
    }

    private fun openWishSpecWindow() {
        val window = WishSpecWindow(
            specs = Stock.staticWishSpecs(),
            defaultAllowBlackMarkets = allowBlackMarkets,
            onPick = { spec, qty, maxPrice, minDMods, maxDMods, black ->
                val created = manager.addWish(
                    fleetId = fleet.id,
                    kind = spec.kind,
                    specIdOrBaseHull = spec.specIdOrBaseHull,
                    data = spec.data,
                    displayName = spec.name,
                    maxDMods = if (spec.kind == null) maxDMods else -1,
                    quantity = if (spec.kind == null) 1 else qty,
                    maxAllInPrice = maxPrice,
                    allowBlackMarkets = black,
                    delivery = delivery,
                    storageMarketId = storageMarketId,
                    minDMods = if (spec.kind == null) minDMods else 0,
                )
                if (created != null) {
                    Text.para(dialog.textPanel, "proc.wish.staticAdded", created.displayName, created.quantity)
                }
            },
            onClose = { showWishes() },
        )
        dialog.showCustomDialog(window.width, window.height, window)
    }

    private fun createWishesFromCart() {
        if (!BalancePolicy.rareIntelGating()) return showWishes()
        val stock = listing?.catalog(allowBlackMarkets) ?: return showWishes()
        val tolerance = ModSettings.current.procurement.priceTolerance
        var created = 0
        var skippedCommodities = 0
        for ((lineId, qty) in cart.lines()) {
            val goods = stock.goods[lineId]
            val ship = stock.ships[lineId]
            val unitPrice = stock.entries.firstOrNull { it.lineId == lineId }?.unitPrice ?: 0f
            val cap = if (unitPrice > 0f) unitPrice * (1f + tolerance) else 0f
            when {
                goods != null -> {
                    if (!WishlistRules.isWishKindAllowed(goods.key.kind)) {
                        skippedCommodities++
                        continue
                    }
                    val wish = manager.addWish(
                        fleetId = fleet.id,
                        kind = goods.key.kind,
                        specIdOrBaseHull = goods.key.id,
                        data = goods.key.data,
                        displayName = goods.name,
                        maxDMods = -1,
                        quantity = qty,
                        maxAllInPrice = cap,
                        allowBlackMarkets = allowBlackMarkets,
                        delivery = delivery,
                        storageMarketId = storageMarketId,
                    )
                    if (wish != null) created++
                }
                ship != null -> {
                    val wish = manager.addWish(
                        fleetId = fleet.id,
                        kind = null,
                        specIdOrBaseHull = ship.baseHullId,
                        data = null,
                        displayName = ship.name,
                        maxDMods = ship.dMods,
                        quantity = 1,
                        maxAllInPrice = cap,
                        allowBlackMarkets = allowBlackMarkets,
                        delivery = delivery,
                        storageMarketId = storageMarketId,
                    )
                    if (wish != null) created++
                }
            }
        }
        if (created > 0) Text.para(dialog.textPanel, "proc.wish.created", created)
        if (skippedCommodities > 0) Text.para(dialog.textPanel, "proc.wish.skippedCommodities", skippedCommodities)
        showWishes()
    }

    private fun showBackOnly() {
        val options = dialog.optionPanel
        options.clearOptions()
        options.addOption(Text.get("proc.dialog.option.back"), Option.BACK)
        options.setShortcut(Option.BACK, Keyboard.KEY_ESCAPE, false, false, false, true)
    }

    override fun optionMousedOver(optionText: String?, optionData: Any?) = Unit

    override fun advance(amount: Float) = Unit

    override fun backFromEngagement(battleResult: EngagementResultAPI?) = Unit

    override fun getContext(): Any? = null

    override fun getMemoryMap(): MutableMap<String, MemoryAPI> = mutableMapOf()

    private companion object {
        const val CART_LINES = 12
        const val STOPS_SHOWN = 8
        const val WISH_CANCEL_DATA_PREFIX = "tih_wish_cancel:"
    }
}
