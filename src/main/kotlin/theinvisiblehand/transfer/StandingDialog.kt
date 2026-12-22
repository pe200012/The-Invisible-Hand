package theinvisiblehand.transfer

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.CampaignFleetAPI
import com.fs.starfarer.api.campaign.CargoAPI
import com.fs.starfarer.api.campaign.CargoPickerListener
import com.fs.starfarer.api.campaign.CargoStackAPI
import com.fs.starfarer.api.campaign.InteractionDialogAPI
import com.fs.starfarer.api.campaign.InteractionDialogPlugin
import com.fs.starfarer.api.campaign.econ.MarketAPI
import com.fs.starfarer.api.campaign.rules.MemoryAPI
import com.fs.starfarer.api.combat.EngagementResultAPI
import com.fs.starfarer.api.ui.TooltipMakerAPI
import com.fs.starfarer.api.util.Misc
import org.lwjgl.input.Keyboard
import theinvisiblehand.config.ModSettings
import theinvisiblehand.core.dispatch.CargoKey
import theinvisiblehand.core.dispatch.CargoKind
import theinvisiblehand.core.dispatch.DispatchMode
import theinvisiblehand.core.dispatch.DispatchRules
import theinvisiblehand.core.transfer.StandingKind
import theinvisiblehand.core.transfer.StandingLine
import theinvisiblehand.core.transfer.StandingSchedule
import theinvisiblehand.core.transfer.StandingTransfer
import theinvisiblehand.dispatch.DispatchPricing
import theinvisiblehand.game.CampaignClock
import theinvisiblehand.game.CargoRules
import theinvisiblehand.game.Markets
import theinvisiblehand.logistics.Stockpiles
import theinvisiblehand.procurement.Counts
import theinvisiblehand.text.Text
import theinvisiblehand.ui.UiSounds

/** A standing transfer being put together or changed; kept per task group while the player is away from it. */
internal class StandingDraft(val kind: StandingKind, val editingId: String?) {
    val sources = ArrayList<String>()
    var destination: String? = null
    var intoStockpile = false
    var reorderRatio = 0.5f
    var picks: Map<CargoKey, Float> = emptyMap()
    var ships = false
    var schedule = StandingSchedule.EVERY_30_DAYS

    companion object {
        /** A draft that changes [s], filled in from it. */
        fun of(s: StandingTransfer) = StandingDraft(s.kind, s.id).also { d ->
            d.sources += s.sources
            d.destination = s.destinationMarketId
            d.intoStockpile = s.intoStockpile
            d.reorderRatio = s.reorderRatio
            d.picks = if (s.kind == StandingKind.GATHER && s.everything) emptyMap() else s.lines.associate { it.key to it.amount }
            d.ships = s.ships
            d.schedule = s.schedule
        }
    }
}

/**
 * The standing transfers of one task group: new ones of the three kinds, the ones it has with Run now, Pause
 * or Resume, Call off, Change and Delete, and the steps of putting one together. Options keep their places;
 * what cannot be used is greyed out with the reason in its tooltip. [back] returns to the menu this one came
 * from. One left half done waits: its New option, or its Change, picks it up again.
 */
class StandingDialog(private val fleet: CampaignFleetAPI, private val back: () -> Unit) : InteractionDialogPlugin {

    private enum class Menu { NEW_GATHER, NEW_CLEAR, NEW_TOP_UP, BACK }

    private data class Manage(val id: String)

    private enum class Act { RUN_NOW, PAUSE, CALL_OFF, CHANGE, DELETE, LIST }

    private enum class Build { DESTINATION, STOCKPILE, SOURCES, PICK_GOODS, REORDER, SHIPS, SCHEDULE, CONFIRM, LIST }

    private data class PickSchedule(val schedule: StandingSchedule)

    private data class PickStockpile(val marketId: String)

    private object BuilderMenu

    private lateinit var dialog: InteractionDialogAPI
    private val manager get() = TransferManager.get()
    private var managed: String? = null
    private var described = false

