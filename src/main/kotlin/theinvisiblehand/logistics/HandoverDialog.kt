package theinvisiblehand.logistics

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.CampaignFleetAPI
import com.fs.starfarer.api.campaign.CargoAPI
import com.fs.starfarer.api.campaign.CargoPickerListener
import com.fs.starfarer.api.campaign.CargoStackAPI
import com.fs.starfarer.api.campaign.FleetMemberPickerListener
import com.fs.starfarer.api.campaign.InteractionDialogAPI
import com.fs.starfarer.api.campaign.InteractionDialogPlugin
import com.fs.starfarer.api.campaign.econ.MarketAPI
import com.fs.starfarer.api.campaign.rules.MemoryAPI
import com.fs.starfarer.api.combat.EngagementResultAPI
import com.fs.starfarer.api.fleet.FleetMemberAPI
import com.fs.starfarer.api.impl.campaign.fleets.RouteLocationCalculator
import com.fs.starfarer.api.ui.TooltipMakerAPI
import com.fs.starfarer.api.util.Misc
import org.lwjgl.input.Keyboard
import theinvisiblehand.core.dispatch.CargoKey
import theinvisiblehand.core.dispatch.CargoRoom
import theinvisiblehand.core.logistics.Haul
import theinvisiblehand.dispatch.DispatchPricing
import theinvisiblehand.dispatch.DispatchText
import theinvisiblehand.game.CargoRules
import theinvisiblehand.game.TravelTime
import theinvisiblehand.procurement.Counts
import theinvisiblehand.text.Text
import theinvisiblehand.transfer.StorageWindow
import theinvisiblehand.ui.UiSounds

/** One order's side of a handover: what its task group carries and what the player does with it. */
interface Handover {
    /** Text key of the line that introduces what is aboard. */
    val introKey: String

    /** Text key of the same line when the group hails the player on arriving, formatted with its name. */
    val arrivalKey: String

    /** The order's haul while its group waits with the player; null once it does not. */
    fun haul(): Haul?

    fun fleet(): CampaignFleetAPI?

    /** Moves up to the given quantities into the player's holds; returns the units moved. */
    fun takeGoods(items: Map<CargoKey, Float>): Int

    /** Moves towed ships into the player's fleet while it has room; returns how many joined. */
    fun takeShips(members: List<FleetMemberAPI>): Int

    /** The group takes what is still aboard to the storage at [market]. */
    fun sendRestToStorage(market: MarketAPI)
}

/**
 * Handing over what a task group carries for a procurement or transfer order once it is with the player:
 * goods into the player's holds, ships into the player's fleet, the rest to a storage. Opened from the
 * group's comm link, where [back] returns to it; or, with [arrival], as the group hails the player on
 * arriving, where leaving closes the dialog.
 */
