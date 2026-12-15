package theinvisiblehand.dispatch

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.CampaignFleetAPI
import com.fs.starfarer.api.campaign.CargoAPI
import com.fs.starfarer.api.campaign.CargoPickerListener
import com.fs.starfarer.api.campaign.CargoStackAPI
import com.fs.starfarer.api.campaign.InteractionDialogAPI
import com.fs.starfarer.api.campaign.InteractionDialogPlugin
import com.fs.starfarer.api.campaign.rules.MemoryAPI
import com.fs.starfarer.api.combat.EngagementResultAPI
import com.fs.starfarer.api.impl.campaign.rulecmd.AddRemoveCommodity
import com.fs.starfarer.api.ui.TooltipMakerAPI
import com.fs.starfarer.api.util.Misc
import org.lwjgl.input.Keyboard
import theinvisiblehand.core.dispatch.CargoKey
import theinvisiblehand.core.dispatch.CargoRoom
import theinvisiblehand.core.dispatch.CarrierKind
import theinvisiblehand.core.dispatch.DispatchRecord
import theinvisiblehand.core.dispatch.DispatchStage
import theinvisiblehand.game.CargoRules
import theinvisiblehand.game.Fleets
import theinvisiblehand.game.Markets
import theinvisiblehand.game.PlayerTreasury
import theinvisiblehand.text.Text

/**
 * New orders for a running dispatch: take the cargo to storage instead of selling it, or call the carrier
 * off. Opened from the dispatch's intel entry, by intercepting its courier, or from a task group's comm link;
 * the last two also let the player take cargo back. [onLeave] runs once the dialog has closed. [back] is for
 * a dialog opened from another menu: it replaces Leave and returns to that menu.
 */
class DispatchOrdersDialog(
    private val recordId: String,
    private val onLeave: (() -> Unit)? = null,
    private val back: (() -> Unit)? = null,
) : InteractionDialogPlugin {

    private enum class Option { TAKE_SOME, TAKE_ALL, STORE, CANCEL, LEAVE }

    private lateinit var dialog: InteractionDialogAPI
    private val manager get() = LootDispatchManager.get()
    private val record: DispatchRecord? get() = manager.record(recordId)
    private val player get() = Global.getSector().playerFleet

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
        carrier?.let { dialog.visualPanel.showFleetInfo(null, player, null, it, null) }
        val panel = dialog.textPanel
        panel.addPara(DispatchText.status(r))
        panel.addPara(Text.get(if (r.beaconId != null) "dispatch.beacon.holds" else "dispatch.orders.aboard"))
        DispatchText.manifest(panel, r.manifest)
        showOptions()
    }

    override fun optionSelected(optionText: String?, optionData: Any?) {
        when (optionData) {
            Option.TAKE_SOME -> pickCargo()
            Option.TAKE_ALL -> takeBack(record?.manifest?.associate { it.key to it.quantity }.orEmpty())
            Option.STORE -> storeInstead()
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
            manager.storageOffer(recordId)?.let { offer ->
                options.addOption(Text.format("dispatch.orders.option.store", offer.market.name), Option.STORE, storeTip(r, offer))
                if (PlayerTreasury.credits() < offer.freight) options.setEnabled(Option.STORE, false)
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

    // --- storage instead of a sale ---------------------------------------------------------------

    private fun storeTip(r: DispatchRecord, offer: LootDispatchManager.StorageOffer): String {
        if (r.carrier == CarrierKind.TASK_GROUP) return Text.get("dispatch.orders.option.storeTipGroup")
        // Freight goes by light-years between star systems, so a storage in the same system costs none.
        if (offer.freight <= 0f) return Text.get("dispatch.orders.option.storeTipNoFreight")
        val tip = Text.format("dispatch.orders.option.storeTipFreight", Text.credits(offer.freight))
        if (PlayerTreasury.credits() >= offer.freight) return tip
        return tip + "\n\n" + Text.format("dispatch.orders.cannotAffordFreight", Text.credits(PlayerTreasury.credits()))
    }

    private fun storeInstead() {
        val offer = manager.storeInstead(recordId)
        if (offer == null) {
            dialog.textPanel.addPara(Text.get("dispatch.orders.storeFailed"), Misc.getNegativeHighlightColor())
        } else {
            Text.para(dialog.textPanel, "dispatch.orders.stored", offer.market.name)
            if (offer.freight > 0f) AddRemoveCommodity.addCreditsLossText(Math.round(offer.freight), dialog.textPanel)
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