    /** The standing transfer being put together; null while the list or a standing transfer is shown. */
    private var draft: StandingDraft? = null

    override fun init(dialog: InteractionDialogAPI) {
        this.dialog = dialog
        showList()
    }

    /** The draft left unfinished for a new standing transfer of [kind], if any. */
    private fun unfinished(kind: StandingKind): StandingDraft? = manager.standingDraft(fleet.id)?.takeIf { it.kind == kind && it.editingId == null }

    private fun startNew(kind: StandingKind) = startBuilding(unfinished(kind) ?: StandingDraft(kind, null))

    override fun optionSelected(optionText: String?, optionData: Any?) {
        when (optionData) {
            Menu.NEW_GATHER -> startNew(StandingKind.GATHER)
            Menu.NEW_CLEAR -> startNew(StandingKind.CLEAR)
            Menu.NEW_TOP_UP -> startNew(StandingKind.TOP_UP)
            Menu.BACK -> back()
            is Manage -> showManage(optionData.id)
            is Act -> act(optionData)
            is Build -> build(optionData)
            is PickSchedule -> {
                draft?.schedule = optionData.schedule
                showBuilder()
            }
            is PickStockpile -> setStockpile(optionData.marketId)
            BuilderMenu -> showBuilder()
        }
    }

    // --- the group's standing transfers --------------------------------------------------------

    private fun showList() {
        managed = null
        draft = null
        val mine = manager.standingOf(fleet.id)
        if (!described) {
            described = true
            val text = dialog.textPanel
            if (mine.isEmpty()) {
                text.addPara(Text.get("xfer.standing.dialog.none"))
            } else if (mine.size > 1) {
                // One standing transfer needs no summary: its own screen shows it in full.
                val info = text.beginTooltip()
                for ((i, s) in mine.withIndex()) {
                    info.addPara(StandingText.title(s), Misc.getHighlightColor(), if (i == 0) 0f else PARAGRAPH)
                    info.addPara(StandingText.status(s), Misc.getGrayColor(), LINE)
                }
                text.addTooltip()
            }
        }
        val options = dialog.optionPanel
        options.clearOptions()
        for ((menu, kind, key) in listOf(
            Triple(Menu.NEW_GATHER, StandingKind.GATHER, "newGather"),
            Triple(Menu.NEW_CLEAR, StandingKind.CLEAR, "newClear"),
            Triple(Menu.NEW_TOP_UP, StandingKind.TOP_UP, "newTopUp"),
        )) {
            val label = Text.get("xfer.standing.dialog.option.$key")
            val shown = if (unfinished(kind) != null) Text.format("xfer.standing.dialog.option.unfinished", label) else label
            options.addOption(shown, menu, Text.get("xfer.standing.dialog.option.${key}Tip"))
        }
        if (mine.size >= MAX_LISTED) {
            for (m in listOf(Menu.NEW_GATHER, Menu.NEW_CLEAR, Menu.NEW_TOP_UP)) {
                options.setEnabled(m, false)
                options.setTooltip(m, Text.format("xfer.standing.dialog.full", MAX_LISTED))
            }
        }
        for (s in mine.take(MAX_LISTED)) {
            val option = Manage(s.id)
            options.addOption(Text.format("xfer.standing.dialog.option.manage", StandingText.title(s)), option)
            options.addOptionTooltipAppender(option) { info, _ ->
                info.addPara(StandingText.status(s), if (s.paused) Misc.getNegativeHighlightColor() else Misc.getHighlightColor(), 0f)
                StandingText.describe(info, s, null, PARAGRAPH)
            }
        }
        options.addOption(Text.get("xfer.dialog.option.back"), Menu.BACK)
        options.setShortcut(Menu.BACK, Keyboard.KEY_ESCAPE, false, false, false, true)
    }

