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

    /**
     * Lists [manifest], largest stacks first, down two columns when every name fits in one, else down one;
     * [MANIFEST_ROWS] rows at most.
     */
    fun manifest(panel: TextPanelAPI, manifest: List<ManifestLine>) {
        if (manifest.isEmpty()) return
        val lines = manifest.sortedByDescending { it.quantity }
        val names = lines.map { DispatchPricing.displayName(it.key) }
        val amounts = lines.map { Misc.getWithDGS(Math.round(it.quantity).toFloat()) }
        val info = panel.beginTooltip()
        val width = panel.dialog.textWidth.takeIf { it > 0f }?.let { minOf(it - 20f, MANIFEST_WIDTH) } ?: MANIFEST_WIDTH
        val valueWidth = amounts.maxOf { info.computeStringWidth(it) } + 4f
        val twoColumns = names.all { info.computeStringWidth(it) <= width / 2f - valueWidth - VALUE_PAD - 4f }
        val columns = if (twoColumns) 2 else 1
        val shown = minOf(lines.size, MANIFEST_ROWS * columns)
        val rows = (shown + columns - 1) / columns
        info.beginGridFlipped(width / columns, columns, valueWidth, VALUE_PAD)
        for (i in 0 until shown) info.addToGrid(i / rows, i % rows, names[i], amounts[i])
        info.addGrid(0f)
        if (lines.size > shown) Text.para(info, 3f, "dispatch.intel.cargoMore", lines.size - shown)
        panel.addTooltip()
    }

    private const val MANIFEST_WIDTH = 440f
    private const val MANIFEST_ROWS = 8
    private const val VALUE_PAD = 10f

    /** Where the cargo of [r] is and where it goes. */
    fun status(r: DispatchRecord): String {
        val target = Markets.byId(r.targetMarketId)?.name ?: "?"
        val carrier = Fleets.byId(r.fleetId)?.name ?: "?"
        val place = CargoSites.byId(r.siteId)?.let { CargoSites.where(it) } ?: "?"
        return when (r.stage) {
            DispatchStage.TO_SITE -> Text.format("dispatch.intel.status.toSite", carrier, place)
            DispatchStage.TRAVELING ->
                Text.format(if (r.mode == DispatchMode.STORE) "dispatch.intel.status.storing" else "dispatch.intel.status.selling", target)
            DispatchStage.ORPHANED -> Text.format("dispatch.intel.status.orphaned", place)
            DispatchStage.DROPPING -> Text.format("dispatch.intel.status.dropping", carrier)
            DispatchStage.AWAITING_DISPATCH -> Text.format("dispatch.intel.status.awaitingDispatch", place, target)
            else -> Text.get("dispatch.intel.status.other")
        }
    }
}
