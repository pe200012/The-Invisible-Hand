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
import com.fs.starfarer.api.impl.campaign.fleets.RouteLocationCalculator
import com.fs.starfarer.api.impl.campaign.rulecmd.AddRemoveCommodity
import com.fs.starfarer.api.ui.TooltipMakerAPI
import com.fs.starfarer.api.util.Misc
import org.lwjgl.input.Keyboard
import theinvisiblehand.core.dispatch.CargoKey
import theinvisiblehand.core.dispatch.CargoRoom
import theinvisiblehand.core.dispatch.CarrierKind
import theinvisiblehand.core.dispatch.DispatchMode
import theinvisiblehand.core.dispatch.DispatchRecord
import theinvisiblehand.core.dispatch.DispatchStage
import theinvisiblehand.game.CargoRules
import theinvisiblehand.game.Fleets
import theinvisiblehand.game.Markets
import theinvisiblehand.game.PlayerTreasury
import theinvisiblehand.game.TravelTime
import theinvisiblehand.text.Text
import theinvisiblehand.ui.UiSounds

/**
 * New orders for a running dispatch: another market or storage, a sale instead of storage or the reverse,
 * or calling the carrier off. Opened from the dispatch's intel entry, by intercepting its courier, or from
 * a task group's comm link; the last two also let the player take cargo back. Taking cargo back and choosing
 * a destination each have a submenu. [onLeave] runs once the dialog has closed. [back] is for a dialog
 * opened from another menu: it replaces Leave and returns to it.
 */
