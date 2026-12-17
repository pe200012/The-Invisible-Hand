package theinvisiblehand.dispatch

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.BaseCampaignEntityPickerListener
import com.fs.starfarer.api.campaign.InteractionDialogAPI
import com.fs.starfarer.api.campaign.OptionPanelAPI
import com.fs.starfarer.api.campaign.SectorEntityToken
import com.fs.starfarer.api.campaign.StarSystemAPI
import com.fs.starfarer.api.campaign.econ.MarketAPI
import com.fs.starfarer.api.ui.TooltipMakerAPI
import com.fs.starfarer.api.util.Misc
import org.lwjgl.input.Keyboard
import theinvisiblehand.core.dispatch.DispatchMode
import theinvisiblehand.procurement.Counts
import theinvisiblehand.text.Text
import theinvisiblehand.transfer.StorageWindow
import theinvisiblehand.ui.UiSounds

/** A market the cargo can go to: [days] until it arrives, what choosing it costs now, and for a sale what the player keeps. */
internal class DestinationQuote(val market: MarketAPI, val days: Float, val cost: Float, val net: Float?)

/**
 * Where the cargo goes, in both dispatch dialogs and the transfer dialog: the most profitable market and the nearest storage, named
 * with their figures, or either picked on the map. The dialog hands the options it does not know to [handle].
 */
internal class DestinationMenu(private val dialog: InteractionDialogAPI, private val source: Source) {

    interface Source {
        /** Adds options of the dialog's own before the menu's; [handle] leaves them to the dialog. */
        fun leadingOptions(options: OptionPanelAPI) = Unit

        /** The markets the cargo can go to in [mode]. */
        fun quotes(mode: DispatchMode): List<DestinationQuote>

        /** Why no quote carries a sale's net yet; null when no market buys the cargo. */
        fun saleUnknown(): String? = null

        /** Why there is nothing to choose for [mode] when the usual reason, no buyer or no storage, does not apply. */
        fun noneLeft(mode: DispatchMode): String? = null

        /** Why [quote] cannot be chosen now, or null. */
        fun blocked(quote: DestinationQuote): String? = null

        /** The text for [DestinationQuote.cost], formatted with the amount. */
        val costKey: String

        /** What choosing [mode] means for this dispatch, for the options' tooltips. */
        fun notes(mode: DispatchMode): List<String>

        fun chosen(mode: DispatchMode, market: MarketAPI)

        fun back()
    }

    private enum class Option { BEST_SALE, PICK_MARKET, NEAREST_STORAGE, PICK_STORAGE, BACK }

    private var sale: List<DestinationQuote> = emptyList()
    private var storage: List<DestinationQuote> = emptyList()
    private var best: DestinationQuote? = null
    private var nearest: DestinationQuote? = null

    fun show() {
        sale = source.quotes(DispatchMode.SELL)
        storage = source.quotes(DispatchMode.STORE)
        best = sale.filter { it.net != null }.maxByOrNull { it.net!! }
        nearest = storage.minByOrNull { it.days }
        val options = dialog.optionPanel
        options.clearOptions()
        source.leadingOptions(options)

        val bestSale = best
        if (bestSale != null) {
            options.addOption(Text.format("dispatch.destination.bestSale", bestSale.market.name, Text.credits(bestSale.net!!)), Option.BEST_SALE)
            describe(Option.BEST_SALE, bestSale, DispatchMode.SELL)
        } else {
            unavailable(Option.BEST_SALE, "dispatch.destination.bestSaleNone", source.saleUnknown() ?: noSale())
        }
        if (sale.isEmpty()) {
            unavailable(Option.PICK_MARKET, "dispatch.destination.pickMarket", noSale())
        } else {
            add(Text.get("dispatch.destination.pickMarket"), Option.PICK_MARKET, notes(DispatchMode.SELL))
        }

        val nearestStorage = nearest
        if (nearestStorage != null) {
            options.addOption(
                Text.format("dispatch.destination.nearestStorage", nearestStorage.market.name, Counts.days(nearestStorage.days)),
                Option.NEAREST_STORAGE,
            )
            describe(Option.NEAREST_STORAGE, nearestStorage, DispatchMode.STORE)
        } else {
            unavailable(Option.NEAREST_STORAGE, "dispatch.destination.nearestStorageNone", noStorage())
        }
        if (storage.isEmpty()) {
            unavailable(Option.PICK_STORAGE, "dispatch.destination.pickStorage", noStorage())
        } else {
            add(Text.get("dispatch.destination.pickStorage"), Option.PICK_STORAGE, notes(DispatchMode.STORE))
        }

        options.addOption(Text.get("dispatch.option.back"), Option.BACK)
        options.setShortcut(Option.BACK, Keyboard.KEY_ESCAPE, false, false, false, true)
    }

    /** Runs [data] if it is one of this menu's options. */
    fun handle(data: Any?): Boolean {
        if (data !is Option) return false
        when (data) {
            Option.BEST_SALE -> best?.let { source.chosen(DispatchMode.SELL, it.market) } ?: show()
            Option.PICK_MARKET -> pickMarket(sale)
            Option.NEAREST_STORAGE -> nearest?.let { source.chosen(DispatchMode.STORE, it.market) } ?: show()
            Option.PICK_STORAGE -> if (storage.isEmpty()) show() else pickStorage(storage)
            Option.BACK -> source.back()
        }
        return true
    }