    /** [describe] is false when the text panel already shows [id] as it is. */
    private fun showManage(id: String, describe: Boolean = true) {
        val s = manager.standing(id) ?: return showList()
        managed = id
        if (describe) {
            val info = dialog.textPanel.beginTooltip()
            info.addPara(StandingText.title(s), Misc.getHighlightColor(), 0f)
            info.addPara(StandingText.status(s), if (s.paused) Misc.getNegativeHighlightColor() else Misc.getGrayColor(), LINE)
            StandingText.describe(info, s, null, PARAGRAPH)
            dialog.textPanel.addTooltip()
        }
        val options = dialog.optionPanel
        options.clearOptions()
        val running = manager.order(s.runOrderId) != null

        options.addOption(Text.get("xfer.standing.button.runNow"), Act.RUN_NOW, Text.get("xfer.standing.dialog.option.runNowTip"))
        val noRun = when {
            running -> Text.get("xfer.standing.dialog.option.runNowRunning")
            !manager.standingHasWork(s) -> Text.get("xfer.standing.dialog.option.runNowNothing")
            else -> null
        }
        if (noRun != null) {
            options.setEnabled(Act.RUN_NOW, false)
            options.setTooltip(Act.RUN_NOW, noRun)
        }

        if (s.paused) {
            options.addOption(Text.get("xfer.standing.button.resume"), Act.PAUSE)
        } else {
            options.addOption(Text.get("xfer.standing.button.pause"), Act.PAUSE, Text.get("xfer.standing.dialog.option.pauseTip"))
        }

        options.addOption(Text.get("xfer.standing.button.callOff"), Act.CALL_OFF)
        if (running) {
            options.addOptionConfirmation(Act.CALL_OFF, Text.get("xfer.standing.callOffConfirm"), Text.get("xfer.dialog.option.cancelYes"), Text.get("xfer.dialog.option.back"))
        } else {
            options.setEnabled(Act.CALL_OFF, false)
            options.setTooltip(Act.CALL_OFF, Text.get("xfer.standing.dialog.option.callOffIdle"))
        }

        options.addOption(Text.get("xfer.standing.dialog.option.change"), Act.CHANGE, if (running) Text.get("xfer.standing.dialog.option.changeTip") else null)
        options.addOption(Text.get("xfer.standing.button.delete"), Act.DELETE)
        options.addOptionConfirmation(Act.DELETE, Text.get("xfer.standing.deleteConfirm"), Text.get("xfer.standing.dialog.deleteYes"), Text.get("xfer.dialog.option.back"))
        options.addOption(Text.get("xfer.dialog.option.back"), Act.LIST)
        options.setShortcut(Act.LIST, Keyboard.KEY_ESCAPE, false, false, false, true)
    }

    private fun act(action: Act) {
        val id = managed ?: return showList()
        val s = manager.standing(id) ?: return showList()
        val text = dialog.textPanel
        when (action) {
            Act.RUN_NOW -> {
                val wasPaused = s.paused
                manager.runStandingNow(id)
                text.addPara(Text.get(if (wasPaused) "xfer.standing.dialog.resumedRun" else "xfer.standing.dialog.ranNow"))
            }
            Act.PAUSE -> {
                val pause = !s.paused
                manager.setStandingPaused(id, pause)
                text.addPara(Text.get(if (pause) "xfer.standing.dialog.paused" else "xfer.standing.dialog.resumed"))
            }
            Act.CALL_OFF -> {
                manager.callOffStandingRun(id)
                text.addPara(Text.get("xfer.standing.dialog.calledOff"))
            }
            Act.CHANGE -> return startBuilding(manager.standingDraft(fleet.id)?.takeIf { it.editingId == id } ?: StandingDraft.of(s))
            Act.DELETE -> {
                manager.deleteStanding(id)
                text.addPara(Text.get("xfer.standing.dialog.deleted"))
                return showList()
            }
            Act.LIST -> return showList()
        }
        showManage(id, describe = false)
    }