class DispatchOrdersDialog(
    private val recordId: String,
    private val onLeave: (() -> Unit)? = null,
    private val back: (() -> Unit)? = null,
) : InteractionDialogPlugin {

    private enum class Option { TAKE, TAKE_SOME, TAKE_ALL, DESTINATION, CANCEL, LEAVE, BACK }

    private lateinit var dialog: InteractionDialogAPI
    private lateinit var destinations: DestinationMenu
    private val manager get() = LootDispatchManager.get()
    private val record: DispatchRecord? get() = manager.record(recordId)
    private val player get() = Global.getSector().playerFleet

    /** The carrier, when the player is talking to it rather than giving orders from afar. */
    private var carrier: CampaignFleetAPI? = null

    override fun init(dialog: InteractionDialogAPI) {
        this.dialog = dialog
        destinations = DestinationMenu(dialog, Destinations())
        val r = record
        if (r == null) {
            dialog.textPanel.addPara(Text.get("dispatch.orders.ended"))
            return showOptions()
        }
        carrier = (dialog.interactionTarget as? CampaignFleetAPI)?.takeIf { it.id == r.fleetId }
        val met = carrier
        when {
            met == null -> DispatchOfficer.show(dialog)
            r.carrier == CarrierKind.COURIER -> dialog.visualPanel.showFleetInfo(null, player, null, met, null)
            // A task group's comm link already shows its commander.
            else -> Unit
        }
        val panel = dialog.textPanel
        panel.addPara(DispatchText.status(r))
        panel.addPara(Text.get(if (r.siteId != null) "dispatch.site.holds" else "dispatch.orders.aboard"))
        DispatchText.manifest(panel, r.manifest)
        showOptions()
    }

    override fun optionSelected(optionText: String?, optionData: Any?) {
        if (destinations.handle(optionData)) return
        when (optionData) {
            Option.TAKE -> showTakeOptions()
            Option.TAKE_SOME -> pickCargo()
            Option.TAKE_ALL -> takeBack(record?.manifest?.associate { it.key to it.quantity }.orEmpty())
            Option.DESTINATION -> destinations.show()
            Option.BACK -> showOptions()
            Option.CANCEL -> cancel()
            Option.LEAVE -> if (back != null) {
                back.invoke()
            } else {
                dialog.dismiss()
                onLeave?.invoke()
            }
        }
    }

    private fun showOptions() {
        val options = dialog.optionPanel
        options.clearOptions()
        val r = record
        if (r != null) {
            if (carrier != null && manager.hasCargoAboard(r)) options.addOption(Text.get("dispatch.orders.option.take"), Option.TAKE)
            if (manager.canRedirect(r)) {
                val market = Markets.byId(r.targetMarketId)
                val label = when {
                    market == null -> Text.get("dispatch.option.destination.none")
                    r.mode == DispatchMode.STORE -> Text.format("dispatch.option.destination.store", market.name)
                    else -> Text.format("dispatch.option.destination.sell", market.name)
                }
                options.addOption(label, Option.DESTINATION, Text.get("dispatch.orders.option.destinationTip"))
            }
            if (manager.hasOrders(r)) {
                options.addOption(Text.get("dispatch.orders.option.cancel"), Option.CANCEL, cancelTip(r))
                options.addOptionConfirmation(
                    Option.CANCEL, Text.get("dispatch.orders.cancelConfirm"), Text.get("dispatch.orders.cancelYes"), Text.get("dispatch.option.back"),
                )
            }
        }
        options.addOption(Text.get(if (back != null) "dispatch.option.back" else "dispatch.option.leave"), Option.LEAVE)
        options.setShortcut(Option.LEAVE, Keyboard.KEY_ESCAPE, false, false, false, true)
    }

    /** Some of the cargo, or all of it. */
    private fun showTakeOptions() {
        val r = record ?: return showOptions()
        val options = dialog.optionPanel
        options.clearOptions()
        val dropping = r.stage == DispatchStage.DROPPING
        val takeSomeTip = Text.get(if (dropping) "dispatch.orders.option.takeSomeTipDropping" else "dispatch.orders.option.takeSomeTip")
        options.addOption(Text.get("dispatch.orders.option.takeSome"), Option.TAKE_SOME, takeSomeTip)
        options.addOption(Text.get("dispatch.orders.option.takeAll"), Option.TAKE_ALL, takeAllTip(r))
        options.addOption(Text.get("dispatch.option.back"), Option.BACK)
        options.setShortcut(Option.BACK, Keyboard.KEY_ESCAPE, false, false, false, true)
    }

    // --- taking cargo back ---------------------------------------------------------------------

    private fun takeAllTip(r: DispatchRecord): String = Text.format(
        "dispatch.orders.option.takeAllTip",
        releasedText(r), DispatchText.room(CargoRules.load(r.manifest)), DispatchText.room(CargoRules.room(player.cargo)),
    )

    /** Offers the manifest as far as it is still aboard the carrier. */
    private fun pickCargo() {
        val r = record ?: return showOptions()
        val fleet = carrier ?: return showOptions()
        val offer = Global.getFactory().createCargo(true)
        for (line in r.manifest) {
            val aboard = minOf(line.quantity, CargoRules.quantity(fleet.cargo, line.key))
            if (aboard > 0f) offer.addItems(CargoRules.itemType(line.kind), CargoRules.itemData(line.key), aboard)
        }
        offer.sort()
        val help = Text.get(if (r.stage == DispatchStage.DROPPING) "dispatch.orders.picker.helpDropping" else "dispatch.orders.picker.help")
        val room = CargoRules.room(player.cargo)
        val settings = Global.getSettings()
        dialog.showCargoPickerDialog(
            Text.get("dispatch.orders.picker.title"),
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
                    takeBack(CargoRules.quantities(cargo))
                }

                override fun cancelledCargoSelection() = showTakeOptions()

                override fun recreateTextPanel(
                    panel: TooltipMakerAPI,
                    cargo: CargoAPI,
                    pickedUp: CargoStackAPI?,
                    pickedUpFromSource: Boolean,
                    combined: CargoAPI,
                ) {
                    panel.addPara(help, 0f)
                    val load = CargoRoom(combined.spaceUsed, combined.fuel, combined.totalPersonnel.toFloat())
                    Text.para(
                        panel, 10f, "dispatch.orders.picker.room", DispatchText.room(room),
                        highlight = if (room.holds(load)) Misc.getHighlightColor() else Misc.getNegativeHighlightColor(),
                    )
                }
            },
        )
    }

    private fun takeBack(items: Map<CargoKey, Float>) {
        val units = manager.takeBack(recordId, items)
        if (units > 0) Text.para(dialog.textPanel, "dispatch.site.retrieved", units)
        showOptions()
    }

    // --- another destination ---------------------------------------------------------------------

    /** Markets for the destination submenu, priced from where the cargo is now; the current destination is left out. */
    private inner class Destinations : DestinationMenu.Source {
        override val costKey = "dispatch.orders.picker.extraCost"

        override fun quotes(mode: DispatchMode): List<DestinationQuote> {
            val r = record ?: return emptyList()
            return destinations(r, mode).map { market ->
                val cost = manager.redirectCost(r, mode, market)
                val net = if (mode == DispatchMode.SELL) estimatedNet(r, market, cost) else null
                DestinationQuote(market, daysTo(r, market.primaryEntity), cost, net)
            }
        }

        override fun noneLeft(mode: DispatchMode): String? {
            val r = record ?: return null
            if (mode != r.mode || destinations(r, mode).isNotEmpty()) return null
            val current = candidates(r, mode).singleOrNull { it.id == r.targetMarketId } ?: return null
            val key = if (mode == DispatchMode.STORE) "dispatch.orders.onlyDestination.store" else "dispatch.orders.onlyDestination.sell"
            return Text.format(key, current.name)
        }

        override fun blocked(quote: DestinationQuote): String? =
            if (PlayerTreasury.credits() < quote.cost) Text.format("dispatch.orders.cannotAfford", Text.credits(PlayerTreasury.credits())) else null

        override fun notes(mode: DispatchMode): List<String> {
            val r = record ?: return emptyList()
            val notes = ArrayList<String>()
            if (mode == DispatchMode.SELL) notes += Text.get("dispatch.orders.sellTip")
            if (r.carrier == CarrierKind.COURIER) notes += Text.get("dispatch.orders.redirectTip.courier")
            return notes
        }

        override fun chosen(mode: DispatchMode, market: MarketAPI) = redirect(mode, market)

        override fun back() = showOptions()
    }

    /** Markets that buy some of the cargo, or the player's storages. */
    private fun candidates(r: DispatchRecord, mode: DispatchMode): List<MarketAPI> {
        val store = mode == DispatchMode.STORE
        val sellable = DispatchPricing.sellable(r.manifest)
        return (if (store) DispatchPricing.storageMarkets() else Markets.tradeable(Global.getSector().playerFaction))
            .filter { it.primaryEntity != null }
            .filter { store || DispatchPricing.revenue(it, sellable) > 0f }
    }

    /** [candidates] other than the current destination. */
    private fun destinations(r: DispatchRecord, mode: DispatchMode): List<MarketAPI> =
        candidates(r, mode).filterNot { it.id == r.targetMarketId && mode == r.mode }

    /** What the player keeps from selling the cargo at [market], after the carrier's cut and [cost]. */
    private fun estimatedNet(r: DispatchRecord, market: MarketAPI, cost: Float): Float =
        DispatchPricing.revenue(market, DispatchPricing.sellable(r.manifest)) * (1f - r.feeRate) - cost

    /** Days until the carrier reaches [target], by way of the site while it has not collected the cargo. */
    private fun daysTo(r: DispatchRecord, target: SectorEntityToken): Float {
        val fleet = Fleets.byId(r.fleetId) ?: return 0f
        val scale = TravelTime.scale(fleet)
        val site = CargoSites.byId(r.siteId) ?: return RouteLocationCalculator.getTravelDays(fleet, target) * scale
        return (RouteLocationCalculator.getTravelDays(fleet, site) + RouteLocationCalculator.getTravelDays(site, target)) * scale
    }

    private fun redirect(mode: DispatchMode, market: MarketAPI) {
        when (val result = manager.redirectOrQueue(recordId, mode, market)) {
            is LootDispatchManager.RedirectResult.Applied -> {
                Text.para(dialog.textPanel, if (mode == DispatchMode.STORE) "dispatch.orders.redirected.store" else "dispatch.orders.redirected.sell", market.name)
                if (result.cost > 0f) AddRemoveCommodity.addCreditsLossText(Math.round(result.cost), dialog.textPanel)
            }
            is LootDispatchManager.RedirectResult.Queued -> {
                Text.para(dialog.textPanel, "dispatch.orders.redirectQueued", market.name, Text.days(result.delayDays))
            }
            LootDispatchManager.RedirectResult.Failed -> {
                dialog.textPanel.addPara(Text.get("dispatch.orders.redirectFailed"), Misc.getNegativeHighlightColor())
            }
        }
        showOptions()
    }

    // --- calling the carrier off -----------------------------------------------------------------

    private fun cancelTip(r: DispatchRecord): String {
        val fleet = Fleets.byId(r.fleetId)
        val site = CargoSites.byId(r.siteId)
        val cargo = when {
            r.stage == DispatchStage.TO_SITE && site != null -> Text.format("dispatch.orders.cancelTip.toSite", CargoSites.where(site))
            fleet == null -> ""
            fleet.isInHyperspace -> Text.format("dispatch.orders.cancelTip.hyperspace", destinationSystem(r))
            else -> Text.format("dispatch.orders.cancelTip.here", CargoSites.where(fleet))
        }
        val released = releasedText(r)
        return if (cargo.isEmpty()) released else "$cargo\n\n$released"
    }

    private fun cancel() {
        when (val result = manager.cancelOrQueue(recordId)) {
            LootDispatchManager.CancelResult.Applied -> {
                val r = record
                val site = CargoSites.byId(r?.siteId)
                when {
                    r?.stage == DispatchStage.DROPPING -> Text.para(dialog.textPanel, "dispatch.orders.cancelledLater", destinationSystem(r))
                    site != null -> Text.para(dialog.textPanel, "dispatch.orders.cancelled", CargoSites.where(site))
                }
            }
            is LootDispatchManager.CancelResult.Queued -> {
                Text.para(dialog.textPanel, "dispatch.orders.cancelQueued", Text.days(result.delayDays))
            }
            LootDispatchManager.CancelResult.Failed -> {
                dialog.textPanel.addPara(Text.get("dispatch.orders.cancelFailed"), Misc.getNegativeHighlightColor())
            }
        }
        showOptions()
    }

    /** What the carrier does once it no longer carries for the dispatch. */
    private fun releasedText(r: DispatchRecord): String = Text.get(
        when {
            r.carrier == CarrierKind.COURIER -> "dispatch.orders.released.courier"
            manager.isReassigned(r) -> "dispatch.orders.released.reassigned"
            else -> "dispatch.orders.released.group"
        },
    )

    /** The star system of the dispatch's destination, where a carrier cancelled in hyperspace drops the cargo. */
    private fun destinationSystem(r: DispatchRecord): String =
        Markets.byId(r.targetMarketId)?.primaryEntity?.let { CargoSites.systemName(it) } ?: "?"

    override fun optionMousedOver(optionText: String?, optionData: Any?) = Unit

    override fun advance(amount: Float) = Unit

    override fun backFromEngagement(battleResult: EngagementResultAPI?) = Unit

    override fun getContext(): Any? = null

    override fun getMemoryMap(): MutableMap<String, MemoryAPI> = mutableMapOf()

    private companion object {
        const val TEXT_PANEL_WIDTH = 230f
    }
}
