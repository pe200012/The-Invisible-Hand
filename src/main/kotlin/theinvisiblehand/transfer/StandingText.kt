package theinvisiblehand.transfer

import com.fs.starfarer.api.ui.TooltipMakerAPI
import com.fs.starfarer.api.util.Misc
import theinvisiblehand.core.time.NEVER
import theinvisiblehand.core.transfer.StandingKind
import theinvisiblehand.core.transfer.StandingSchedule
import theinvisiblehand.core.transfer.StandingTransfer
import theinvisiblehand.game.CampaignClock
import theinvisiblehand.game.Markets
import theinvisiblehand.procurement.Counts
import theinvisiblehand.text.Text

/** How standing transfers read in their intel entries and in the dialog. */
internal object StandingText {
    fun title(s: StandingTransfer): String = when {
        s.kind == StandingKind.CLEAR -> Text.format("xfer.standing.title.CLEAR", sources(s))
        s.intoStockpile -> Text.format("xfer.standing.title.TOP_UP_STOCKPILE", market(s.destinationMarketId))
        else -> Text.format("xfer.standing.title.${s.kind.name}", market(s.destinationMarketId))
    }

    fun schedule(schedule: StandingSchedule): String = Text.get("xfer.standing.schedule.${schedule.name}")

    fun reorder(ratio: Float): String =
        if (ratio >= 0.99f || ratio <= 0f) Text.get("xfer.standing.reorder.any")
        else Text.format("xfer.standing.reorder.below", Math.round(ratio * 100f))

    /** What the standing transfer does now or waits for. */
    fun status(s: StandingTransfer): String {
        val manager = TransferManager.get()
        s.pause?.let { return Text.format("xfer.standing.status.paused", Text.get("xfer.standing.pause.${it.name}")) }
        manager.order(s.runOrderId)?.let { return TransferIntel.status(it) }
        if (manager.waitsForGroup(s)) return Text.get("xfer.standing.status.waitingForGroup")
        return when (s.schedule) {
            StandingSchedule.WHEN_HALF_FULL -> Text.get("xfer.standing.status.whenHalfFull")
            StandingSchedule.AFTER_PRODUCTION ->
                Text.get(if (s.lastCycleAt == NEVER) "xfer.standing.status.soon" else "xfer.standing.status.afterProduction")
            else -> {
                val left = if (s.lastCycleAt == NEVER || s.runNow) 0f else s.schedule.days - CampaignClock.daysSince(s.lastCycleAt)
                if (left <= 0f) Text.get("xfer.standing.status.soon") else Text.format("xfer.standing.status.nextIn", Counts.days(left))
            }
        }
    }

    /** The route, the goods, the schedule and, once it has run, the totals. */
    fun describe(info: TooltipMakerAPI, s: StandingTransfer, groupName: String?, pad: Float) {
        val line = 3f
        var next = pad
        fun para(key: String, vararg args: Any) {
            Text.para(info, next, key, *args)
            next = line
        }
        groupName?.let { para("xfer.standing.desc.group", it) }
        para("xfer.standing.desc.from", sources(s))
        when {
            s.kind == StandingKind.CLEAR -> para("xfer.standing.desc.sell")
            s.intoStockpile -> para("xfer.standing.desc.intoStockpile", market(s.destinationMarketId))
            else -> para("xfer.standing.desc.into", market(s.destinationMarketId))
        }
        when (s.kind) {
            StandingKind.GATHER -> {
                val goods = if (s.everything) Text.get("xfer.standing.desc.allGoods") else names(s, withAmounts = false)
                para(if (s.ships) "xfer.standing.desc.movesWithShips" else "xfer.standing.desc.moves", goods)
            }
            StandingKind.CLEAR ->
                if (s.lines.isEmpty()) para("xfer.standing.desc.keepsNothing") else para("xfer.standing.desc.keeps", names(s, withAmounts = true))
            StandingKind.TOP_UP -> {
                para("xfer.standing.desc.levels", names(s, withAmounts = true))
                para("xfer.standing.desc.reorder", reorder(s.reorderRatio))
            }
        }
        para("xfer.standing.desc.schedule", schedule(s.schedule))
        val activeOrder = TransferManager.get().order(s.runOrderId)
        if (activeOrder != null && activeOrder.isMultiSource()) {
            para("xfer.intel.from", market(activeOrder.activeSourceId()))
            if (activeOrder.remainingStops() > 0) {
                val rest = activeOrder.extraSources.joinToString(Text.get("xfer.standing.listSeparator")) { market(it) }
                para("xfer.intel.moreStops", rest)
            }
        }
        if (s.runs == 0) return
        next = pad
        para("xfer.standing.desc.runs", s.runs)
        if (s.unitsMoved > 0 || s.shipsMoved > 0) para("xfer.standing.desc.moved", Counts.units(s.unitsMoved), Counts.ships(s.shipsMoved))
        if (s.unitsSold > 0) para("xfer.standing.desc.sold", Counts.units(s.unitsSold), Text.credits(s.revenue))
        if (s.towFees > 0f) para("xfer.standing.desc.towFees", Text.credits(s.towFees))
    }

    fun sources(s: StandingTransfer): String = s.sources.joinToString(Text.get("xfer.standing.listSeparator")) { market(it) }

    private fun market(id: String?): String = Markets.byId(id)?.name ?: id ?: "?"

    private fun names(s: StandingTransfer, withAmounts: Boolean): String {
        val shown = s.lines.take(LISTED).joinToString(Text.get("xfer.standing.listSeparator")) {
            if (withAmounts) Text.format("xfer.standing.lineAmount", it.name, Misc.getWithDGS(it.amount)) else it.name
        }
        return if (s.lines.size > LISTED) Text.format("xfer.standing.listMore", shown, s.lines.size - LISTED) else shown
    }

    private const val LISTED = 6
}
