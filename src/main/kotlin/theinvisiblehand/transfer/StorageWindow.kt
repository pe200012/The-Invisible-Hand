package theinvisiblehand.transfer

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.BaseCustomDialogDelegate
import com.fs.starfarer.api.campaign.BaseCustomUIPanelPlugin
import com.fs.starfarer.api.campaign.CampaignFleetAPI
import com.fs.starfarer.api.campaign.CargoAPI
import com.fs.starfarer.api.campaign.CustomDialogDelegate.CustomDialogCallback
import com.fs.starfarer.api.campaign.CustomUIPanelPlugin
import com.fs.starfarer.api.campaign.SectorEntityToken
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
import theinvisiblehand.game.TravelTime
import theinvisiblehand.procurement.Counts
import theinvisiblehand.text.Text
import theinvisiblehand.ui.PolledButton
import theinvisiblehand.ui.UiSounds
import theinvisiblehand.ui.WindowKit
import kotlin.math.roundToInt

/**
 * The player's storages as a list: nearest first by [days], a search over what they hold, and the contents of
 * the one in focus. It picks one storage ([onPick]), several ([onPickMany], starting from [chosen]), or only
 * shows ([onPick] and [onPickMany] both null). [onClose] runs when the player leaves without picking.
 * [candidates] are the storages offered; [withEmpty] lists empty ones too, for a pick about what they will hold.
 * [distanceKey] words the distance in the focused storage's heading.
 */
