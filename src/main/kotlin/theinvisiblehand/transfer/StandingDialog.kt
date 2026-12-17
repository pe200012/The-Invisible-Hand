package theinvisiblehand.transfer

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
import com.fs.starfarer.api.impl.campaign.fleets.RouteLocationCalculator
import com.fs.starfarer.api.ui.TooltipMakerAPI
import com.fs.starfarer.api.util.Misc
import org.lwjgl.input.Keyboard
import theinvisiblehand.config.ModSettings
import theinvisiblehand.core.dispatch.CargoKey
import theinvisiblehand.core.dispatch.DispatchMode
import theinvisiblehand.core.dispatch.DispatchRules
import theinvisiblehand.core.transfer.StandingKind
import theinvisiblehand.core.transfer.StandingLine
import theinvisiblehand.core.transfer.StandingSchedule
import theinvisiblehand.core.transfer.StandingTransfer
import theinvisiblehand.dispatch.DispatchPricing
import theinvisiblehand.game.CampaignClock
import theinvisiblehand.game.CargoRules
import theinvisiblehand.logistics.Stockpiles
import theinvisiblehand.procurement.Counts
import theinvisiblehand.text.Text

/**
 * The standing transfers of one task group: the ones it has, each with Run now, Pause or Resume, Call off and
 * Delete, and new ones of the three kinds, put together step by step. [back] returns to the menu this one
 * came from.
 */
class StandingDialog(private val fleet: CampaignFleetAPI, private val back: () -> Unit) : InteractionDialogPlugin {

    private enum class Menu { NEW_GATHER, NEW_CLEAR, NEW_TOP_UP, BACK }

    private data class Manage(val id: String)

    private enum class Act { RUN_NOW, PAUSE, RESUME, CALL_OFF, DELETE, LIST }

    private enum class Build { DESTINATION, STOCKPILE, ADD_SOURCE, CLEAR_SOURCES, PICK_GOODS, EVERYTHING, SHIPS, SCHEDULE, CONFIRM, LIST }

    private lateinit var dialog: InteractionDialogAPI
    private val manager get() = TransferManager.get()
    private var managed: String? = null

    // The standing transfer being put together.
    private var kind: StandingKind = StandingKind.GATHER
    private val sources = ArrayList<MarketAPI>()
    private var destination: MarketAPI? = null

    /** A top-up fills the stockpile of the colony at [destination] instead of its storage. */
    private var intoStockpile = false
    private var picks: Map<CargoKey, Float> = emptyMap()
    private var everything = true
    private var ships = false
    private var schedule = StandingSchedule.EVERY_30_DAYS

    override fun init(dialog: InteractionDialogAPI) {
        this.dialog = dialog
        showList(describe = true)
    }

    override fun optionSelected(optionText: String?, optionData: Any?) {
        when (optionData) {
            Menu.NEW_GATHER -> startBuilding(StandingKind.GATHER)
            Menu.NEW_CLEAR -> startBuilding(StandingKind.CLEAR)
            Menu.NEW_TOP_UP -> startBuilding(StandingKind.TOP_UP)
            Menu.BACK -> back()
            is Manage -> showManage(optionData.id)
            is Act -> act(optionData)
            is Build -> build(optionData)
        }
    }

    // --- the group's standing transfers --------------------------------------------------------