    // --- putting one together ------------------------------------------------------------------

    private fun startBuilding(d: StandingDraft) {
        draft = d
        if (d.editingId == null && d.sources.isEmpty() && d.destination == null) dialog.textPanel.addPara(Text.get("xfer.standing.dialog.intro.${d.kind.name}"))
        showBuilder()
    }

    private fun market(id: String?): MarketAPI? = Markets.byId(id)

    private fun showBuilder() {
        val d = draft ?: return showList()
        val options = dialog.optionPanel
        options.clearOptions()
        val destination = market(d.destination)
        if (d.kind != StandingKind.CLEAR) {
            val into = destination?.let {
                Text.format(if (d.intoStockpile) "xfer.standing.dialog.option.intoStockpile" else "xfer.standing.dialog.option.into", it.name)
            } ?: Text.get("xfer.standing.dialog.option.intoNone")
            options.addOption(into, Build.DESTINATION, Text.get("xfer.standing.dialog.option.intoTip.${d.kind.name}"))
        }
        if (d.kind == StandingKind.TOP_UP) {
            if (d.intoStockpile) {
                options.addOption(Text.get("xfer.standing.dialog.option.pickStorage"), Build.STOCKPILE)
            } else {
                options.addOption(Text.get("xfer.standing.dialog.option.pickStockpile"), Build.STOCKPILE, TransferText.stockpileTip("xfer.standing.dialog.option.pickStockpileTip"))
                if (Stockpiles.markets().isEmpty()) {
                    options.setEnabled(Build.STOCKPILE, false)
                    options.setTooltip(Build.STOCKPILE, Text.get("xfer.dialog.option.toStockpileNone"))
                }
            }
        }
        val from = when {
            d.sources.isEmpty() -> Text.get("xfer.standing.dialog.option.sourcesNone")
            d.sources.size <= NAMED_SOURCES -> Text.format("xfer.standing.dialog.option.sources", names(d.sources))
            else -> Text.format("xfer.standing.dialog.option.sources", Counts.storages(d.sources.size))
        }
        options.addOption(from, Build.SOURCES, Text.get("xfer.standing.dialog.option.sourcesTip.${d.kind.name}"))

        val goods = when (d.kind) {
            StandingKind.GATHER -> if (d.picks.isEmpty()) Text.get("xfer.standing.dialog.option.goodsAll") else Text.format("xfer.standing.dialog.option.goods", Counts.kinds(d.picks.size))
            StandingKind.CLEAR -> if (d.picks.isEmpty()) Text.get("xfer.standing.dialog.option.keepNone") else Text.format("xfer.standing.dialog.option.keep", Counts.kinds(d.picks.size))
            StandingKind.TOP_UP -> if (d.picks.isEmpty()) Text.get("xfer.standing.dialog.option.levelsNone") else Text.format("xfer.standing.dialog.option.levels", Counts.kinds(d.picks.size))
        }
        options.addOption(goods, Build.PICK_GOODS, Text.get("xfer.standing.dialog.option.goodsTip.${d.kind.name}"))
        if (offer(d).isEmpty) {
            options.setEnabled(Build.PICK_GOODS, false)
            options.setTooltip(Build.PICK_GOODS, Text.get(if (d.sources.isEmpty()) "xfer.standing.dialog.option.goodsNoSources" else "xfer.standing.dialog.option.goodsNothing"))
        }
        if (d.kind == StandingKind.TOP_UP) {
            options.addOption(
                Text.format("xfer.standing.dialog.option.reorder", StandingText.reorder(d.reorderRatio)),
                Build.REORDER,
                Text.get("xfer.standing.dialog.option.reorderTip"),
            )
        }
        if (d.kind == StandingKind.GATHER) {
            options.addOption(Text.get(if (d.ships) "xfer.standing.dialog.option.shipsYes" else "xfer.standing.dialog.option.shipsNo"), Build.SHIPS)
        }
        options.addOption(Text.format("xfer.standing.dialog.option.schedule", StandingText.schedule(d.schedule)), Build.SCHEDULE)

        val problems = problems(d)
        options.addOption(Text.get(if (d.editingId != null) "xfer.standing.dialog.option.save" else "xfer.dialog.option.confirm"), Build.CONFIRM)
        options.addOptionTooltipAppender(Build.CONFIRM) { info, _ -> receipt(info, d, problems) }
        if (problems.isNotEmpty()) options.setEnabled(Build.CONFIRM, false)
        options.setShortcut(Build.CONFIRM, Keyboard.KEY_RETURN, false, false, false, false)
        options.addOption(Text.get("xfer.dialog.option.back"), Build.LIST)
        options.setShortcut(Build.LIST, Keyboard.KEY_ESCAPE, false, false, false, true)
    }

