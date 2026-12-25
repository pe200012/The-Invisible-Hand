package theinvisiblehand.procurement

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.BaseCustomDialogDelegate
import com.fs.starfarer.api.campaign.BaseCustomUIPanelPlugin
import com.fs.starfarer.api.campaign.CustomDialogDelegate.CustomDialogCallback
import com.fs.starfarer.api.campaign.CustomUIPanelPlugin
import com.fs.starfarer.api.ui.Alignment
import com.fs.starfarer.api.ui.ButtonAPI
import com.fs.starfarer.api.ui.CustomPanelAPI
import com.fs.starfarer.api.ui.Fonts
import com.fs.starfarer.api.ui.PositionAPI
import com.fs.starfarer.api.ui.TextFieldAPI
import com.fs.starfarer.api.ui.TooltipMakerAPI
import com.fs.starfarer.api.ui.TooltipMakerAPI.TooltipCreator
import com.fs.starfarer.api.ui.TooltipMakerAPI.TooltipLocation
import com.fs.starfarer.api.util.Misc
import theinvisiblehand.config.ModSettings
import theinvisiblehand.core.dispatch.CargoKind
import theinvisiblehand.core.dispatch.CargoRoom
import theinvisiblehand.core.procurement.Cart
import theinvisiblehand.core.procurement.Catalog
import theinvisiblehand.core.procurement.CatalogEntry
import theinvisiblehand.core.procurement.CatalogSort
import theinvisiblehand.core.procurement.CatalogTab
import theinvisiblehand.core.procurement.ChannelSnapshot
import theinvisiblehand.core.time.isRecordedTime
import theinvisiblehand.dispatch.DispatchText
import theinvisiblehand.game.BalancePolicy
import theinvisiblehand.game.CampaignClock
import theinvisiblehand.game.GameMode
import theinvisiblehand.game.Markets
import theinvisiblehand.game.PlayerTreasury
import theinvisiblehand.text.Text
import theinvisiblehand.ui.PolledButton
import theinvisiblehand.ui.UiSounds
import theinvisiblehand.ui.WindowKit
import kotlin.math.roundToInt

/**
 * The procurement window: a search over everything for sale, by tab, and the order being put together.
 * Edits a copy of the cart; [onDone] gets it when the player confirms, [onCancel] runs otherwise.
 */
