package theinvisiblehand.dispatch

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
import theinvisiblehand.text.Text

/**
 * New orders for a running dispatch: another market or storage, a sale instead of storage or the reverse,
 * or calling the carrier off. Opened from the dispatch's intel entry, by intercepting its courier, or from
 * a task group's comm link; the last two also let the player take cargo back. [onLeave] runs once the
 * dialog has closed. [back] is for a dialog opened from another menu: it replaces Leave and returns to it.
 */
class DispatchOrdersDialog(
    private val recordId: String,
    private val onLeave: (() -> Unit)? = null,
    private val back: (() -> Unit)? = null,
) : InteractionDialogPlugin {

    private enum class Option { TAKE_SOME, TAKE_ALL, SELL, STORE, CANCEL, LEAVE, BEST, PICK, BACK }

    private lateinit var dialog: InteractionDialogAPI
    private val manager get() = LootDispatchManager.get()
    private val record: DispatchRecord? get() = manager.record(recordId)
    private val player get() = Global.getSector().playerFleet

    /** The kind of destination the submenu offers, and its recommended pick. */
    private var pendingMode = DispatchMode.SELL
    private var recommended: MarketAPI? = null

    /** The carrier, when the player is talking to it rather than giving orders from afar. */
    private var carrier: CampaignFleetAPI? = null

    override fun init(dialog: InteractionDialogAPI) {
        this.dialog = dialog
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
        // On the way to the beacon, the status does not say where the cargo goes next.
        if (r.stage == DispatchStage.TO_BEACON) {
            val key = if (r.mode == DispatchMode.STORE) "dispatch.orders.destination.store" else "dispatch.orders.destination.sell"
            Text.para(panel, key, Markets.byId(r.targetMarketId)?.name ?: "?")
        }
        panel.addPara(Text.get(if (r.beaconId != null) "dispatch.beacon.holds" else "dispatch.orders.aboard"))
        DispatchText.manifest(panel, r.manifest)
        showOptions()
    }

    override fun optionSelected(optionText: String?, optionData: Any?) {
        when (optionData) {
            Option.TAKE_SOME -> pickCargo()
            Option.TAKE_ALL -> takeBack(record?.manifest?.associate { it.key to it.quantity }.orEmpty())
            Option.SELL -> showDestinationOptions(DispatchMode.SELL)
            Option.STORE -> showDestinationOptions(DispatchMode.STORE)
            Option.BEST -> recommended?.let { redirect(pendingMode, it) } ?: showOptions()
            Option.PICK -> pickDestination(pendingMode)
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
            if (carrier != null && manager.hasCargoAboard(r)) {
                val dropping = r.stage == DispatchStage.DROPPING
                val takeSomeTip = Text.get(if (dropping) "dispatch.orders.option.takeSomeTipDropping" else "dispatch.orders.option.takeSomeTip")
                options.addOption(Text.get("dispatch.orders.option.takeSome"), Option.TAKE_SOME, takeSomeTip)
                options.addOption(Text.get("dispatch.orders.option.takeAll"), Option.TAKE_ALL, takeAllTip(r))
            }
            if (manager.canRedirect(r)) {
                val selling = r.mode == DispatchMode.SELL
                val sellKey = if (selling) "dispatch.orders.option.sellElsewhere" else "dispatch.orders.option.sellInstead"
                val storeKey = if (selling) "dispatch.orders.option.storeInstead" else "dispatch.orders.option.storeElsewhere"
                options.addOption(Text.get(sellKey), Option.SELL, redirectTip(r, DispatchMode.SELL))
                options.addOption(Text.get(storeKey), Option.STORE, redirectTip(r, DispatchMode.STORE))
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
                override fun pickedCargo(cargo: CargoAPI) = takeBack(CargoRules.quantities(cargo))

                override fun cancelledCargoSelection() = showOptions()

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
        if (units > 0) Text.para(dialog.textPanel, "dispatch.beacon.retrieved", units)
        showOptions()
    }

    // --- another destination ---------------------------------------------------------------------

    private fun redirectTip(r: DispatchRecord, mode: DispatchMode): String? {
        val parts = ArrayList<String>()
        if (mode == DispatchMode.SELL) parts += Text.get("dispatch.orders.sellTip")
        if (r.carrier == CarrierKind.COURIER) parts += Text.get("dispatch.orders.redirectTip.courier")
        return parts.joinToString("\n\n").ifEmpty { null }
    }

    /** Markets that buy some of the cargo, or the player's storages; the current destination is left out. */
    private fun destinations(r: DispatchRecord, mode: DispatchMode): List<MarketAPI> {
        val store = mode == DispatchMode.STORE
        val sellable = DispatchPricing.sellable(r.manifest)
        return (if (store) DispatchPricing.storageMarkets() else Markets.tradeable(Global.getSector().playerFaction))
            .filter { it.primaryEntity != null && !(it.id == r.targetMarketId && mode == r.mode) }
            .filter { store || DispatchPricing.revenue(it, sellable) > 0f }
    }

    /** What the player keeps from selling the cargo at [market], after the carrier's cut and [cost]. */
    private fun estimatedNet(r: DispatchRecord, market: MarketAPI, cost: Float): Float =
        DispatchPricing.revenue(market, DispatchPricing.sellable(r.manifest)) * (1f - r.feeRate) - cost

    /** A sale goes to the market that leaves the player most; storage to the one the cargo reaches first. */
    private fun recommend(r: DispatchRecord, mode: DispatchMode, candidates: List<MarketAPI>): MarketAPI? {
        if (mode == DispatchMode.SELL) return candidates.maxByOrNull { estimatedNet(r, it, manager.redirectCost(r, mode, it)) }
        val from = manager.cargoLocation(r) ?: return candidates.firstOrNull()
        return candidates.minByOrNull { RouteLocationCalculator.getTravelDays(from, it.primaryEntity) }
    }

    /** The recommended destination, or one picked on the map. */
    private fun showDestinationOptions(mode: DispatchMode) {
        val r = record ?: return showOptions()
        val store = mode == DispatchMode.STORE
        val candidates = destinations(r, mode)
        val best = recommend(r, mode, candidates)
        if (best == null) {
            dialog.textPanel.addPara(Text.get(if (store) "dispatch.dialog.noStorage" else "dispatch.dialog.noBuyer"), Misc.getNegativeHighlightColor())
            return showOptions()
        }
        pendingMode = mode
        recommended = best
        val cost = manager.redirectCost(r, mode, best)
        val options = dialog.optionPanel
        options.clearOptions()
        val bestKey = if (store) "dispatch.orders.option.nearestStorage" else "dispatch.orders.option.bestMarket"
        options.addOption(Text.format(bestKey, best.name), Option.BEST, destinationTip(r, mode, best, cost))
        if (PlayerTreasury.credits() < cost) options.setEnabled(Option.BEST, false)
        options.addOption(Text.get(if (store) "dispatch.orders.option.pickStorage" else "dispatch.orders.option.pickMarket"), Option.PICK)
        options.addOption(Text.get("dispatch.option.back"), Option.BACK)
        options.setShortcut(Option.BACK, Keyboard.KEY_ESCAPE, false, false, false, true)
    }

    private fun destinationTip(r: DispatchRecord, mode: DispatchMode, market: MarketAPI, cost: Float): String {
        val lines = ArrayList<String>()
        lines += Text.format("dispatch.picker.travelDays", Text.days(daysTo(r, market.primaryEntity)))
        if (r.carrier == CarrierKind.COURIER) lines += Text.format("dispatch.orders.picker.extraCost", Text.credits(cost))
        if (mode == DispatchMode.SELL) lines += Text.format("dispatch.dialog.estimatedProfit", Text.credits(estimatedNet(r, market, cost)))
        if (PlayerTreasury.credits() < cost) lines += Text.format("dispatch.orders.cannotAfford", Text.credits(PlayerTreasury.credits()))
        return lines.joinToString("\n")
    }

    private fun pickDestination(mode: DispatchMode) {
        val r = record ?: return showOptions()
        val store = mode == DispatchMode.STORE
        val markets = destinations(r, mode)
        if (markets.isEmpty()) return showOptions()
        val entities = markets.map { it.primaryEntity }
        val systems: Set<StarSystemAPI> = entities.mapNotNull { it.starSystem }.toSet()
        dialog.showCampaignEntityPicker(
            Text.get(if (store) "dispatch.picker.storeTitle" else "dispatch.picker.targetTitle"),
            Text.get(if (store) "dispatch.picker.storeSelected" else "dispatch.picker.targetSelected"),
            Text.get("dispatch.picker.targetConfirm"),
            Global.getSector().playerFaction,
            entities,
            object : BaseCampaignEntityPickerListener() {
                override fun pickedEntity(entity: SectorEntityToken) {
                    val market = entity.market ?: return showOptions()
                    redirect(mode, market)
                }

                override fun cancelledEntityPicking() = showDestinationOptions(mode)

                override fun getSelectedTextOverrideFor(entity: SectorEntityToken): String =
                    "${entity.market?.name ?: entity.name} - ${entity.containingLocation.nameWithTypeShort}"

                override fun createInfoText(info: TooltipMakerAPI, entity: SectorEntityToken) {
                    val market = entity.market ?: return
                    info.addPara(market.name, 0f)
                    info.addPara(entity.containingLocation.nameWithTypeShort, Misc.getGrayColor(), 3f)
                    Text.para(info, 3f, "dispatch.picker.travelDays", Text.days(daysTo(r, entity)))
                    val cost = manager.redirectCost(r, mode, market)
                    if (r.carrier == CarrierKind.COURIER) {
                        val color = if (PlayerTreasury.credits() >= cost) Misc.getHighlightColor() else Misc.getNegativeHighlightColor()
                        Text.para(info, 6f, "dispatch.orders.picker.extraCost", listOf(Text.credits(cost) to color))
                    }
                    if (store) return
                    val net = estimatedNet(r, market, cost)
                    val color = if (net >= 0f) Misc.getPositiveHighlightColor() else Misc.getNegativeHighlightColor()
                    Text.para(info, 3f, "dispatch.dialog.estimatedProfit", listOf(Text.credits(net) to color))
                }

                override fun canConfirmSelection(entity: SectorEntityToken): Boolean {
                    val market = entity.market ?: return false
                    return PlayerTreasury.credits() >= manager.redirectCost(r, mode, market)
                }

                override fun getFuelColorAlphaMult(): Float = 0f

                override fun getFuelRangeMult(): Float = 0f

                override fun getStarSystemsToShow(): Set<StarSystemAPI> = systems
            },
        )
    }

    /** Days until the carrier reaches [target], by way of the beacon while it has not collected the cargo. */
    private fun daysTo(r: DispatchRecord, target: SectorEntityToken): Float {
        val fleet = Fleets.byId(r.fleetId) ?: return 0f
        val beacon = LootBeacons.byId(r.beaconId) ?: return RouteLocationCalculator.getTravelDays(fleet, target)
        return RouteLocationCalculator.getTravelDays(fleet, beacon) + RouteLocationCalculator.getTravelDays(beacon, target)
    }

    private fun redirect(mode: DispatchMode, market: MarketAPI) {
        val cost = manager.redirect(recordId, mode, market)
        if (cost == null) {
            dialog.textPanel.addPara(Text.get("dispatch.orders.redirectFailed"), Misc.getNegativeHighlightColor())
        } else {
            Text.para(dialog.textPanel, if (mode == DispatchMode.STORE) "dispatch.orders.redirected.store" else "dispatch.orders.redirected.sell", market.name)
            if (cost > 0f) AddRemoveCommodity.addCreditsLossText(Math.round(cost), dialog.textPanel)
        }
        showOptions()
    }

    // --- calling the carrier off -----------------------------------------------------------------

    private fun cancelTip(r: DispatchRecord): String {
        val fleet = Fleets.byId(r.fleetId)
        val beacon = LootBeacons.byId(r.beaconId)
        val cargo = when {
            r.stage == DispatchStage.TO_BEACON && beacon != null -> Text.format("dispatch.orders.cancelTip.toBeacon", LootBeacons.placeName(beacon))
            fleet == null -> ""
            fleet.isInHyperspace -> Text.format("dispatch.orders.cancelTip.hyperspace", destinationSystem(r))
            else -> Text.format("dispatch.orders.cancelTip.here", LootBeacons.placeName(fleet))
        }
        val released = releasedText(r)
        return if (cargo.isEmpty()) released else "$cargo\n\n$released"
    }

    private fun cancel() {
        if (!manager.cancel(recordId)) {
            dialog.textPanel.addPara(Text.get("dispatch.orders.cancelFailed"), Misc.getNegativeHighlightColor())
            return showOptions()
        }
        val r = record
        val beacon = LootBeacons.byId(r?.beaconId)
        when {
            r?.stage == DispatchStage.DROPPING -> Text.para(dialog.textPanel, "dispatch.orders.cancelledLater", destinationSystem(r))
            beacon != null -> Text.para(dialog.textPanel, "dispatch.orders.cancelled", LootBeacons.placeName(beacon))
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
        Markets.byId(r.targetMarketId)?.primaryEntity?.let { LootBeacons.placeName(it) } ?: "?"

    override fun optionMousedOver(optionText: String?, optionData: Any?) = Unit

    override fun advance(amount: Float) = Unit

    override fun backFromEngagement(battleResult: EngagementResultAPI?) = Unit

    override fun getContext(): Any? = null

    override fun getMemoryMap(): MutableMap<String, MemoryAPI> = mutableMapOf()

    private companion object {
        const val TEXT_PANEL_WIDTH = 230f
    }
}