    private fun add(text: String, option: Option, tooltip: String?) {
        if (tooltip == null) dialog.optionPanel.addOption(text, option) else dialog.optionPanel.addOption(text, option, tooltip)
    }

    private fun noSale(): String = source.noneLeft(DispatchMode.SELL) ?: Text.get("dispatch.dialog.noBuyer")

    private fun noStorage(): String = source.noneLeft(DispatchMode.STORE) ?: Text.get("dispatch.dialog.noStorage")

    private fun unavailable(option: Option, key: String, reason: String) {
        dialog.optionPanel.addOption(Text.get(key), option, reason)
        dialog.optionPanel.setEnabled(option, false)
    }

    private fun notes(mode: DispatchMode): String? = source.notes(mode).joinToString("\n\n").ifEmpty { null }

    private fun describe(option: Option, quote: DestinationQuote, mode: DispatchMode) {
        val options = dialog.optionPanel
        val blocked = source.blocked(quote)
        options.addOptionTooltipAppender(option) { info, hadOtherText ->
            figures(info, quote, if (hadOtherText) PARAGRAPH else 0f)
            source.notes(mode).forEach { info.addPara(it, PARAGRAPH) }
            if (blocked != null) info.addPara(blocked, Misc.getNegativeHighlightColor(), PARAGRAPH)
        }
        if (blocked != null) options.setEnabled(option, false)
    }

    private fun figures(info: TooltipMakerAPI, quote: DestinationQuote, pad: Float) {
        Text.para(info, pad, "dispatch.picker.travelDays", Text.days(quote.days))
        if (quote.cost > 0f) {
            val color = if (source.blocked(quote) == null) Misc.getHighlightColor() else Misc.getNegativeHighlightColor()
            Text.para(info, LINE, source.costKey, listOf(Text.credits(quote.cost) to color))
        }
        quote.net?.let {
            val color = if (it >= 0f) Misc.getPositiveHighlightColor() else Misc.getNegativeHighlightColor()
            Text.para(info, LINE, "dispatch.dialog.estimatedProfit", listOf(Text.credits(it) to color))
        }
    }

    /** Markets to sell at on the map: where they lie is what a sale is about. */
    private fun pickMarket(quotes: List<DestinationQuote>) {
        if (quotes.isEmpty()) return show()
        val mode = DispatchMode.SELL
        val byEntity: Map<SectorEntityToken, DestinationQuote> = quotes.associateBy { it.market.primaryEntity }
        val systems: Set<StarSystemAPI> = byEntity.keys.mapNotNull { it.starSystem }.toSet()
        dialog.showCampaignEntityPicker(
            Text.get("dispatch.picker.targetTitle"),
            Text.get("dispatch.picker.targetSelected"),
            Text.get("dispatch.picker.targetConfirm"),
            Global.getSector().playerFaction,
            byEntity.keys.toList(),
            object : BaseCampaignEntityPickerListener() {
                override fun pickedEntity(entity: SectorEntityToken) {
                    UiSounds.confirm()
                    val quote = byEntity[entity] ?: return show()
                    source.chosen(mode, quote.market)
                }

                override fun cancelledEntityPicking() = show()

                override fun getSelectedTextOverrideFor(entity: SectorEntityToken): String =
                    "${entity.market?.name ?: entity.name} - ${entity.containingLocation.nameWithTypeShort}"

                override fun createInfoText(info: TooltipMakerAPI, entity: SectorEntityToken) {
                    val quote = byEntity[entity] ?: return
                    info.addPara(quote.market.name, 0f)
                    info.addPara(entity.containingLocation.nameWithTypeShort, Misc.getGrayColor(), LINE)
                    figures(info, quote, LINE)
                    source.blocked(quote)?.let { info.addPara(it, Misc.getNegativeHighlightColor(), LINE) }
                }

                override fun canConfirmSelection(entity: SectorEntityToken): Boolean =
                    byEntity[entity]?.let { source.blocked(it) == null } ?: false

                override fun getFuelColorAlphaMult(): Float = 0f

                override fun getFuelRangeMult(): Float = 0f

                override fun getStarSystemsToShow(): Set<StarSystemAPI> = systems
            },
        )
    }

    /** Storages as a list with their contents, nearest first: the player's own, and seldom many. */
    private fun pickStorage(quotes: List<DestinationQuote>) {
        val byId = quotes.associateBy { it.market.id }
        val window = StorageWindow(
            onPick = { market ->
                val quote = byId[market.id]
                val blocked = quote?.let { source.blocked(it) }
                when {
                    quote == null -> show()
                    blocked != null -> {
                        dialog.textPanel.addPara(blocked, Misc.getNegativeHighlightColor())
                        show()
                    }
                    else -> source.chosen(DispatchMode.STORE, market)
                }
            },
            onClose = { show() },
            days = { byId[it.id]?.days ?: 0f },
            candidates = quotes.map { it.market },
            withEmpty = true,
            confirmKey = "xfer.storages.select",
            distanceKey = "xfer.storages.whereDelivery",
        )
        dialog.showCustomDialog(window.width, window.height, window)
    }

    private companion object {
        const val LINE = 3f
        const val PARAGRAPH = 10f
    }
}
