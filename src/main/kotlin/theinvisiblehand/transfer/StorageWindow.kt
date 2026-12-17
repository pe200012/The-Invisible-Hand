package theinvisiblehand.transfer

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.BaseCustomDialogDelegate
import com.fs.starfarer.api.campaign.BaseCustomUIPanelPlugin
import com.fs.starfarer.api.campaign.CampaignFleetAPI
import com.fs.starfarer.api.campaign.CargoAPI
import com.fs.starfarer.api.campaign.CustomDialogDelegate.CustomDialogCallback
import com.fs.starfarer.api.campaign.CustomUIPanelPlugin
import com.fs.starfarer.api.campaign.econ.MarketAPI
import com.fs.starfarer.api.impl.campaign.fleets.RouteLocationCalculator
import com.fs.starfarer.api.ui.Alignment
import com.fs.starfarer.api.ui.CustomPanelAPI
import com.fs.starfarer.api.ui.Fonts
import com.fs.starfarer.api.ui.PositionAPI
import com.fs.starfarer.api.ui.TextFieldAPI
import com.fs.starfarer.api.ui.TooltipMakerAPI
import com.fs.starfarer.api.util.Misc
import theinvisiblehand.core.dispatch.CargoKey
import theinvisiblehand.core.transfer.StorageEntry
import theinvisiblehand.core.transfer.StorageHit
import theinvisiblehand.core.transfer.StorageIndex
import theinvisiblehand.core.transfer.StoredGoods
import theinvisiblehand.core.transfer.StoredShip
import theinvisiblehand.dispatch.DispatchPricing
import theinvisiblehand.game.CargoRules
import theinvisiblehand.procurement.Counts
import theinvisiblehand.text.Text
import theinvisiblehand.ui.PolledButton
import theinvisiblehand.ui.WindowKit
import kotlin.math.roundToInt

/**
 * The storage overview: the player's stocked storages, nearest to [fleet] first, a search over what they hold,
 * and the contents of the one selected. With [onPick], Confirm hands the selected storage over; without it the
 * window only shows. [onClose] runs when the player leaves it otherwise. [withEmpty] lists empty storages too,
 * for a pick that is about what they will hold; storages in [exclude] are left out.
 */