    private fun build(step: Build) {
        val d = draft ?: return showList()
        when (step) {
            Build.DESTINATION -> if (d.intoStockpile) showStockpiles() else pickStorage()
            Build.STOCKPILE -> if (d.intoStockpile) pickStorage() else showStockpiles()
            Build.SOURCES -> pickSources()
            Build.PICK_GOODS -> pickGoods()
            Build.REORDER -> {
                val idx = REORDER_STEPS.indexOfFirst { kotlin.math.abs(it - d.reorderRatio) < 0.01f }
                d.reorderRatio = REORDER_STEPS[(idx + 1) % REORDER_STEPS.size]
                showBuilder()
            }
            Build.SHIPS -> {
                d.ships = !d.ships
                showBuilder()
            }
            Build.SCHEDULE -> showSchedules()
            Build.CONFIRM -> confirm()
            Build.LIST -> {
                // Left for later: the draft waits for the player's return.
                manager.keepStandingDraft(fleet.id, d)
                if (d.editingId != null) showManage(d.editingId, describe = false) else showList()
            }
        }
    }

    private fun names(ids: List<String>): String = ids.joinToString(Text.get("xfer.standing.listSeparator")) { market(it)?.name ?: it }

    private fun pickSources() {
        val d = draft ?: return showList()
        // A colony's own storage may feed its stockpile, but no storage feeds itself.
        val candidates = DispatchPricing.storageMarkets().filter { d.intoStockpile || it.id != d.destination }
        val window = StorageWindow(
            onPick = null,
            onClose = { showBuilder() },
            days = StorageWindow.daysFrom(fleet),
            candidates = candidates,
            withEmpty = true,
            confirmKey = "xfer.storages.useSelected",
            chosen = d.sources,
            onPickMany = { picked ->
                d.sources.clear()
                d.sources += picked.map { it.id }
                showBuilder()
            },
        )
        if (window.isEmpty) {
            dialog.textPanel.addPara(Text.get("xfer.dialog.noOtherStorage"), Misc.getNegativeHighlightColor())
            return showBuilder()
        }
        dialog.showCustomDialog(window.width, window.height, window)
    }

    /** The storage to gather into or keep stocked. */
    private fun pickStorage() {
        val d = draft ?: return showList()
        val window = StorageWindow(
            onPick = { market ->
                d.destination = market.id
                d.intoStockpile = false
                showBuilder()
            },
            onClose = { showBuilder() },
            days = StorageWindow.daysFrom(fleet),
            candidates = DispatchPricing.storageMarkets().filter { it.id !in d.sources },
            withEmpty = true,
            confirmKey = "xfer.storages.select",
        )
        if (window.isEmpty) {
            dialog.textPanel.addPara(Text.get("xfer.dialog.noOtherStorage"), Misc.getNegativeHighlightColor())
            return showBuilder()
        }
        dialog.showCustomDialog(window.width, window.height, window)
    }