class StorageWindow(
    private val onPick: ((MarketAPI) -> Unit)?,
    private val onClose: () -> Unit,
    private val days: (MarketAPI) -> Float,
    candidates: List<MarketAPI> = DispatchPricing.storageMarkets(),
    private val withEmpty: Boolean = false,
    private val confirmKey: String = "xfer.storages.transfer",
    private val distanceKey: String = "xfer.storages.where",
    chosen: List<String> = emptyList(),
    private val onPickMany: ((List<MarketAPI>) -> Unit)? = null,
) : BaseCustomDialogDelegate() {

    private val markets: Map<String, MarketAPI> = candidates.filter { it.primaryEntity != null }.associateBy { it.id }
    private val entries: List<StorageEntry> = markets.values.mapNotNull { entry(it) }
    private var hits: List<StorageHit> = StorageIndex.select(entries, "", withEmpty)

    /** The storages picked so far, in the order the player picked them; only with [onPickMany]. */
    private val picked: MutableList<String> = chosen.filter { it in markets }.toMutableList()
    private var focus: String? = picked.firstOrNull() ?: hits.firstOrNull()?.entry?.marketId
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
    private val picks: Boolean get() = onPick != null || onPickMany != null

    /** True when the window has no storage to show. */
    val isEmpty: Boolean get() = hits.isEmpty()

    override fun createCustomDialog(panel: CustomPanelAPI, callback: CustomDialogCallback?) {
        this.panel = panel
        buildSearch()
        buildList()
        buildDetail()
    }

    override fun hasCancelButton(): Boolean = picks

    override fun getConfirmText(): String = Text.get(if (picks) confirmKey else "xfer.storages.close")

    override fun getCancelText(): String = Text.get("xfer.storages.back")

    override fun customDialogConfirm() {
        UiSounds.confirm()
        onPickMany?.let { many -> return many(picked.mapNotNull { markets[it] }) }
        val pick = onPick ?: return onClose()
        val market = focus?.let { markets[it] } ?: return onClose()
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
                    // A search that hides the storage in focus leaves it picked; the first match takes the focus.
                    if (hits.none { it.entry.marketId == focus } && hits.isNotEmpty() && onPickMany != null) focus = hits.first().entry.marketId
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
        return StorageEntry(market.id, market.name, days(market), goods, ships)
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
        if (stocked.isNotEmpty()) {
            val totals = Text.format(
                "xfer.storages.totals", Counts.storages(stocked.size), Counts.units(stocked.sumOf { it.units }), Counts.ships(stocked.sumOf { it.ships.size }),
            )
            val summary = element.addPara(totals, Misc.getGrayColor(), 0f)
            summary.position.inTL(SEARCH_LABEL_WIDTH + SEARCH_FIELD_WIDTH + GAP, 6f)
        }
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
        val many = onPickMany != null
        val label = if (many && entry.marketId in picked) Text.format("xfer.storages.rowPicked", picked.indexOf(entry.marketId) + 1, entry.name) else entry.name
        val button = box.addAreaCheckbox(
            label, null, Misc.getBasePlayerColor(), Misc.getDarkPlayerColor(), Misc.getBrightPlayerColor(),
            rowWidth, ROW_HEIGHT, 0f, true,
        )
        button.isChecked = if (many) entry.marketId in picked else entry.marketId == focus
        rowButtons += PolledButton(button) {
            if (many && !picked.remove(entry.marketId)) picked += entry.marketId
            focus = entry.marketId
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
        val text = stats.addPara(line, Misc.getGrayColor(), 0f)
        text.setAlignment(Alignment.RMID)
        text.position.inTL(0f, (ROW_HEIGHT - text.position.height) / 2f).setSize(rowWidth / 2f - TEXT_INSET, text.position.height)
        row.addUIElement(stats).inTR(0f, 0f)
        list.addCustom(row, ROW_PAD)
    }

    // --- the storage in focus ------------------------------------------------------------------

    private fun buildDetail() {
        detailElement?.let { remove(it) }
        val element = panel.createUIElement(detailWidth, bodyHeight, true)
        element.setForceProcessInput(true) // or the game's own hover cards never show
        val id = focus
        val market = id?.let { markets[it] }
        val hit = hits.firstOrNull { it.entry.marketId == id } ?: entries.firstOrNull { it.marketId == id }?.let { StorageHit(it, emptyList(), emptyList()) }
        if (hit != null && market != null) detail(element, hit, market)
        panel.addUIElement(element).inTL(listWidth + GAP, bodyTop)
        detailElement = element
    }

    private fun detail(element: TooltipMakerAPI, hit: StorageHit, market: MarketAPI) {
        val entry = hit.entry
        val faction = market.faction
        element.addSectionHeading(entry.name, faction.baseUIColor, faction.darkUIColor, Alignment.MID, 0f)
        val where = market.primaryEntity?.containingLocation?.nameWithTypeShort ?: ""
        Text.para(element, GAP, distanceKey, where, Counts.days(entry.days))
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
        if (entry.goods.isEmpty() && entry.ships.isEmpty()) element.addPara(Text.get("xfer.storages.empty"), Misc.getGrayColor(), GAP * 1.5f)
    }

    /** A copy of [goods] to draw; the window never touches the storage itself. */
    private fun cargoOf(goods: List<StoredGoods>): CargoAPI {
        val cargo = Global.getFactory().createCargo(true)
        for (g in goods) cargo.addItems(CargoRules.itemType(g.key.kind), CargoRules.itemData(g.key), g.quantity)
        cargo.sort()
        return cargo
    }

    companion object {
        private const val MAX_WIDTH = 1180f
        private const val MAX_HEIGHT = 720f
        private const val GAP = 10f
        private const val SEARCH_HEIGHT = 28f
        private const val SEARCH_LABEL_WIDTH = 70f
        private const val SEARCH_FIELD_WIDTH = 300f
        private const val ROW_HEIGHT = 36f
        private const val ROW_PAD = 3f
        private const val TEXT_INSET = 10f
        private const val SCROLLBAR = 20f
        private const val MAX_STACKS = 1000
        private const val MAX_SHIPS = 500
        private const val SEARCH_DELAY = 0.25f

        /** Travel days from [from] to each storage, calibrated to [from]'s burn when it is a fleet. */
        fun daysFrom(from: SectorEntityToken): (MarketAPI) -> Float {
            val scale = if (from is CampaignFleetAPI) TravelTime.scale(from) else 1f
            return { RouteLocationCalculator.getTravelDays(from, it.primaryEntity) * scale }
        }
    }
}