class StorageWindow(
    private val fleet: CampaignFleetAPI,
    private val onPick: ((MarketAPI) -> Unit)?,
    private val onClose: () -> Unit,
    private val withEmpty: Boolean = false,
    private val confirmKey: String = "xfer.storages.moveFrom",
    exclude: Set<String> = emptySet(),
) : BaseCustomDialogDelegate() {

    private val markets: Map<String, MarketAPI> = DispatchPricing.storageMarkets().filter { it.id !in exclude }.associateBy { it.id }
    private val entries: List<StorageEntry> = markets.values.mapNotNull { entry(it) }
    private var hits: List<StorageHit> = StorageIndex.select(entries, "", withEmpty)
    private var selected: String? = hits.firstOrNull()?.entry?.marketId
    private var query = ""
    private var sinceTyping = -1f

    private lateinit var panel: CustomPanelAPI
    private var field: TextFieldAPI? = null
    private var listElement: TooltipMakerAPI? = null
    private var detailElement: TooltipMakerAPI? = null
    private val rowButtons = ArrayList<PolledButton>()
    private val plugin = Plugin()

    val width: Float = minOf(MAX_WIDTH, Global.getSettings().screenWidth - 80f)
    val height: Float = minOf(MAX_HEIGHT, Global.getSettings().screenHeight - 200f)
    private val listWidth = (width * 0.4f).roundToInt().toFloat()
    private val detailWidth = width - listWidth - GAP
    private val bodyTop = SEARCH_HEIGHT + GAP
    private val bodyHeight = height - bodyTop

    /** True when the window has no storage to show. */
    val isEmpty: Boolean get() = hits.isEmpty()

    override fun createCustomDialog(panel: CustomPanelAPI, callback: CustomDialogCallback?) {
        this.panel = panel
        buildSearch()
        buildList()
        buildDetail()
    }

    override fun hasCancelButton(): Boolean = onPick != null

    override fun getConfirmText(): String = Text.get(if (onPick != null) confirmKey else "xfer.storages.close")

    override fun getCancelText(): String = Text.get("xfer.storages.back")

    override fun customDialogConfirm() {
        val pick = onPick ?: return onClose()
        val market = selected?.let { markets[it] } ?: return onClose()
        pick(market)
    }

    override fun customDialogCancel() = onClose()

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
                if (sinceTyping >= SEARCH_DELAY) {
                    sinceTyping = -1f
                    hits = StorageIndex.select(entries, query, withEmpty)
                    if (hits.none { it.entry.marketId == selected }) selected = hits.firstOrNull()?.entry?.marketId
                    buildList()
                    buildDetail()
                }
            }
            // A click takes the focus off the search; a player who was typing goes on typing. Unfocused, keys
            // reach the window's shortcuts, as Confirm's [G].
            val typing = field?.hasFocus() == true
            if (WindowKit.pollPressed(listOf(rowButtons)) && typing) field?.grabFocus(false)
        }
    }

    // --- what the storages hold ----------------------------------------------------------------

    private fun entry(market: MarketAPI): StorageEntry? {
        val storage = Misc.getStorageCargo(market) ?: return null
        val entity = market.primaryEntity ?: return null
        val names = HashMap<CargoKey, String>()
        for (stack in storage.stacksCopy) CargoRules.keyOf(stack)?.let { names.putIfAbsent(it, stack.displayName) }
        val goods = CargoRules.quantities(storage).map { (key, quantity) ->
            val name = names[key] ?: DispatchPricing.displayName(key)
            StoredGoods(key, name, quantity, name.lowercase())
        }
        val ships = storage.mothballedShips?.membersListCopy.orEmpty().map { member ->
            val hull = member.hullSpec
            StoredShip(member.id, TransferText.shipLabel(member), "${member.shipName} ${hull.hullNameWithDashClass} ${hull.designation}".lowercase())
        }
        return StorageEntry(market.id, market.name, RouteLocationCalculator.getTravelDays(fleet, entity), goods, ships)
    }

    // --- search row ----------------------------------------------------------------------------

    private fun buildSearch() {
        val element = panel.createUIElement(width, SEARCH_HEIGHT, false)
        element.setForceProcessInput(true)
        val label = element.addPara(Text.get("proc.window.search"), Misc.getHighlightColor(), 0f)
        label.position.inTL(0f, 6f)
        val input = element.addTextField(SEARCH_FIELD_WIDTH, SEARCH_HEIGHT - 4f, Fonts.DEFAULT_SMALL, 0f)
        input.position.inTL(SEARCH_LABEL_WIDTH, 0f)
        input.isHandleCtrlV = true
        input.isUndoOnEscape = false
        field = input
        val stocked = entries.filter { it.goods.isNotEmpty() || it.ships.isNotEmpty() }
        val totals = Text.format(
            "xfer.storages.totals", Counts.storages(stocked.size), Counts.units(stocked.sumOf { it.units }), Counts.ships(stocked.sumOf { it.ships.size }),
        )
        val summary = element.addPara(totals, Misc.getGrayColor(), 0f)
        summary.position.inTL(SEARCH_LABEL_WIDTH + SEARCH_FIELD_WIDTH + GAP, 6f)
        panel.addUIElement(element).inTL(0f, 0f)
    }

    /** A scrolling element sits inside its scroller, which is what the panel holds. */
    private fun remove(element: TooltipMakerAPI) = panel.removeComponent(element.externalScroller ?: element)

    // --- the storages --------------------------------------------------------------------------

    private fun buildList() {
        listElement?.let { remove(it) }
        rowButtons.clear()
        val element = panel.createUIElement(listWidth, bodyHeight, true)
        element.setForceProcessInput(true)
        if (hits.isEmpty()) element.addPara(Text.get(if (query.isBlank()) "xfer.storages.none" else "xfer.storages.noMatch"), Misc.getGrayColor(), 0f)
        for (hit in hits) row(element, hit)
        panel.addUIElement(element).inTL(0f, bodyTop)
        listElement = element
    }

    private fun row(list: TooltipMakerAPI, hit: StorageHit) {
        val rowWidth = listWidth - SCROLLBAR
        val row = panel.createCustomPanel(rowWidth, ROW_HEIGHT, null)
        val entry = hit.entry
        val box = row.createUIElement(rowWidth, ROW_HEIGHT, false)
        box.setForceProcessInput(true)
        val button = box.addAreaCheckbox(
            entry.name, null, Misc.getBasePlayerColor(), Misc.getDarkPlayerColor(), Misc.getBrightPlayerColor(),
            rowWidth, ROW_HEIGHT, 0f, true,
        )
        button.isChecked = entry.marketId == selected
        rowButtons += PolledButton(button) {
            selected = entry.marketId
            buildList()
            buildDetail()
        }
        row.addUIElement(box).inTL(0f, 0f)

        // Drawn over the button's right half; it takes no input, so clicks reach the button.
        val stats = row.createUIElement(rowWidth / 2f, ROW_HEIGHT, false)
        val line = if (hit.matches > 0) {
            Text.format("xfer.storages.rowMatches", hit.matches, Counts.days(entry.days))
        } else {
            Text.format("xfer.storages.rowStats", Counts.units(entry.units), Counts.ships(entry.ships.size), Counts.days(entry.days))
        }
        val label = stats.addPara(line, Misc.getGrayColor(), 0f)
        label.setAlignment(Alignment.RMID)
        label.position.inTL(0f, (ROW_HEIGHT - label.position.height) / 2f).setSize(rowWidth / 2f - TEXT_INSET, label.position.height)
        row.addUIElement(stats).inTR(0f, 0f)
        list.addCustom(row, ROW_PAD)
    }

    // --- the selected storage ------------------------------------------------------------------

    private fun buildDetail() {
        detailElement?.let { remove(it) }
        val element = panel.createUIElement(detailWidth, bodyHeight, true)
        element.setForceProcessInput(true) // or the game's own hover cards never show
        val hit = hits.firstOrNull { it.entry.marketId == selected }
        val market = selected?.let { markets[it] }
        if (hit != null && market != null) detail(element, hit, market)
        panel.addUIElement(element).inTL(listWidth + GAP, bodyTop)
        detailElement = element
    }

    private fun detail(element: TooltipMakerAPI, hit: StorageHit, market: MarketAPI) {
        val entry = hit.entry
        val faction = market.faction
        element.addSectionHeading(entry.name, faction.baseUIColor, faction.darkUIColor, Alignment.MID, 0f)
        val where = market.primaryEntity?.containingLocation?.nameWithTypeShort ?: ""
        Text.para(element, GAP, "xfer.storages.where", where, Counts.days(entry.days))
        val storage = Misc.getStorageCargo(market) ?: return
        val members = storage.mothballedShips?.membersListCopy.orEmpty()

        if (hit.matches > 0) {
            Text.para(element, GAP * 1.5f, "xfer.storages.matching", query.trim())
            if (hit.goods.isNotEmpty()) element.showCargo(cargoOf(hit.goods), MAX_STACKS, true, GAP / 2f)
            if (hit.ships.isNotEmpty()) {
                val ids = hit.ships.map { it.memberId }.toSet()
                element.showShips(members.filter { it.id in ids }, MAX_SHIPS, true, GAP / 2f)
            }
        }
        if (entry.goods.isNotEmpty()) {
            Text.para(element, GAP * 1.5f, "xfer.storages.goods", Counts.units(entry.units))
            element.showCargo(cargoOf(entry.goods), MAX_STACKS, true, GAP / 2f)
        }
        if (entry.ships.isNotEmpty()) {
            Text.para(element, GAP * 1.5f, "xfer.storages.ships", Counts.ships(entry.ships.size))
            element.showShips(members, MAX_SHIPS, true, GAP / 2f)
        }
    }

    /** A copy of [goods] to draw; the window never touches the storage itself. */
    private fun cargoOf(goods: List<StoredGoods>): CargoAPI {
        val cargo = Global.getFactory().createCargo(true)
        for (g in goods) cargo.addItems(CargoRules.itemType(g.key.kind), CargoRules.itemData(g.key), g.quantity)
        cargo.sort()
        return cargo
    }

    private companion object {
        const val MAX_WIDTH = 1180f
        const val MAX_HEIGHT = 720f
        const val GAP = 10f
        const val SEARCH_HEIGHT = 28f
        const val SEARCH_LABEL_WIDTH = 70f
        const val SEARCH_FIELD_WIDTH = 300f
        const val ROW_HEIGHT = 36f
        const val ROW_PAD = 3f
        const val TEXT_INSET = 10f
        const val SCROLLBAR = 20f
        const val MAX_STACKS = 1000
        const val MAX_SHIPS = 500
        const val SEARCH_DELAY = 0.25f
    }
}