    /** The player's colonies with a stockpile, as options: there are rarely more than a handful. */
    private fun showStockpiles() {
        val options = dialog.optionPanel
        options.clearOptions()
        for (market in Stockpiles.markets().take(MAX_LISTED)) {
            val option = PickStockpile(market.id)
            val label = Text.format("xfer.standing.dialog.option.stockpileAt", market.name, Counts.units(Stockpiles.held(market).values.sum().toInt()))
            if (Stockpiles.needsShortageWarning(market)) {
                options.addOption(label, option, Text.format("xfer.dialog.stockpileUnused", market.name))
            } else {
                options.addOption(label, option)
            }
        }
        options.addOption(Text.get("xfer.dialog.option.back"), BuilderMenu)
        options.setShortcut(BuilderMenu, Keyboard.KEY_ESCAPE, false, false, false, true)
    }

    private fun setStockpile(marketId: String) {
        val d = draft ?: return showList()
        d.destination = marketId
        d.intoStockpile = true
        d.picks = d.picks.filterKeys { Stockpiles.accepts(it) }
        showBuilder()
    }

    private fun showSchedules() {
        val d = draft ?: return showList()
        val options = dialog.optionPanel
        options.clearOptions()
        for (schedule in StandingSchedule.entries) {
            val option = PickSchedule(schedule)
            options.addOption(Text.format("xfer.standing.desc.schedule", StandingText.schedule(schedule)), option)
            if (schedule == d.schedule) options.setEnabled(option, false)
        }
        options.addOption(Text.get("xfer.dialog.option.back"), BuilderMenu)
        options.setShortcut(BuilderMenu, Keyboard.KEY_ESCAPE, false, false, false, true)
    }

    /**
     * What the cargo picker offers: what the sources hold, only goods a market buys for a clearance. A level of
     * a top-up is a target, not a stock, so commodities are offered well beyond what the storages hold.
     */
    private fun offer(d: StandingDraft): CargoAPI {
        val held = HashMap<CargoKey, Float>()
        for (id in d.sources) market(id)?.let { Misc.getStorageCargo(it) }?.let { cargo ->
            for ((key, n) in CargoRules.quantities(cargo)) held.merge(key, n) { a, b -> a + b }
        }
        if (d.kind == StandingKind.CLEAR) held.keys.retainAll { saleRules().allows(it, DispatchMode.SELL) }
        if (d.kind == StandingKind.TOP_UP) {
            if (d.intoStockpile) held.keys.retainAll { Stockpiles.accepts(it) }
            val there = market(d.destination)?.let { if (d.intoStockpile) Stockpiles.held(it) else Misc.getStorageCargo(it)?.let { c -> CargoRules.quantities(c) } }.orEmpty()
            for (key in held.keys) {
                val sum = held.getValue(key) + (there[key] ?: 0f)
                held[key] = if (key.kind == CargoKind.COMMODITY) maxOf(sum, LEVEL_CAP) else sum
            }
        }
        val cargo = Global.getFactory().createCargo(true)
        for ((key, n) in held) cargo.addItems(CargoRules.itemType(key.kind), CargoRules.itemData(key), n)
        cargo.sort()
        return cargo
    }

    private fun saleRules() = DispatchRules(ModSettings.current.dispatch.protectedCommodities)