class HandoverDialog(
    private val handover: Handover,
    private val back: () -> Unit,
    private val arrival: Boolean = false,
) : InteractionDialogPlugin {

    private enum class Option { TAKE_EVERYTHING, TAKE_SOME, TAKE_ALL, TAKE_SHIPS, TAKE_ALL_SHIPS, STORE, STORE_NEAREST, STORE_PICK, MENU, BACK }

    private lateinit var dialog: InteractionDialogAPI
    private val haul: Haul? get() = handover.haul()
    private val player get() = Global.getSector().playerFleet

    override fun init(dialog: InteractionDialogAPI) {
        this.dialog = dialog
        if (arrival) handover.fleet()?.commander?.let { dialog.visualPanel.showPersonInfo(it, true) }
        describe()
        showOptions()
    }

    private fun leave() = if (arrival) dialog.dismiss() else back()

    override fun optionSelected(optionText: String?, optionData: Any?) {
        when (optionData) {
            Option.TAKE_EVERYTHING -> haul?.let { h -> takeAll(h) }
            Option.TAKE_SOME -> pickGoods()
            Option.TAKE_ALL -> haul?.let { h -> takeGoods(h.manifest.associate { it.key to it.quantity }) }
            Option.TAKE_SHIPS -> pickShips()
            Option.TAKE_ALL_SHIPS -> haul?.let { h -> takeShips(Hauls.ships(h)) }
            Option.STORE -> showStorageOptions()
            Option.STORE_NEAREST -> nearestStorage()?.let { store(it.market) } ?: showOptions()
            Option.STORE_PICK -> pickStorage()
            Option.MENU -> showOptions()
            Option.BACK -> leave()
        }
    }

    private fun describe() {
        val h = haul
        val text = dialog.textPanel
        if (h == null) {
            text.addPara(Text.get("proc.handover.notHere"))
            return
        }
        if (arrival) Text.para(text, handover.arrivalKey, handover.fleet()?.name ?: "") else text.addPara(Text.get(handover.introKey))
        DispatchText.manifest(text, h.manifest)
        val ships = Hauls.ships(h)
        if (ships.isNotEmpty()) Text.para(text, "proc.handover.ships", ships.size)
        if (arrival && h.towFeePaid > 0f) Text.para(text, "proc.handover.towFeePaid", Text.credits(h.towFeePaid))
    }

    private fun showOptions() {
        val options = dialog.optionPanel
        options.clearOptions()
        val o = haul
        if (o != null) {
            val ships = Hauls.ships(o)
            val goodsFit = CargoRules.room(player.cargo).holds(CargoRules.load(o.manifest))
            if (o.manifest.isNotEmpty() && ships.isNotEmpty() && goodsFit && fleetRoom() >= ships.size) {
                options.addOption(Text.get("proc.handover.option.takeEverything"), Option.TAKE_EVERYTHING)
            }
            if (o.manifest.isNotEmpty()) {
                options.addOption(Text.get("proc.handover.option.takeSome"), Option.TAKE_SOME, Text.get("proc.handover.option.takeSomeTip"))
                options.addOption(Text.get("proc.handover.option.takeAll"), Option.TAKE_ALL)
                options.addOptionTooltipAppender(Option.TAKE_ALL) { info, _ -> roomTip(info, o) }
                if (!CargoRules.room(player.cargo).holds(CargoRules.load(o.manifest))) {
                    options.addOptionConfirmation(
                        Option.TAKE_ALL, Text.get("proc.handover.overloadConfirm"), Text.get("proc.handover.option.takeAll"),
                        Text.get("proc.dialog.option.back"),
                    )
                }
            }
            if (ships.isNotEmpty()) {
                val room = fleetRoom()
                val full = room <= 0
                val tip = Text.get(if (full) "proc.handover.option.takeShipsFull" else "proc.handover.option.takeShipsTip")
                options.addOption(Text.get("proc.handover.option.takeShips"), Option.TAKE_SHIPS, tip)
                if (full) options.setEnabled(Option.TAKE_SHIPS, false)
                options.addOption(Text.get("proc.handover.option.takeAllShips"), Option.TAKE_ALL_SHIPS)
                if (room < ships.size) {
                    options.setEnabled(Option.TAKE_ALL_SHIPS, false)
                    options.setTooltip(Option.TAKE_ALL_SHIPS, Text.format("proc.handover.option.takeAllShipsRoom", room))
                }
            }
            options.addOption(Text.get("proc.handover.option.store"), Option.STORE, Text.get("proc.handover.option.storeTip"))
        }
        if (arrival && o != null) {
            options.addOption(Text.get("proc.handover.option.later"), Option.BACK, Text.get("proc.handover.option.laterTip"))
        } else {
            options.addOption(Text.get(if (arrival) "proc.handover.option.leave" else "proc.dialog.option.back"), Option.BACK)
        }
        options.setShortcut(Option.BACK, Keyboard.KEY_ESCAPE, false, false, false, true)
    }

    private fun roomTip(info: TooltipMakerAPI, o: Haul) {
        val load = CargoRules.load(o.manifest)
        val room = CargoRules.room(player.cargo)
        Text.para(
            info, 0f, "proc.handover.room", DispatchText.room(load), DispatchText.room(room),
            highlight = if (room.holds(load)) Misc.getHighlightColor() else Misc.getNegativeHighlightColor(),
        )
    }

    private fun fleetRoom(): Int = Global.getSettings().maxShipsInFleet - player.fleetData.membersListCopy.size

    // --- goods ---------------------------------------------------------------------------------

    private fun pickGoods() {
        val o = haul ?: return showOptions()
        val fleet = handover.fleet() ?: return showOptions()
        val offer = Global.getFactory().createCargo(true)
        for (line in o.manifest) {
            val aboard = minOf(line.quantity, CargoRules.quantity(fleet.cargo, line.key))
            if (aboard > 0f) offer.addItems(CargoRules.itemType(line.kind), CargoRules.itemData(line.key), aboard)
        }
        offer.sort()
        val room = CargoRules.room(player.cargo)
        val settings = Global.getSettings()
        dialog.showCargoPickerDialog(
            Text.get("proc.handover.picker.title"),
            Text.get("proc.handover.picker.confirm"),
            Text.get("proc.handover.picker.cancel"),
            false,
            PICKER_TEXT_WIDTH,
            settings.screenWidth * 0.75f,
            settings.screenHeight * 0.8f,
            offer,
            object : CargoPickerListener {
                override fun pickedCargo(cargo: CargoAPI) {
                    UiSounds.confirm()
                    takeGoods(CargoRules.quantities(cargo))
                }

                override fun cancelledCargoSelection() = showOptions()

                override fun recreateTextPanel(
                    panel: TooltipMakerAPI,
                    cargo: CargoAPI,
                    pickedUp: CargoStackAPI?,
                    pickedUpFromSource: Boolean,
                    combined: CargoAPI,
                ) {
                    val load = CargoRoom(combined.spaceUsed, combined.fuel, combined.totalPersonnel.toFloat())
                    Text.para(
                        panel, 0f, "proc.handover.picker.room", DispatchText.room(room),
                        highlight = if (room.holds(load)) Misc.getHighlightColor() else Misc.getNegativeHighlightColor(),
                    )
                }
            },
        )
    }

    private fun takeGoods(items: Map<CargoKey, Float>) {
        val units = handover.takeGoods(items)
        if (units > 0) Text.para(dialog.textPanel, "proc.handover.tookGoods", Counts.units(units))
        afterHandover()
    }

    // --- ships ---------------------------------------------------------------------------------

    private fun pickShips() {
        val o = haul ?: return showOptions()
        val ships = Hauls.ships(o)
        if (ships.isEmpty()) return showOptions()
        // A picker narrower than a few icons wraps its title and puts its buttons over the ships.
        val columns = ships.size.coerceIn(MIN_SHIP_COLUMNS, SHIP_COLUMNS)
        val rows = (ships.size + columns - 1) / columns
        dialog.showFleetMemberPickerDialog(
            Text.format("proc.handover.ships.title", fleetRoom()),
            Text.get("proc.handover.picker.confirm"),
            Text.get("proc.handover.picker.cancel"),
            minOf(rows, SHIP_ROWS), columns, SHIP_ICON, true, true, ships,
            object : FleetMemberPickerListener {
                override fun pickedFleetMembers(members: List<FleetMemberAPI>) {
                    UiSounds.confirm()
                    takeShips(members)
                }

                override fun cancelledFleetMemberPicking() = showOptions()
            },
        )
    }

    private fun takeShips(members: List<FleetMemberAPI>) {
        val joined = handover.takeShips(members)
        if (joined > 0) Text.para(dialog.textPanel, "proc.handover.tookShips", Counts.ships(joined))
        if (joined < members.size) dialog.textPanel.addPara(Text.get("proc.handover.fleetFull"), Misc.getNegativeHighlightColor())
        afterHandover()
    }

    /** All goods into the player's holds and all ships into the fleet, offered only when both fit. */
    private fun takeAll(h: Haul) {
        val units = handover.takeGoods(h.manifest.associate { it.key to it.quantity })
        if (units > 0) Text.para(dialog.textPanel, "proc.handover.tookGoods", Counts.units(units))
        haul?.let { takeShips(Hauls.ships(it)) } ?: afterHandover()
    }

    /** Once nothing is left aboard, the group has left; back to the comm link. */
    private fun afterHandover() {
        if (haul == null) {
            dialog.textPanel.addPara(Text.get("proc.handover.done"))
            return leave()
        }
        showOptions()
    }

    // --- the rest to a storage -----------------------------------------------------------------

    private class StorageChoice(val market: MarketAPI, val days: Float)

    private fun nearestStorage(): StorageChoice? {
        val scale = TravelTime.scale(player)
        return DispatchPricing.storageMarkets()
            .map { StorageChoice(it, RouteLocationCalculator.getTravelDays(player, it.primaryEntity) * scale) }
            .minByOrNull { it.days }
    }

    private fun showStorageOptions() {
        val options = dialog.optionPanel
        options.clearOptions()
        val nearest = nearestStorage()
        if (nearest != null) {
            options.addOption(Text.format("dispatch.destination.nearestStorage", nearest.market.name, Counts.days(nearest.days)), Option.STORE_NEAREST)
            options.addOption(Text.get("proc.dialog.option.pickStorage"), Option.STORE_PICK)
        } else {
            options.addOption(Text.get("proc.dialog.option.noStorage"), Option.STORE_NEAREST)
            options.setEnabled(Option.STORE_NEAREST, false)
        }
        options.addOption(Text.get("proc.dialog.option.back"), Option.MENU)
        options.setShortcut(Option.MENU, Keyboard.KEY_ESCAPE, false, false, false, true)
    }

    private fun pickStorage() {
        val window = StorageWindow(
            onPick = { store(it) },
            onClose = { showStorageOptions() },
            days = StorageWindow.daysFrom(player),
            withEmpty = true,
            confirmKey = "xfer.storages.select",
            distanceKey = "xfer.storages.whereFromYou",
        )
        dialog.showCustomDialog(window.width, window.height, window)
    }

    private fun store(market: MarketAPI) {
        handover.sendRestToStorage(market)
        Text.para(dialog.textPanel, "proc.handover.storing", market.name)
        leave()
    }

    override fun optionMousedOver(optionText: String?, optionData: Any?) = Unit

    override fun advance(amount: Float) = Unit

    override fun backFromEngagement(battleResult: EngagementResultAPI?) = Unit

    override fun getContext(): Any? = null

    override fun getMemoryMap(): MutableMap<String, MemoryAPI> = mutableMapOf()

    private companion object {
        const val PICKER_TEXT_WIDTH = 320f
        const val SHIP_COLUMNS = 8
        const val MIN_SHIP_COLUMNS = 5
        const val SHIP_ROWS = 4
        const val SHIP_ICON = 80f
    }
}