class ProcurementWindow(
    private val fleetName: String,
    private val listing: StockListing,
    /** The task group's free room. */
    private val room: CargoRoom,
    initial: Cart,
    private var allowBlackMarkets: Boolean,
    private val onDone: (Cart, Boolean) -> Unit,
    private val onCancel: () -> Unit,
) : BaseCustomDialogDelegate() {

    private val cart = initial.copy()
    private val stock get() = listing.catalog(allowBlackMarkets)
    private val entries get() = stock.entries
    private var entriesById = entries.associateBy { it.lineId }
    private var tab = CatalogTab.entries.firstOrNull { t -> entries.any { it.tab == t } } ?: CatalogTab.WEAPONS
    private var sort = CatalogSort.PRICE
    private var hideKnownHullmods = false
    private var query = ""
    private var sinceTyping = -1f

    private fun visibleEntries(): List<CatalogEntry> =
        if (!hideKnownHullmods) entries else entries.filterNot { isKnownHullmod(it) }

    private fun isKnownHullmod(entry: CatalogEntry): Boolean {
        val key = stock.goods[entry.lineId]?.key ?: return false
        return key.kind == CargoKind.SPECIAL &&
            key.id == Stock.MODSPEC_ITEM_ID &&
            !key.data.isNullOrEmpty() &&
            Global.getSector().playerFaction?.knowsHullMod(key.data) == true
    }

    private lateinit var panel: CustomPanelAPI
    private var field: TextFieldAPI? = null
    private var tabsElement: TooltipMakerAPI? = null
    private var listElement: TooltipMakerAPI? = null
    private var cartElement: TooltipMakerAPI? = null
    private val searchButtons = ArrayList<PolledButton>()
    private val tabButtons = ArrayList<PolledButton>()
    private val listButtons = ArrayList<PolledButton>()
    private val cartButtons = ArrayList<PolledButton>()
    private val plugin = Plugin()

    val width: Float = minOf(MAX_WIDTH, Global.getSettings().screenWidth - 80f)
    val height: Float = minOf(MAX_HEIGHT, Global.getSettings().screenHeight - 200f)
    private val listWidth = (width * 0.6f).roundToInt().toFloat()
    private val cartWidth = width - listWidth - GAP
    private val bodyTop = SEARCH_HEIGHT + TABS_HEIGHT + GAP
    private val bodyHeight = height - bodyTop

    override fun createCustomDialog(panel: CustomPanelAPI, callback: CustomDialogCallback?) {
        this.panel = panel
        buildSearch()
        buildTabs()
        buildList(keepScroll = false)
        buildCart()
    }

    override fun hasCancelButton(): Boolean = true

    override fun getConfirmText(): String = Text.get("proc.window.done")

    override fun getCancelText(): String = Text.get("proc.window.cancel")

    override fun customDialogConfirm() {
        UiSounds.confirm()
        onDone(cart, allowBlackMarkets)
    }

    override fun customDialogCancel() = onCancel()

    override fun getCustomPanelPlugin(): CustomUIPanelPlugin = plugin

    private inner class Plugin : BaseCustomUIPanelPlugin() {
        private var position: PositionAPI? = null

        override fun positionChanged(position: PositionAPI) {
            this.position = position
        }

        override fun renderBelow(alphaMult: Float) {
            position?.let { WindowKit.drawBackdrop(it, alphaMult) }
        }

        override fun advance(amount: Float) {
            val text = field?.text.orEmpty()
            if (text != query) {
                query = text
                sinceTyping = 0f
            }
            if (sinceTyping >= 0f) {
                sinceTyping += amount
                if (sinceTyping >= SEARCH_DELAY) applySearch()
            }
            if (WindowKit.pollPressed(listOf(searchButtons, tabButtons, listButtons, cartButtons))) {
                // Typing goes on into the search; unfocused, letters would reach the dialog's shortcuts.
                field?.grabFocus(false)
            }
        }
    }

    // --- search row and tabs -------------------------------------------------------------------

    private fun applySearch() {
        sinceTyping = -1f
        val counts = Catalog.counts(visibleEntries(), query)
        if (counts.getValue(tab) == 0) CatalogTab.entries.firstOrNull { counts.getValue(it) > 0 }?.let { tab = it }
        buildTabs()
        buildList(keepScroll = false)
    }

    private fun buildSearch() {
        val element = panel.createUIElement(width, SEARCH_HEIGHT, false)
        element.setForceProcessInput(true)
        val label = element.addPara(Text.get("proc.window.search"), Misc.getHighlightColor(), 0f)
        label.position.inTL(0f, 6f)
        val input = element.addTextField(SEARCH_FIELD_WIDTH, SEARCH_HEIGHT - 4f, Fonts.DEFAULT_SMALL, 0f)
        input.position.inTL(SEARCH_LABEL_WIDTH, 0f)
        input.isHandleCtrlV = true
        input.isUndoOnEscape = false
        input.grabFocus(false)
        field = input
        val toggle = checkbox(element, Text.get("proc.window.blackMarkets"), allowBlackMarkets, BLACK_MARKETS_WIDTH)
        toggle.position.inTL(SEARCH_LABEL_WIDTH + SEARCH_FIELD_WIDTH + GAP, 0f)
        element.addTooltipToPrevious(object : TooltipCreator {
            override fun isTooltipExpandable(tooltipParam: Any?) = false

            override fun getTooltipWidth(tooltipParam: Any?) = 350f

            override fun createTooltip(tooltip: TooltipMakerAPI, expanded: Boolean, tooltipParam: Any?) {
                tooltip.addPara(Text.get("proc.window.blackMarketsTip"), 0f)
            }
        }, TooltipLocation.BELOW)
        searchButtons += PolledButton(toggle, switch = true) {
            if (BalancePolicy.rareIntelGating()) Stock.pruneAllInvalidIntel(ProcurementManager.get().portIntel())
            allowBlackMarkets = toggle.isChecked
            // Always recompute entries, lowest prices and cart validity after toggling channels or access drift (M19/m05).
            entriesById = entries.associateBy { it.lineId }
            for ((id, quantity) in cart.lines()) {
                val max = entriesById[id]?.let { if (stock.ships.containsKey(id)) 1 else it.stock } ?: 0
                cart.set(id, quantity, max)
            }
            applySearch()
            buildCart()
        }
        val hideHm = checkbox(element, Text.get("proc.window.hideKnownHullmods"), hideKnownHullmods, HIDE_HULLMODS_WIDTH)
        hideHm.position.inTL(SEARCH_LABEL_WIDTH + SEARCH_FIELD_WIDTH + BLACK_MARKETS_WIDTH + GAP * 2, 0f)
        element.addTooltipToPrevious(object : TooltipCreator {
            override fun isTooltipExpandable(tooltipParam: Any?) = false

            override fun getTooltipWidth(tooltipParam: Any?) = 320f

            override fun createTooltip(tooltip: TooltipMakerAPI, expanded: Boolean, tooltipParam: Any?) {
                tooltip.addPara(Text.get("proc.window.hideKnownHullmodsTip"), 0f)
            }
        }, TooltipLocation.BELOW)
        searchButtons += PolledButton(hideHm, switch = true) {
            hideKnownHullmods = hideHm.isChecked
            buildTabs()
            buildList(keepScroll = false)
        }
        val who = element.addPara(Text.format("proc.window.buyingFor", fleetName), Misc.getGrayColor(), 0f)
        who.position.inTL(SEARCH_LABEL_WIDTH + SEARCH_FIELD_WIDTH + BLACK_MARKETS_WIDTH + HIDE_HULLMODS_WIDTH + GAP * 3, 6f)
        panel.addUIElement(element).inTL(0f, 0f)
    }

    private fun buildTabs() {
        tabsElement?.let { panel.removeComponent(it) }
        tabButtons.clear()
        val element = panel.createUIElement(width, TABS_HEIGHT, false)
        element.setForceProcessInput(true)
        val counts = Catalog.counts(visibleEntries(), query)
        val sortText = Text.get("proc.window.sortLabel")
        val sortBlock = CatalogSort.entries.size * (SORT_WIDTH + 4f) + element.computeStringWidth(sortText) + 12f
        val tabs = CatalogTab.entries.size
        val tabWidth = minOf(TAB_WIDTH, (width - sortBlock - 4f * tabs) / tabs)
        var x = 0f
        for (t in CatalogTab.entries) {
            val label = Text.format("proc.window.tab", Text.get("proc.tab.${t.name}"), counts.getValue(t))
            val button = checkbox(element, label, t == tab, tabWidth)
            button.position.inTL(x, 0f)
            x += tabWidth + 4f
            tabButtons += PolledButton(button, switch = true) {
                tab = t
                // A search still waiting to apply would otherwise move the player off the tab they chose.
                sinceTyping = -1f
                buildTabs()
                buildList(keepScroll = false)
            }
        }
        var right = 0f
        for (s in CatalogSort.entries.reversed()) {
            val button = checkbox(element, Text.get("proc.sort.${s.name}"), s == sort, SORT_WIDTH)
            button.position.inTR(right, 0f)
            right += SORT_WIDTH + 4f
            tabButtons += PolledButton(button, switch = true) {
                sort = s
                buildTabs()
                buildList(keepScroll = false)
            }
        }
        val sortLabel = element.addPara(sortText, Misc.getGrayColor(), 0f)
        sortLabel.position.inTL(width - right - element.computeStringWidth(sortText) - 8f, 5f)
        panel.addUIElement(element).inTL(0f, SEARCH_HEIGHT + 2f)
        tabsElement = element
    }

    /** A scrolling element sits inside its scroller, which is what the panel holds. */
    private fun remove(element: TooltipMakerAPI) = panel.removeComponent(element.externalScroller ?: element)

    private fun checkbox(element: TooltipMakerAPI, label: String, checked: Boolean, width: Float): ButtonAPI {
        val button = element.addAreaCheckbox(
            label, null, Misc.getBasePlayerColor(), Misc.getDarkPlayerColor(), Misc.getBrightPlayerColor(),
            width, TABS_HEIGHT - 4f, 0f,
        )
        button.isChecked = checked
        return button
    }

    // --- results -------------------------------------------------------------------------------

    private fun buildList(keepScroll: Boolean) {
        val scroll = if (keepScroll) listElement?.externalScroller?.yOffset ?: 0f else 0f
        listElement?.let { remove(it) }
        listButtons.clear()
        val element = panel.createUIElement(listWidth, bodyHeight, true)
        element.setForceProcessInput(true)
        val hits = Catalog.select(visibleEntries(), tab, query, sort)
        if (hits.isEmpty()) element.addPara(Text.get("proc.window.none"), Misc.getGrayColor(), 0f)
        for (entry in hits.take(MAX_ROWS)) row(element, entry)
        if (hits.size > MAX_ROWS) element.addPara(Text.format("proc.window.more", MAX_ROWS, hits.size), Misc.getGrayColor(), GAP)
        panel.addUIElement(element).inTL(0f, bodyTop)
        element.externalScroller?.yOffset = scroll
        listElement = element
    }

    private fun row(list: TooltipMakerAPI, entry: CatalogEntry) {
        val rowWidth = listWidth - SCROLLBAR
        val row = panel.createCustomPanel(rowWidth, ROW_HEIGHT, null)
        val ship = stock.ships[entry.lineId]
        val goods = stock.goods[entry.lineId]

        val icon = row.createUIElement(ICON_SIZE, ROW_HEIGHT, false)
        icon.setForceProcessInput(true) // or the game's own hover card never shows
        if (ship != null && ship.member != null) {
            icon.addShipList(1, 1, ICON_SIZE, Misc.getBasePlayerColor(), listOf(ship.member), 0f)
        } else if (ship != null) {
            // Extended Mode snapshot DTO: render static hull sprite without touching live mothballed ships (M18).
            val sprite = ship.spriteName
                ?: runCatching { Global.getSettings().getHullSpec(ship.hullId.ifBlank { ship.baseHullId })?.spriteName }.getOrNull()
            if (!sprite.isNullOrBlank()) {
                val (w, h) = fit(sprite, ICON_SIZE - 4f)
                icon.addImage(sprite, w, h, (ROW_HEIGHT - h) / 2f)
                icon.prev.position.inTL((ICON_SIZE - w) / 2f, (ROW_HEIGHT - h) / 2f)
                icon.addTooltipToPrevious(SnapshotShipTooltip(ship), TooltipLocation.RIGHT)
            }
        } else if (goods != null) {
            val stack = goods.sample.stacksCopy.firstOrNull()
            val sprite = stack?.let { ItemTooltip.spriteOf(it) }
            if (stack != null && sprite != null) {
                val (w, h) = fit(sprite, ICON_SIZE - 4f)
                icon.addImage(sprite, w, h, (ROW_HEIGHT - h) / 2f)
                icon.prev.position.inTL((ICON_SIZE - w) / 2f, (ROW_HEIGHT - h) / 2f)
                icon.addTooltipToPrevious(ItemTooltip(stack), TooltipLocation.RIGHT)
            }
        }
        row.addUIElement(icon).inTL(0f, 0f)

        val actionsWidth = ACTION_WIDTH * 2 + PRICE_WIDTH + 8f
        val text = row.createUIElement(rowWidth - ICON_SIZE - actionsWidth - GAP - TEXT_INDENT, ROW_HEIGHT, false)
        text.setForceProcessInput(true)
        text.addPara(entry.name, Misc.getTextColor(), 2f)
        val detail = when {
            ship != null -> if (ship.dMods > 0) {
                Text.format("proc.window.shipDetail", ship.marketName, Counts.days(entry.days), Counts.dMods(ship.dMods))
            } else {
                Text.format("proc.window.shipDetailPristine", ship.marketName, Counts.days(entry.days))
            }
            entry.staleStock > 0 -> Text.format(
                "proc.window.goodsDetailSplit",
                Misc.getWithDGS(entry.freshStock.toFloat()),
                Misc.getWithDGS(entry.staleStock.toFloat()),
                Counts.markets(entry.markets),
                Counts.days(entry.days),
            )
            else -> Text.format("proc.window.goodsDetail", Misc.getWithDGS(entry.stock.toFloat()), Counts.markets(entry.markets), Counts.days(entry.days))
        }
        val source = when {
            ship?.blackMarket == true -> Text.format("proc.blackMarket", detail)
            goods != null && goods.offers.all { it.blackMarket } -> Text.format("proc.window.blackOnly", detail)
            else -> detail
        }
        // Attribute the displayed lowest price explicitly to its backing offer's market and freshness (m05).
        val lineText = if (isRecordedTime(entry.priceSeenAt)) {
            val age = Counts.days(((CampaignClock.now() - entry.priceSeenAt).coerceAtLeast(0L).toDouble() / ChannelSnapshot.MS_PER_DAY).toFloat())
            val fromBase = entry.priceMarketName ?: entry.priceMarketId ?: "?"
            val fromLabel = if (entry.priceBlackMarket && ship == null) Text.format("proc.blackMarket", fromBase) else fromBase
            val tag = if (entry.priceStale) {
                Text.format("proc.window.priceSourceStale", fromLabel, age)
            } else {
                Text.format("proc.window.priceSourceFresh", fromLabel, age)
            }
            Text.format("proc.window.intelSuffix", source, tag)
        } else if (entry.priceBlackMarket && goods != null && !goods.offers.all { it.blackMarket }) {
            val fromLabel = Text.format("proc.blackMarket", entry.priceMarketName ?: entry.priceMarketId ?: "?")
            Text.format("proc.window.intelSuffix", source, Text.format("proc.window.priceSource", fromLabel))
        } else {
            source
        }
        text.addPara(lineText, Misc.getGrayColor(), 2f)
        row.addUIElement(text).inTL(ICON_SIZE + GAP + TEXT_INDENT, 0f)

        val actions = row.createUIElement(actionsWidth, ROW_HEIGHT, false)
        actions.setForceProcessInput(true)
        val price = actions.addPara(Text.credits(entry.unitPrice), Misc.getHighlightColor(), 0f)
        price.position.inTL(0f, ROW_HEIGHT / 2f - 8f)
        if (goods != null) actions.addTooltipToPrevious(MarketsTooltip(goods), TooltipLocation.RIGHT)
        val steps = if (ship != null) listOf(1) else steps(entry.tab)
        var x = PRICE_WIDTH + 4f
        for (step in steps) {
            val label = if (ship != null) Text.get("proc.window.addShip") else Text.format("proc.window.add", step)
            val button = actions.addButton(label, null, ACTION_WIDTH, BUTTON_HEIGHT, 0f)
            button.position.inTL(x, (ROW_HEIGHT - BUTTON_HEIGHT) / 2f)
            if (ship != null && cart.quantity(entry.lineId) > 0) button.isEnabled = false
            x += ACTION_WIDTH + 4f
            listButtons += PolledButton(button) {
                cart.add(entry.lineId, step, maxUnits(entry))
                buildCart()
                if (ship != null) buildList(keepScroll = true)
            }
        }
        row.addUIElement(actions).inTR(0f, 0f)
        list.addCustom(row, ROW_PAD)
    }

    /** The size [sprite] takes in a [box]-sized square, keeping its proportions. */
    private fun fit(sprite: String, box: Float): Pair<Float, Float> {
        val image = Global.getSettings().getSprite(sprite)
        val w = image.width.takeIf { it > 0f } ?: box
        val h = image.height.takeIf { it > 0f } ?: box
        val scale = minOf(box / w, box / h)
        return w * scale to h * scale
    }

    private fun steps(tab: CatalogTab): List<Int> = if (tab == CatalogTab.COMMODITIES) listOf(100, 1000) else listOf(1, 5)

    private fun maxUnits(entry: CatalogEntry): Int = if (stock.ships.containsKey(entry.lineId)) 1 else entry.stock

    /** Static hover card for snapshotted Extended Mode ships without touching live fleet members (M18). */
    private inner class SnapshotShipTooltip(private val ship: ShipListing) : TooltipCreator {
        override fun isTooltipExpandable(tooltipParam: Any?): Boolean = false

        override fun getTooltipWidth(tooltipParam: Any?): Float = 360f

        override fun createTooltip(tooltip: TooltipMakerAPI, expanded: Boolean, tooltipParam: Any?) {
            tooltip.addPara(ship.name, Misc.getHighlightColor(), 0f)
            Text.para(
                tooltip, 3f, "proc.window.shipSnapMeta",
                ship.hullId.ifBlank { ship.baseHullId },
                ship.dMods,
                Misc.getRoundedValueMaxOneAfterDecimal(ship.fuelPerLy),
            )
            tooltip.addPara(Text.get("proc.window.shipSnapTooltip"), Misc.getGrayColor(), 4f)
            if (isRecordedTime(ship.seenAt)) {
                val age = Counts.days(((CampaignClock.now() - ship.seenAt).coerceAtLeast(0L).toDouble() / ChannelSnapshot.MS_PER_DAY).toFloat())
                val tag = if (ship.stale) Text.format("proc.intel.stale", age) else Text.format("proc.intel.seenAgo", age)
                tooltip.addPara(tag, Misc.getGrayColor(), 2f)
            }
        }
    }

    /** Which markets sell the goods, cheapest first, with per-offer freshness tags (m05). */
    private inner class MarketsTooltip(private val goods: GoodsListing) : TooltipCreator {
        override fun isTooltipExpandable(tooltipParam: Any?): Boolean = false

        override fun getTooltipWidth(tooltipParam: Any?): Float = 450f

        override fun createTooltip(tooltip: TooltipMakerAPI, expanded: Boolean, tooltipParam: Any?) {
            tooltip.addPara(Text.get("proc.window.marketsTitle"), Misc.getHighlightColor(), 0f)
            val now = CampaignClock.now()
            val byMarket = goods.offers
                .groupBy { Triple(it.marketId, it.blackMarket, it.stale) }
                .map { (seller, offers) ->
                    val best = offers.minBy { it.unitPrice }
                    Triple(seller, offers.sumOf { it.available }, best)
                }
                .sortedBy { it.third.unitPrice }
            for ((seller, units, best) in byMarket.take(MARKETS_IN_TOOLTIP)) {
                val (id, black, stale) = seller
                val name = best.marketName ?: Markets.byId(id)?.name ?: id
                val label = if (black) Text.format("proc.blackMarket", name) else name
                if (isRecordedTime(best.seenAt)) {
                    val age = Counts.days(((now - best.seenAt).coerceAtLeast(0L).toDouble() / ChannelSnapshot.MS_PER_DAY).toFloat())
                    val tag = if (stale) Text.format("proc.intel.stale", age) else Text.format("proc.intel.seenAgo", age)
                    Text.para(tooltip, 3f, "proc.window.marketLineIntel", label, Misc.getWithDGS(units.toFloat()), Text.credits(best.unitPrice), Counts.days(stock.daysTo[id] ?: 0f), tag)
                } else {
                    Text.para(tooltip, 3f, "proc.window.marketLine", label, Misc.getWithDGS(units.toFloat()), Text.credits(best.unitPrice), Counts.days(stock.daysTo[id] ?: 0f))
                }
            }
            if (byMarket.size > MARKETS_IN_TOOLTIP) Text.para(tooltip, 3f, "proc.window.marketsMore", byMarket.size - MARKETS_IN_TOOLTIP)
        }
    }

    // --- the order -----------------------------------------------------------------------------

    private fun buildCart() {
        val scroll = cartElement?.externalScroller?.yOffset ?: 0f
        cartElement?.let { remove(it) }
        cartButtons.clear()
        val element = panel.createUIElement(cartWidth, bodyHeight, true)
        element.setForceProcessInput(true)
        val faction = Global.getSector().playerFaction
        element.addSectionHeading(Text.get("proc.window.order"), faction.baseUIColor, faction.darkUIColor, Alignment.MID, 0f)
        if (cart.isEmpty()) element.addPara(Text.get("proc.window.orderEmpty"), Misc.getGrayColor(), GAP)
        var total = 0f
        var load = CargoRoom(0f, 0f, 0f)
        var ships = 0
        for ((lineId, quantity) in cart.lines()) {
            val entry = entriesById[lineId] ?: continue
            total += entry.unitPrice * quantity
            val goods = stock.goods[lineId]
            if (goods == null) {
                ships++
            } else {
                load = CargoRoom(
                    load.cargo + goods.unitRoom.cargo * quantity,
                    load.fuel + goods.unitRoom.fuel * quantity,
                    load.personnel + goods.unitRoom.personnel * quantity,
                )
            }
            cartRow(element, entry, quantity)
        }
        if (!cart.isEmpty()) {
            Text.para(element, GAP * 1.5f, "proc.window.total", Text.credits(total))
            val credits = PlayerTreasury.credits()
            Text.para(
                element, 3f, "proc.window.credits", Text.credits(credits),
                highlight = if (credits >= total) Misc.getHighlightColor() else Misc.getNegativeHighlightColor(),
            )
            Text.para(
                element, 3f, "proc.window.room", DispatchText.room(load), DispatchText.room(room),
                highlight = if (room.holds(load)) Misc.getHighlightColor() else Misc.getNegativeHighlightColor(),
            )
            if (ships > 0) Text.para(element, 3f, "proc.window.towed", ships)
            val tolerance = (ModSettings.current.procurement.priceTolerance * 100f).roundToInt()
            val note = if (allowBlackMarkets) "proc.window.blackPriceNote" else "proc.window.priceNote"
            element.addPara(Text.format(note, tolerance), Misc.getGrayColor(), GAP)
        }
        panel.addUIElement(element).inTL(listWidth + GAP, bodyTop)
        element.externalScroller?.yOffset = scroll
        cartElement = element
    }

    private fun cartRow(list: TooltipMakerAPI, entry: CatalogEntry, quantity: Int) {
        val rowWidth = cartWidth - SCROLLBAR
        val row = panel.createCustomPanel(rowWidth, CART_ROW_HEIGHT, null)
        val ship = stock.ships.containsKey(entry.lineId)
        // One step each way; the list's larger steps add in bulk, and the name needs the room.
        val step = steps(entry.tab).first()
        val changes = if (ship) emptyList() else listOf(-step, step)
        val buttonWidth = if (entry.tab == CatalogTab.COMMODITIES) WIDE_BUTTON_WIDTH else SMALL_BUTTON_WIDTH
        val buttonsWidth = (changes.size + 1) * (buttonWidth + 2f)
        val text = row.createUIElement(rowWidth - buttonsWidth - 4f, CART_ROW_HEIGHT, false)
        text.setForceProcessInput(true)
        Text.para(text, 2f, "proc.window.cartLine", entry.name, quantity)
        text.addPara(Text.credits(entry.unitPrice * quantity), Misc.getGrayColor(), 0f)
        row.addUIElement(text).inTL(0f, 0f)

        val buttons = row.createUIElement(buttonsWidth, CART_ROW_HEIGHT, false)
        buttons.setForceProcessInput(true)
        var x = 0f
        for (change in changes) {
            val label = if (change > 0) Text.format("proc.window.add", change) else Text.format("proc.window.minus", -change)
            val button = buttons.addButton(label, null, buttonWidth, BUTTON_HEIGHT, 0f)
            button.position.inTL(x, (CART_ROW_HEIGHT - BUTTON_HEIGHT) / 2f)
            x += buttonWidth + 2f
            cartButtons += PolledButton(button) {
                cart.add(entry.lineId, change, maxUnits(entry))
                buildCart()
            }
        }
        val remove = buttons.addButton(Text.get("proc.window.remove"), null, buttonWidth, BUTTON_HEIGHT, 0f)
        remove.position.inTL(x, (CART_ROW_HEIGHT - BUTTON_HEIGHT) / 2f)
        cartButtons += PolledButton(remove) {
            cart.remove(entry.lineId)
            buildCart()
            if (ship) buildList(keepScroll = true)
        }
        row.addUIElement(buttons).inTR(0f, 0f)
        list.addCustom(row, ROW_PAD)
    }

    private companion object {
        const val MAX_WIDTH = 1240f
        const val MAX_HEIGHT = 720f
        const val GAP = 10f
        const val SEARCH_HEIGHT = 28f
        const val SEARCH_LABEL_WIDTH = 70f
        const val SEARCH_FIELD_WIDTH = 280f
        const val BLACK_MARKETS_WIDTH = 145f
        const val HIDE_HULLMODS_WIDTH = 180f
        const val TABS_HEIGHT = 30f
        const val TAB_WIDTH = 150f
        const val SORT_WIDTH = 90f
        const val ROW_HEIGHT = 48f
        const val CART_ROW_HEIGHT = 36f
        const val ROW_PAD = 3f
        const val ICON_SIZE = 44f

        /** Keeps names clear of the stack count the cargo icon draws past its own edge. */
        const val TEXT_INDENT = 10f
        const val PRICE_WIDTH = 90f
        const val ACTION_WIDTH = 56f
        const val SMALL_BUTTON_WIDTH = 46f
        const val WIDE_BUTTON_WIDTH = 60f
        const val BUTTON_HEIGHT = 22f
        const val SCROLLBAR = 20f
        const val MAX_ROWS = 120
        const val MARKETS_IN_TOOLTIP = 10
        const val SEARCH_DELAY = 0.25f
    }
}
