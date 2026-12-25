package theinvisiblehand.procurement

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.BaseCustomDialogDelegate
import com.fs.starfarer.api.campaign.BaseCustomUIPanelPlugin
import com.fs.starfarer.api.campaign.CustomDialogDelegate.CustomDialogCallback
import com.fs.starfarer.api.campaign.CustomUIPanelPlugin
import com.fs.starfarer.api.ui.ButtonAPI
import com.fs.starfarer.api.ui.CustomPanelAPI
import com.fs.starfarer.api.ui.Fonts
import com.fs.starfarer.api.ui.PositionAPI
import com.fs.starfarer.api.ui.TextFieldAPI
import com.fs.starfarer.api.ui.TooltipMakerAPI
import com.fs.starfarer.api.util.Misc
import theinvisiblehand.core.dispatch.CargoKind
import theinvisiblehand.core.procurement.Catalog
import theinvisiblehand.core.procurement.CatalogTab
import theinvisiblehand.text.Text
import theinvisiblehand.ui.PolledButton
import theinvisiblehand.ui.UiSounds
import theinvisiblehand.ui.WindowKit

/**
 * Static rare-item specification picker sourced exclusively from `Global.getSettings()` specs
 * (zero market, price, or stock reads). Allows creating wishes in Extended Mode even before any
 * port intel snapshot exists (M22).
 */
