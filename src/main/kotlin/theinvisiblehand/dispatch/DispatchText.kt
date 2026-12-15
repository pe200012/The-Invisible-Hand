package theinvisiblehand.dispatch

import com.fs.starfarer.api.campaign.TextPanelAPI
import com.fs.starfarer.api.util.Misc
import theinvisiblehand.core.dispatch.CargoRoom
import theinvisiblehand.core.dispatch.DispatchMode
import theinvisiblehand.core.dispatch.DispatchRecord
import theinvisiblehand.core.dispatch.DispatchStage
import theinvisiblehand.core.dispatch.ManifestLine
import theinvisiblehand.game.Fleets
import theinvisiblehand.game.Markets
import theinvisiblehand.text.Text

/** Text the dispatch dialogs and the intel entry share. */
internal object DispatchText {

    fun room(room: CargoRoom): String = Text.format(
        "dispatch.room",
        Misc.getWithDGS(room.cargo), Misc.getWithDGS(room.fuel), Misc.getWithDGS(room.personnel),
    )

    /** Lists [manifest], largest stacks first. */
    fun manifest(panel: TextPanelAPI, manifest: List<ManifestLine>) {
        for (line in manifest.sortedByDescending { it.quantity }) {
            Text.para(panel, "dispatch.intel.cargoLine", DispatchPricing.displayName(line.key), Math.round(line.quantity))
        }
    }

    /** Where the cargo of [r] is and where it goes. */
    fun status(r: DispatchRecord): String {
        val target = Markets.byId(r.targetMarketId)?.name ?: "?"
        val carrier = Fleets.byId(r.fleetId)?.name ?: "?"
        val place = LootBeacons.byId(r.beaconId)?.let { LootBeacons.placeName(it) } ?: "?"
        return when (r.stage) {
            DispatchStage.TO_BEACON -> Text.format("dispatch.intel.status.toBeacon", carrier, place)
            DispatchStage.TRAVELING ->
                Text.format(if (r.mode == DispatchMode.STORE) "dispatch.intel.status.storing" else "dispatch.intel.status.selling", target)
            DispatchStage.ORPHANED -> Text.format("dispatch.intel.status.orphaned", place)
            DispatchStage.DROPPING -> Text.format("dispatch.intel.status.dropping", carrier)
            else -> Text.get("dispatch.intel.status.other")
        }
    }
}