    private fun showList(describe: Boolean) {
        managed = null
        val mine = manager.standingOf(fleet.id)
        val text = dialog.textPanel
        if (describe) {
            if (mine.isEmpty()) {
                text.addPara(Text.get("xfer.standing.dialog.none"))
            } else {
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
        for (s in mine.take(MAX_LISTED)) options.addOption(Text.format("xfer.standing.dialog.option.manage", StandingText.title(s)), Manage(s.id))
        options.addOption(Text.get("xfer.standing.dialog.option.newGather"), Menu.NEW_GATHER, Text.get("xfer.standing.dialog.option.newGatherTip"))
        options.addOption(Text.get("xfer.standing.dialog.option.newClear"), Menu.NEW_CLEAR, Text.get("xfer.standing.dialog.option.newClearTip"))
        options.addOption(Text.get("xfer.standing.dialog.option.newTopUp"), Menu.NEW_TOP_UP, Text.get("xfer.standing.dialog.option.newTopUpTip"))
        if (mine.size >= MAX_LISTED) {
            for (m in Menu.entries.filter { it != Menu.BACK }) options.setEnabled(m, false)
            text.addPara(Text.format("xfer.standing.dialog.full", MAX_LISTED), Misc.getGrayColor())
        }
        options.addOption(Text.get("xfer.dialog.option.back"), Menu.BACK)
        options.setShortcut(Menu.BACK, Keyboard.KEY_ESCAPE, false, false, false, true)
    }

    private fun showManage(id: String) {
        val s = manager.standing(id) ?: return showList(describe = true)
        managed = id
        val info = dialog.textPanel.beginTooltip()
        info.addPara(StandingText.title(s), Misc.getHighlightColor(), 0f)
        info.addPara(StandingText.status(s), if (s.paused) Misc.getNegativeHighlightColor() else Misc.getGrayColor(), LINE)
        StandingText.describe(info, s, null, PARAGRAPH)
        dialog.textPanel.addTooltip()
        val options = dialog.optionPanel
        options.clearOptions()
        if (s.runOrderId == null) options.addOption(Text.get("xfer.standing.button.runNow"), Act.RUN_NOW, Text.get("xfer.standing.dialog.option.runNowTip"))
        if (s.paused) {
            options.addOption(Text.get("xfer.standing.button.resume"), Act.RESUME)
        } else {
            options.addOption(Text.get("xfer.standing.button.pause"), Act.PAUSE, Text.get("xfer.standing.dialog.option.pauseTip"))
        }
        if (manager.order(s.runOrderId) != null) {
            options.addOption(Text.get("xfer.standing.button.callOff"), Act.CALL_OFF)
            options.addOptionConfirmation(Act.CALL_OFF, Text.get("xfer.standing.callOffConfirm"), Text.get("xfer.dialog.option.cancelYes"), Text.get("xfer.dialog.option.back"))
        }
        options.addOption(Text.get("xfer.standing.button.delete"), Act.DELETE)
        options.addOptionConfirmation(Act.DELETE, Text.get("xfer.standing.deleteConfirm"), Text.get("xfer.standing.dialog.deleteYes"), Text.get("xfer.dialog.option.back"))
        options.addOption(Text.get("xfer.dialog.option.back"), Act.LIST)
        options.setShortcut(Act.LIST, Keyboard.KEY_ESCAPE, false, false, false, true)
    }

    private fun act(action: Act) {
        val id = managed ?: return showList(describe = true)
        val text = dialog.textPanel
        when (action) {
            Act.RUN_NOW -> {
                manager.runStandingNow(id)
                text.addPara(Text.get("xfer.standing.dialog.ranNow"))
            }
            Act.PAUSE -> {
                manager.setStandingPaused(id, true)
                text.addPara(Text.get("xfer.standing.dialog.paused"))
            }
            Act.RESUME -> {
                manager.setStandingPaused(id, false)
                text.addPara(Text.get("xfer.standing.dialog.resumed"))
            }
            Act.CALL_OFF -> {
                manager.callOffStandingRun(id)
                text.addPara(Text.get("xfer.standing.dialog.calledOff"))
            }
            Act.DELETE -> {
                manager.deleteStanding(id)
                text.addPara(Text.get("xfer.standing.dialog.deleted"))
                return showList(describe = true)
            }
            Act.LIST -> return showList(describe = true)
        }
        showList(describe = false)
    }

    // --- a new standing transfer ---------------------------------------------------------------

    private fun startBuilding(k: StandingKind) {
        kind = k
        sources.clear()
        destination = null
        intoStockpile = false
        picks = emptyMap()
        everything = k == StandingKind.GATHER
        ships = false
        schedule = StandingSchedule.EVERY_30_DAYS
        dialog.textPanel.addPara(Text.get("xfer.standing.dialog.intro.${k.name}"))
        showBuilder()
    }

    private fun showBuilder() {
        val options = dialog.optionPanel
        options.clearOptions()
        if (kind != StandingKind.CLEAR) {
            val into = destination?.let {
                Text.format(if (intoStockpile) "xfer.standing.dialog.option.intoStockpile" else "xfer.standing.dialog.option.into", it.name)
            } ?: Text.get("xfer.standing.dialog.option.intoNone")
            options.addOption(into, Build.DESTINATION, Text.get("xfer.standing.dialog.option.intoTip.${kind.name}"))
        }
        if (kind == StandingKind.TOP_UP) {
            if (intoStockpile) {
                options.addOption(Text.get("xfer.standing.dialog.option.pickStorage"), Build.STOCKPILE)
            } else {
                options.addOption(Text.get("xfer.standing.dialog.option.pickStockpile"), Build.STOCKPILE, Text.get("xfer.standing.dialog.option.pickStockpileTip"))
                if (Stockpiles.markets().isEmpty()) options.setEnabled(Build.STOCKPILE, false)
            }
        }
        val from = if (sources.isEmpty()) Text.get("xfer.standing.dialog.option.sourcesNone") else Text.format("xfer.standing.dialog.option.sources", names(sources))
        options.addOption(from, Build.ADD_SOURCE, Text.get("xfer.standing.dialog.option.sourcesTip.${kind.name}"))
        if (sources.isNotEmpty()) options.addOption(Text.get("xfer.standing.dialog.option.clearSources"), Build.CLEAR_SOURCES)

        val goods = when (kind) {
            StandingKind.GATHER -> if (everything) Text.get("xfer.standing.dialog.option.goodsAll") else Text.format("xfer.standing.dialog.option.goods", Counts.kinds(picks.size))
            StandingKind.CLEAR -> if (picks.isEmpty()) Text.get("xfer.standing.dialog.option.keepNone") else Text.format("xfer.standing.dialog.option.keep", Counts.kinds(picks.size))
            StandingKind.TOP_UP -> if (picks.isEmpty()) Text.get("xfer.standing.dialog.option.levelsNone") else Text.format("xfer.standing.dialog.option.levels", Counts.kinds(picks.size))
        }
        options.addOption(goods, Build.PICK_GOODS, Text.get("xfer.standing.dialog.option.goodsTip.${kind.name}"))
        if (offer().isEmpty) options.setEnabled(Build.PICK_GOODS, false)
        if (kind == StandingKind.GATHER) {
            if (!everything) options.addOption(Text.get("xfer.standing.dialog.option.takeAll"), Build.EVERYTHING)
            options.addOption(Text.get(if (ships) "xfer.standing.dialog.option.shipsYes" else "xfer.standing.dialog.option.shipsNo"), Build.SHIPS)
        }
        options.addOption(Text.format("xfer.standing.dialog.option.schedule", StandingText.schedule(schedule)), Build.SCHEDULE, Text.get("xfer.standing.dialog.option.scheduleTip"))

        val problems = problems()
        options.addOption(Text.get("xfer.dialog.option.confirm"), Build.CONFIRM)
        options.addOptionTooltipAppender(Build.CONFIRM) { info, _ -> receipt(info, problems) }
        if (problems.isNotEmpty()) options.setEnabled(Build.CONFIRM, false)
        options.addOption(Text.get("xfer.dialog.option.back"), Build.LIST)
        options.setShortcut(Build.LIST, Keyboard.KEY_ESCAPE, false, false, false, true)
    }

    private fun build(step: Build) {
        val text = dialog.textPanel
        when (step) {
            Build.DESTINATION -> return pickDestination(stockpile = intoStockpile)
            Build.STOCKPILE -> return pickDestination(stockpile = !intoStockpile)
            Build.ADD_SOURCE -> return addSource()
            Build.CLEAR_SOURCES -> {
                sources.clear()
                picks = emptyMap()
                text.addPara(Text.get("xfer.standing.dialog.sourcesCleared"))
            }
            Build.PICK_GOODS -> return pickGoods()
            Build.EVERYTHING -> {
                everything = true
                picks = emptyMap()
                text.addPara(Text.get("xfer.standing.dialog.takeAll"))
            }
            Build.SHIPS -> {
                ships = !ships
                text.addPara(Text.get(if (ships) "xfer.standing.dialog.shipsYes" else "xfer.standing.dialog.shipsNo"))
            }
            Build.SCHEDULE -> {
                schedule = StandingSchedule.entries[(schedule.ordinal + 1) % StandingSchedule.entries.size]
                Text.para(text, "xfer.standing.dialog.scheduleSet", StandingText.schedule(schedule))
            }
            Build.CONFIRM -> return confirm()
            Build.LIST -> return showList(describe = true)
        }
        showBuilder()
    }

    private fun names(markets: List<MarketAPI>): String = markets.joinToString(Text.get("xfer.standing.listSeparator")) { it.name }

    private fun addSource() {
        val window = StorageWindow(
            fleet,
            onPick = { market ->
                sources += market
                Text.para(dialog.textPanel, "xfer.standing.dialog.sourceAdded", market.name)
                showBuilder()
            },
            onClose = { showBuilder() },
            withEmpty = true,
            confirmKey = "xfer.storages.add",
            // A colony's own storage may feed its stockpile.
            exclude = (sources.map { it.id } + listOfNotNull(destination?.id?.takeIf { !intoStockpile })).toSet(),
        )
        if (window.isEmpty) {
            dialog.textPanel.addPara(Text.get("xfer.dialog.noOtherStorage"), Misc.getNegativeHighlightColor())
            return showBuilder()
        }
        dialog.showCustomDialog(window.width, window.height, window)
    }

    /** The storage to fill, or with [stockpile] the colony whose stockpile to fill. */
    private fun pickDestination(stockpile: Boolean) {
        val markets = if (stockpile) Stockpiles.markets() else DispatchPricing.storageMarkets().filter { it !in sources }
        if (markets.isEmpty()) {
            dialog.textPanel.addPara(Text.get(if (stockpile) "xfer.dialog.option.toStockpileNone" else "xfer.dialog.noOtherStorage"), Misc.getNegativeHighlightColor())
            return showBuilder()
        }
        val byEntity: Map<SectorEntityToken, MarketAPI> = markets.associateBy { it.primaryEntity }
        val systems: Set<StarSystemAPI> = byEntity.keys.mapNotNull { it.starSystem }.toSet()
        dialog.showCampaignEntityPicker(
            Text.get(if (stockpile) "xfer.standing.picker.stockpileTitle" else "xfer.standing.picker.title"),
            Text.get("xfer.standing.picker.selected"),
            Text.get("dispatch.picker.targetConfirm"),
            Global.getSector().playerFaction,
            byEntity.keys.toList(),
            object : BaseCampaignEntityPickerListener() {
                override fun pickedEntity(entity: SectorEntityToken) {
                    val market = byEntity[entity] ?: return showBuilder()
                    destination = market
                    intoStockpile = stockpile
                    if (stockpile) {
                        sources.remove(market)
                        picks = picks.filterKeys { Stockpiles.accepts(it) }
                        Text.para(dialog.textPanel, "xfer.standing.dialog.stockpileSet", market.name)
                        if (!market.isUseStockpilesForShortages) {
                            Text.para(dialog.textPanel, "xfer.dialog.stockpileUnused", market.name, highlight = Misc.getNegativeHighlightColor())
                        }
                    } else {
                        Text.para(dialog.textPanel, "xfer.standing.dialog.destinationSet", market.name)
                    }
                    showBuilder()
                }

                override fun cancelledEntityPicking() = showBuilder()

                override fun getSelectedTextOverrideFor(entity: SectorEntityToken): String =
                    "${byEntity[entity]?.name ?: entity.name} - ${entity.containingLocation.nameWithTypeShort}"

                override fun createInfoText(info: TooltipMakerAPI, entity: SectorEntityToken) {
                    val market = byEntity[entity] ?: return
                    if (stockpile) {
                        Text.para(info, 0f, "xfer.standing.picker.stockpileHolds", Counts.units(Stockpiles.held(market).values.sum().toInt()))
                    } else {
                        val storage = Misc.getStorageCargo(market)
                        val units = storage?.let { CargoRules.quantities(it).values.sum().toInt() } ?: 0
                        val shipCount = storage?.mothballedShips?.numMembers ?: 0
                        Text.para(info, 0f, "xfer.standing.picker.holds", Counts.units(units), Counts.ships(shipCount))
                    }
                    Text.para(info, LINE, "xfer.standing.picker.days", Counts.days(RouteLocationCalculator.getTravelDays(fleet, entity)))
                }

                override fun canConfirmSelection(entity: SectorEntityToken): Boolean = entity in byEntity

                override fun getFuelColorAlphaMult(): Float = 0f

                override fun getFuelRangeMult(): Float = 0f

                override fun getStarSystemsToShow(): Set<StarSystemAPI> = systems
            },
        )
    }

    /**
     * What the cargo picker offers: what the sources hold, only goods a market buys for a clearance, and for a
     * top-up also what the destination holds of the same goods, so a level can reach their sum.
     */
    private fun offer(): CargoAPI {
        val held = HashMap<CargoKey, Float>()
        for (market in sources) Misc.getStorageCargo(market)?.let { cargo -> for ((key, n) in CargoRules.quantities(cargo)) held.merge(key, n) { a, b -> a + b } }
        if (kind == StandingKind.CLEAR) held.keys.retainAll { saleRules().allows(it, DispatchMode.SELL) }
        if (kind == StandingKind.TOP_UP && intoStockpile) held.keys.retainAll { Stockpiles.accepts(it) }
        if (kind == StandingKind.TOP_UP) {
            val there = destination?.let { if (intoStockpile) Stockpiles.held(it) else Misc.getStorageCargo(it)?.let { c -> CargoRules.quantities(c) } }.orEmpty()
            for (key in held.keys) held[key] = held.getValue(key) + (there[key] ?: 0f)
        }
        val cargo = Global.getFactory().createCargo(true)
        for ((key, n) in held) cargo.addItems(CargoRules.itemType(key.kind), CargoRules.itemData(key), n)
        cargo.sort()
        return cargo
    }

    private fun saleRules() = DispatchRules(ModSettings.current.dispatch.protectedCommodities)

    private fun pickGoods() {
        val offer = offer()
        if (offer.isEmpty) return showBuilder()
        val settings = Global.getSettings()
        dialog.showCargoPickerDialog(
            Text.get("xfer.standing.goodsPicker.title.${kind.name}"),
            Text.get("xfer.dialog.goodsPicker.confirm"),
            Text.get("xfer.dialog.goodsPicker.cancel"),
            false,
            PICKER_TEXT_WIDTH,
            settings.screenWidth * 0.75f,
            settings.screenHeight * 0.8f,
            offer,
            object : CargoPickerListener {
                override fun pickedCargo(cargo: CargoAPI) {
                    picks = CargoRules.quantities(cargo)
                    if (kind == StandingKind.GATHER) everything = picks.isEmpty()
                    listPicks()
                    showBuilder()
                }

                override fun cancelledCargoSelection() = showBuilder()

                override fun recreateTextPanel(panel: TooltipMakerAPI, cargo: CargoAPI, pickedUp: CargoStackAPI?, pickedUpFromSource: Boolean, combined: CargoAPI) {
                    panel.addPara(Text.get("xfer.standing.goodsPicker.help.${kind.name}"), 0f)
                }
            },
        )
    }

    private fun listPicks() {
        val text = dialog.textPanel
        if (picks.isEmpty()) {
            text.addPara(Text.get("xfer.standing.dialog.picksCleared.${kind.name}"))
            return
        }
        val info = text.beginTooltip()
        info.addPara(Text.get("xfer.standing.dialog.picksTitle.${kind.name}"), Misc.getHighlightColor(), 0f)
        for ((key, n) in picks.entries.take(LIST_LINES)) {
            if (kind == StandingKind.GATHER) {
                info.addPara(DispatchPricing.displayName(key), 2f)
            } else {
                Text.para(info, 2f, "xfer.dialog.goodsLine", DispatchPricing.displayName(key), Misc.getWithDGS(n))
            }
        }
        if (picks.size > LIST_LINES) Text.para(info, 2f, "xfer.dialog.more", picks.size - LIST_LINES)
        text.addTooltip()
    }

    private fun problems(): List<String> {
        val out = ArrayList<String>()
        if (kind != StandingKind.CLEAR && destination == null) out += Text.get("xfer.standing.problem.noDestination")
        if (sources.isEmpty()) out += Text.get("xfer.standing.problem.noSources")
        if (kind == StandingKind.TOP_UP && picks.isEmpty()) out += Text.get("xfer.standing.problem.noLevels")
        return out
    }

    /** The standing transfer as the confirm would set it up. */
    private fun draft(): StandingTransfer {
        val lines = picks.map { (key, n) -> StandingLine(key.kind, key.id, key.data, DispatchPricing.displayName(key), n) }
        return StandingTransfer(
            "tih_standing_${Misc.genUID()}", fleet.id, kind, CampaignClock.now(),
            sources.map { it.id }, if (kind == StandingKind.CLEAR) null else destination?.id, lines,
        ).also {
            it.everything = kind == StandingKind.GATHER && everything
            it.ships = kind == StandingKind.GATHER && ships
            it.intoStockpile = kind == StandingKind.TOP_UP && intoStockpile
            it.schedule = schedule
        }
    }

    private fun receipt(info: TooltipMakerAPI, problems: List<String>) {
        if (problems.isEmpty()) {
            StandingText.describe(info, draft(), null, 0f)
            info.addPara(Text.get("xfer.standing.receipt.first.${if (schedule == StandingSchedule.WHEN_HALF_FULL) "halfFull" else "soon"}"), PARAGRAPH)
            info.addPara(Text.get("xfer.standing.receipt.between"), Misc.getGrayColor(), PARAGRAPH)
        }
        for ((i, problem) in problems.withIndex()) info.addPara(problem, Misc.getNegativeHighlightColor(), if (i == 0) 0f else LINE)
    }

    private fun confirm() {
        if (problems().isNotEmpty()) return showBuilder()
        val s = draft()
        manager.addStanding(s)
        Text.para(dialog.textPanel, "xfer.standing.dialog.created", StandingText.title(s))
        showList(describe = false)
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
        const val PICKER_TEXT_WIDTH = 320f
    }
}