class WishSpecWindow(
    private val specs: List<StaticWishSpec>,
    defaultAllowBlackMarkets: Boolean,
    private val onPick: (StaticWishSpec, Int, Float, Int, Int, Boolean) -> Unit,
    private val onClose: () -> Unit,
) : BaseCustomDialogDelegate() {

    private val tabsOrder = listOf(CatalogTab.SHIPS, CatalogTab.WEAPONS, CatalogTab.FIGHTERS, CatalogTab.ITEMS)
    private var tab = tabsOrder.firstOrNull { t -> specs.any { it.tab == t } } ?: CatalogTab.WEAPONS
    private var query = ""
    private var sinceTyping = -1f
    private var allowBlackMarkets = defaultAllowBlackMarkets
    private var hideKnownHullmods = false
    private var minDMods = 0
    private var maxDMods = -1
    private var statusText = Text.get("proc.wish.staticHint")

    private lateinit var panel: CustomPanelAPI
    private var searchField: TextFieldAPI? = null
    private var priceField: TextFieldAPI? = null
    private var headerElement: TooltipMakerAPI? = null
    private var controlsElement: TooltipMakerAPI? = null
    private var dmodControlsElement: TooltipMakerAPI? = null
    private var tabsElement: TooltipMakerAPI? = null
    private var listElement: TooltipMakerAPI? = null
    private var statusElement: TooltipMakerAPI? = null
    private val topButtons = ArrayList<PolledButton>()
    private val tabButtons = ArrayList<PolledButton>()
    private val listButtons = ArrayList<PolledButton>()
    private val plugin = Plugin()

    val width: Float = minOf(MAX_WIDTH, Global.getSettings().screenWidth - 80f)
    val height: Float = minOf(MAX_HEIGHT, Global.getSettings().screenHeight - 200f)
    private val bodyTop = HEADER_HEIGHT + CONTROLS_HEIGHT * 2 + TABS_HEIGHT + GAP
    private val bodyHeight = height - bodyTop - STATUS_HEIGHT

    override fun createCustomDialog(panel: CustomPanelAPI, callback: CustomDialogCallback?) {
        this.panel = panel
        buildHeaderAndControls()
        buildTabs()
        buildList()
        buildStatus()
    }

    override fun hasCancelButton(): Boolean = false

    override fun getConfirmText(): String = Text.get("proc.wish.staticDone")

    override fun customDialogConfirm() {
        UiSounds.confirm()
        onClose()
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
            val text = searchField?.text.orEmpty()
            if (text != query) {
                query = text
                sinceTyping = 0f
            }
            if (sinceTyping >= 0f) {
                sinceTyping += amount
                if (sinceTyping >= SEARCH_DELAY) applySearch()
            }
            if (WindowKit.pollPressed(listOf(topButtons, tabButtons, listButtons))) {
                searchField?.grabFocus(false)
            }
        }
    }

    private fun applySearch() {
        sinceTyping = -1f
        val counts = countsByTab()
        if (counts.getValue(tab) == 0) tabsOrder.firstOrNull { counts.getValue(it) > 0 }?.let { tab = it }
        buildTabs()
        buildList()
    }

    private fun isVisibleSpec(spec: StaticWishSpec): Boolean {
        if (!hideKnownHullmods) return true
        if (spec.kind != CargoKind.SPECIAL || spec.specIdOrBaseHull != Stock.MODSPEC_ITEM_ID || spec.data.isNullOrEmpty()) return true
        return Global.getSector().playerFaction?.knowsHullMod(spec.data) != true
    }

    private fun countsByTab(): Map<CatalogTab, Int> {
        val tokens = Catalog.tokens(query)
        val out = tabsOrder.associateWith { 0 }.toMutableMap()
        for (spec in specs) {
            if (isVisibleSpec(spec) && tokens.all { it in spec.searchText }) out[spec.tab] = out.getValue(spec.tab) + 1
        }
        return out
    }

    private fun buildHeaderAndControls() {
        val header = panel.createUIElement(width, HEADER_HEIGHT, false)
        header.addPara(Text.get("proc.wish.staticTitle"), Misc.getHighlightColor(), 2f)
        panel.addUIElement(header).inTL(0f, 0f)
        headerElement = header

        val row = panel.createUIElement(width, CONTROLS_HEIGHT, false)
        row.setForceProcessInput(true)
        var x = 0f
        val searchLbl = row.addPara(Text.get("proc.window.search"), Misc.getHighlightColor(), 0f)
        searchLbl.position.inTL(x, 6f)
        x += 58f
        val input = row.addTextField(230f, CONTROLS_HEIGHT - 4f, Fonts.DEFAULT_SMALL, 0f)
        input.position.inTL(x, 0f)
        input.isHandleCtrlV = true
        input.isUndoOnEscape = false
        input.grabFocus(false)
        searchField = input
        x += 230f + GAP

        val capText = Text.get("proc.wish.staticCapLabel")
        val capLbl = row.addPara(capText, Misc.getGrayColor(), 0f)
        val capLblW = row.computeStringWidth(capText) + 6f
        capLbl.position.inTL(x, 6f)
        x += capLblW
        val capInput = row.addTextField(100f, CONTROLS_HEIGHT - 4f, Fonts.DEFAULT_SMALL, 0f)
        capInput.position.inTL(x, 0f)
        capInput.text = "0"
        capInput.isUndoOnEscape = false
        priceField = capInput
        x += 100f + GAP

        val bm = checkbox(row, Text.get("proc.wish.staticBlackMarkets"), allowBlackMarkets, 145f)
        bm.position.inTL(x, 0f)
        topButtons += PolledButton(bm, switch = true) { allowBlackMarkets = bm.isChecked }
        x += 145f + GAP

        val hideHm = checkbox(row, Text.get("proc.window.hideKnownHullmods"), hideKnownHullmods, 180f)
        hideHm.position.inTL(x, 0f)
        topButtons += PolledButton(hideHm, switch = true) {
            hideKnownHullmods = hideHm.isChecked
            buildTabs()
            buildList()
        }
        panel.addUIElement(row).inTL(0f, HEADER_HEIGHT)
        controlsElement = row

        val dRow = panel.createUIElement(width, CONTROLS_HEIGHT, false)
        dRow.setForceProcessInput(true)
        var dx = 0f
        val minText = Text.get("proc.wish.staticMinDModLabel")
        val minLbl = dRow.addPara(minText, Misc.getGrayColor(), 0f)
        val minW = dRow.computeStringWidth(minText) + 6f
        minLbl.position.inTL(dx, 6f)
        dx += minW
        for (value in listOf(0, 1, 2, 3)) {
            val btn = checkbox(dRow, value.toString(), minDMods == value, 32f)
            btn.position.inTL(dx, 0f)
            dx += 35f
            topButtons += PolledButton(btn, switch = true) {
                minDMods = value
                if (maxDMods in 0 until minDMods) maxDMods = minDMods
                rebuildHeader()
            }
        }
        dx += GAP
        val maxText = Text.get("proc.wish.staticDModLabel")
        val maxLbl = dRow.addPara(maxText, Misc.getGrayColor(), 0f)
        val maxW = dRow.computeStringWidth(maxText) + 6f
        maxLbl.position.inTL(dx, 6f)
        dx += maxW
        val dmodChoices = listOf(-1 to Text.get("proc.wish.staticDModAny"), 0 to "0", 1 to "1", 2 to "2", 3 to "3", 4 to "4", 5 to "5")
        for ((value, label) in dmodChoices) {
            val w = if (value == -1) 54f else 32f
            val btn = checkbox(dRow, label, maxDMods == value, w)
            btn.position.inTL(dx, 0f)
            dx += w + 3f
            topButtons += PolledButton(btn, switch = true) {
                maxDMods = value
                if (maxDMods in 0 until minDMods) minDMods = maxDMods
                rebuildHeader()
            }
        }
        panel.addUIElement(dRow).inTL(0f, HEADER_HEIGHT + CONTROLS_HEIGHT)
        dmodControlsElement = dRow
    }

    private fun rebuildHeader() {
        val currentQuery = searchField?.text.orEmpty()
        val currentPrice = priceField?.text ?: "0"
        topButtons.clear()
        headerElement?.let { panel.removeComponent(it) }
        controlsElement?.let { panel.removeComponent(it) }
        dmodControlsElement?.let { panel.removeComponent(it) }
        buildHeaderAndControls()
        searchField?.text = currentQuery
        priceField?.text = currentPrice
    }

    private fun buildTabs() {
        tabsElement?.let { panel.removeComponent(it) }
        tabButtons.clear()
        val element = panel.createUIElement(width, TABS_HEIGHT, false)
        element.setForceProcessInput(true)
        val counts = countsByTab()
        var x = 0f
        for (t in tabsOrder) {
            val label = Text.format("proc.window.tab", Text.get("proc.tab.${t.name}"), counts.getValue(t))
            val btn = checkbox(element, label, t == tab, TAB_WIDTH)
            btn.position.inTL(x, 0f)
            x += TAB_WIDTH + 4f
            tabButtons += PolledButton(btn, switch = true) {
                tab = t
                sinceTyping = -1f
                buildTabs()
                buildList()
            }
        }
        panel.addUIElement(element).inTL(0f, HEADER_HEIGHT + CONTROLS_HEIGHT * 2 + 2f)
        tabsElement = element
    }

    private fun buildList() {
        listElement?.let { panel.removeComponent(it.externalScroller ?: it) }
        listButtons.clear()
        val element = panel.createUIElement(width, bodyHeight, true)
        element.setForceProcessInput(true)
        val tokens = Catalog.tokens(query)
        val hits = specs.filter { it.tab == tab && isVisibleSpec(it) && tokens.all { tok -> tok in it.searchText } }
        if (hits.isEmpty()) element.addPara(Text.get("proc.window.none"), Misc.getGrayColor(), 0f)
        for (spec in hits.take(MAX_ROWS)) row(element, spec)
        if (hits.size > MAX_ROWS) element.addPara(Text.format("proc.window.more", MAX_ROWS, hits.size), Misc.getGrayColor(), GAP)
        panel.addUIElement(element).inTL(0f, bodyTop)
        listElement = element
    }

    private fun row(list: TooltipMakerAPI, spec: StaticWishSpec) {
        val rowWidth = width - SCROLLBAR
        val row = panel.createCustomPanel(rowWidth, ROW_HEIGHT, null)
        val icon = row.createUIElement(ICON_SIZE, ROW_HEIGHT, false)
        val sprite = spec.spriteName
        if (!sprite.isNullOrBlank()) {
            val img = Global.getSettings().getSprite(sprite)
            val w = img.width.takeIf { it > 0f } ?: (ICON_SIZE - 4f)
            val h = img.height.takeIf { it > 0f } ?: (ICON_SIZE - 4f)
            val scale = minOf((ICON_SIZE - 4f) / w, (ICON_SIZE - 4f) / h)
            icon.addImage(sprite, w * scale, h * scale, (ROW_HEIGHT - h * scale) / 2f)
        }
        row.addUIElement(icon).inTL(0f, 0f)

        val actionsWidth = if (spec.kind == null) ACTION_WIDTH else ACTION_WIDTH * 2 + 4f
        val text = row.createUIElement(rowWidth - ICON_SIZE - actionsWidth - GAP * 2, ROW_HEIGHT, false)
        text.addPara(spec.name, Misc.getTextColor(), 8f)
        row.addUIElement(text).inTL(ICON_SIZE + GAP, 0f)

        val actions = row.createUIElement(actionsWidth, ROW_HEIGHT, false)
        actions.setForceProcessInput(true)
        val add1 = actions.addButton(Text.get("proc.wish.staticAdd"), null, ACTION_WIDTH, BUTTON_HEIGHT, 0f)
        add1.position.inTL(0f, (ROW_HEIGHT - BUTTON_HEIGHT) / 2f)
        listButtons += PolledButton(add1) { pick(spec, 1) }
        if (spec.kind != null) {
            val add5 = actions.addButton(Text.get("proc.wish.staticAdd5"), null, ACTION_WIDTH, BUTTON_HEIGHT, 0f)
            add5.position.inTL(ACTION_WIDTH + 4f, (ROW_HEIGHT - BUTTON_HEIGHT) / 2f)
            listButtons += PolledButton(add5) { pick(spec, 5) }
        }
        row.addUIElement(actions).inTR(0f, 0f)
        list.addCustom(row, 2f)
    }

    private fun pick(spec: StaticWishSpec, qty: Int) {
        val raw = priceField?.text?.trim().orEmpty()
        val parsed = if (raw.isEmpty()) 0f else raw.toFloatOrNull()
        if (parsed == null || !parsed.isFinite() || parsed < 0f) {
            statusText = Text.get("proc.wish.staticInvalidPrice")
            buildStatus()
            return
        }
        onPick(spec, qty, parsed, minDMods, maxDMods, allowBlackMarkets)
        statusText = Text.format("proc.wish.staticAdded", spec.name, if (spec.kind == null) 1 else qty)
        buildStatus()
    }

    private fun buildStatus() {
        statusElement?.let { panel.removeComponent(it) }
        val element = panel.createUIElement(width, STATUS_HEIGHT, false)
        element.addPara(statusText, Misc.getHighlightColor(), 4f)
        panel.addUIElement(element).inTL(0f, height - STATUS_HEIGHT)
        statusElement = element
    }

    private fun checkbox(element: TooltipMakerAPI, label: String, checked: Boolean, width: Float): ButtonAPI {
        val btn = element.addAreaCheckbox(
            label, null, Misc.getBasePlayerColor(), Misc.getDarkPlayerColor(), Misc.getBrightPlayerColor(),
            width, TABS_HEIGHT - 4f, 0f,
        )
        btn.isChecked = checked
        return btn
    }

    private companion object {
        const val MAX_WIDTH = 1040f
        const val MAX_HEIGHT = 680f
        const val GAP = 10f
        const val HEADER_HEIGHT = 24f
        const val CONTROLS_HEIGHT = 28f
        const val TABS_HEIGHT = 30f
        const val STATUS_HEIGHT = 24f
        const val TAB_WIDTH = 150f
        const val ROW_HEIGHT = 40f
        const val ICON_SIZE = 36f
        const val ACTION_WIDTH = 72f
        const val BUTTON_HEIGHT = 22f
        const val SCROLLBAR = 20f
        const val MAX_ROWS = 120
        const val SEARCH_DELAY = 0.25f
    }
}