    private fun pickGoods() {
        val d = draft ?: return showList()
        val offer = offer(d)
        if (offer.isEmpty) return showBuilder()
        val settings = Global.getSettings()
        dialog.showCargoPickerDialog(
            Text.get("xfer.standing.goodsPicker.title.${d.kind.name}"),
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
                    d.picks = CargoRules.quantities(cargo)
                    listPicks(d)
                    showBuilder()
                }

                override fun cancelledCargoSelection() = showBuilder()

                override fun recreateTextPanel(panel: TooltipMakerAPI, cargo: CargoAPI, pickedUp: CargoStackAPI?, pickedUpFromSource: Boolean, combined: CargoAPI) {
                    panel.addPara(Text.get("xfer.standing.goodsPicker.help.${d.kind.name}"), 0f)
                }
            },
        )
    }

    private fun listPicks(d: StandingDraft) {
        if (d.picks.isEmpty()) return
        val info = dialog.textPanel.beginTooltip()
        info.addPara(Text.get("xfer.standing.dialog.picksTitle.${d.kind.name}"), Misc.getHighlightColor(), 0f)
        for ((key, n) in d.picks.entries.take(LIST_LINES)) {
            if (d.kind == StandingKind.GATHER) {
                info.addPara(DispatchPricing.displayName(key), 2f)
            } else {
                Text.para(info, 2f, "xfer.dialog.goodsLine", DispatchPricing.displayName(key), Misc.getWithDGS(n))
            }
        }
        if (d.picks.size > LIST_LINES) Text.para(info, 2f, "xfer.dialog.more", d.picks.size - LIST_LINES)
        dialog.textPanel.addTooltip()
    }

    private fun problems(d: StandingDraft): List<String> {
        val out = ArrayList<String>()
        if (d.kind != StandingKind.CLEAR && d.destination == null) out += Text.get("xfer.standing.problem.noDestination")
        if (d.sources.isEmpty()) out += Text.get("xfer.standing.problem.noSources")
        if (d.kind == StandingKind.TOP_UP && d.picks.isEmpty()) out += Text.get("xfer.standing.problem.noLevels")
        return out
    }

    /** The standing transfer the draft describes; a new id unless it changes an existing one. */
    private fun shape(d: StandingDraft): StandingTransfer {
        val lines = d.picks.map { (key, n) -> StandingLine(key.kind, key.id, key.data, DispatchPricing.displayName(key), n) }
        return StandingTransfer(
            d.editingId ?: "tih_standing_${Misc.genUID()}", fleet.id, d.kind, CampaignClock.now(),
            d.sources.toList(), if (d.kind == StandingKind.CLEAR) null else d.destination, lines,
        ).also {
            it.everything = d.kind == StandingKind.GATHER && d.picks.isEmpty()
            it.ships = d.kind == StandingKind.GATHER && d.ships
            it.intoStockpile = d.kind == StandingKind.TOP_UP && d.intoStockpile
            it.reorderRatio = if (d.kind == StandingKind.TOP_UP) d.reorderRatio else 1f
            it.schedule = d.schedule
        }
    }

    private fun receipt(info: TooltipMakerAPI, d: StandingDraft, problems: List<String>) {
        if (problems.isEmpty()) {
            StandingText.describe(info, shape(d), null, 0f)
            if (d.editingId == null) {
                info.addPara(Text.get("xfer.standing.receipt.first.${if (d.schedule == StandingSchedule.WHEN_HALF_FULL) "halfFull" else "soon"}"), PARAGRAPH)
                info.addPara(Text.get("xfer.standing.receipt.between"), Misc.getGrayColor(), PARAGRAPH)
            }
        }
        for ((i, problem) in problems.withIndex()) info.addPara(problem, Misc.getNegativeHighlightColor(), if (i == 0) 0f else LINE)
    }

    private fun confirm() {
        val d = draft ?: return showList()
        if (problems(d).isNotEmpty()) return showBuilder()
        val s = shape(d)
        manager.dropStandingDraft(fleet.id)
        draft = null
        if (d.editingId != null) {
            manager.changeStanding(s)
            dialog.textPanel.addPara(Text.get("xfer.standing.dialog.changed"))
            return showManage(d.editingId)
        }
        manager.addStanding(s)
        Text.para(dialog.textPanel, "xfer.standing.dialog.created", StandingText.title(s))
        showList()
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
        const val MAX_LISTED = 6
        const val NAMED_SOURCES = 2
        const val PICKER_TEXT_WIDTH = 320f

        /** How much of a commodity a top-up level may ask for, whatever the storages hold now. */
        const val LEVEL_CAP = 10_000f

        val REORDER_STEPS = listOf(0.25f, 0.50f, 0.75f, 1.0f)
    }
}
