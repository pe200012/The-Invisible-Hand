package theinvisiblehand.autotrade

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.SectorEntityToken
import com.fs.starfarer.api.campaign.comm.IntelInfoPlugin
import com.fs.starfarer.api.impl.campaign.ids.Factions
import com.fs.starfarer.api.impl.campaign.ids.Tags
import com.fs.starfarer.api.impl.campaign.intel.BaseIntelPlugin
import com.fs.starfarer.api.ui.Alignment
import com.fs.starfarer.api.ui.Fonts
import com.fs.starfarer.api.ui.SectorMapAPI
import com.fs.starfarer.api.ui.TooltipMakerAPI
import com.fs.starfarer.api.util.Misc
import theinvisiblehand.config.ModSettings
import theinvisiblehand.core.autotrade.AutoTradeAgent
import theinvisiblehand.game.Fleets
import theinvisiblehand.game.IntelEnding
import theinvisiblehand.game.StarsectorTradeMarkets
import theinvisiblehand.text.Text
import java.awt.Color

/**
 * Intel entry for one auto-trading fleet. Saved by the intel manager: never rename or move this class.
 *
 * Unlike v1, it declares intel tags, so it stays listed after it stops being "new".
 */
class AutoTradeIntel(val fleetId: String, fleetName: String) : BaseIntelPlugin() {

    var fleetName: String = fleetName
        private set

    /** Text key of the reason trading ended; null while trading. */
    private var stopReasonKey: String? = null

    private val agent: AutoTradeAgent? get() = AutoTradeManager.get().agent(fleetId)

    fun markStopped(reasonKey: String) {
        stopReasonKey = reasonKey
        IntelEnding.afterDelay(this)
    }

    override fun getName(): String {
        if (stopReasonKey == null) Fleets.byId(fleetId)?.let { fleetName = it.name }
        val title = Text.format("intel.title", fleetName)
        return if (stopReasonKey != null) Text.format("intel.titleStopped", title) else title
    }

    override fun getIcon(): String = TradeNotifications.ICON

    override fun getFactionForUIColors() = Global.getSector().playerFaction

    override fun getIntelTags(map: SectorMapAPI?): MutableSet<String> {
        val tags = super.getIntelTags(map)
        tags += Tags.INTEL_TRADE
        tags += Factions.PLAYER
        tags += nexTags
        return tags
    }

    override fun addBulletPoints(info: TooltipMakerAPI, mode: IntelInfoPlugin.ListInfoMode, isUpdate: Boolean, tc: Color, initPad: Float) {
        val reason = stopReasonKey
        if (reason != null) {
            info.addPara(Text.get(reason), tc, initPad)
            return
        }
        val a = agent ?: return
        info.addPara(ActivityText.forAgent(a), tc, initPad)
        Text.para(info, 0f, "intel.bulletProfit", Text.credits(a.totalProfit.toFloat()), color = tc)
    }

    override fun createSmallDescription(info: TooltipMakerAPI, width: Float, height: Float) {
        val fleet = if (stopReasonKey == null) Fleets.byId(fleetId) else null
        val a = agent
        val opad = 10f
        val pad = 3f
        val h = Misc.getHighlightColor()

        stopReasonKey?.let { info.addPara(Text.get(it), Misc.getGrayColor(), opad) }

        if (fleet != null) {
            heading(info, "intel.section.fleet")
            Text.para(info, pad, "intel.location", fleet.containingLocation?.nameWithLowercaseTypeShort ?: "?")
            Text.para(info, pad, "intel.capacity", Misc.getWithDGS(fleet.cargo.maxCapacity), Misc.getWithDGS(fleet.cargo.maxFuel))
            Text.para(info, pad, "intel.burn", Misc.getRoundedValueMaxOneAfterDecimal(fleet.fleetData.minBurnLevel))
        }
        if (a == null) return

        heading(info, "intel.section.status")
        info.addPara(ActivityText.forAgent(a), opad)
        if (a.unsettledCost > 0f) Text.para(info, pad, "intel.onAccount", Text.credits(a.unsettledCost))
        Text.para(info, pad, "intel.minProfit", Text.credits(ModSettings.current.search.minProfitPerDay))

        heading(info, "intel.section.statistics")
        Text.para(info, opad, "intel.totalProfit", Text.credits(a.totalProfit.toFloat()))
        TradeReport.pending(fleetId)?.let {
            val color = if (it >= 0f) Misc.getPositiveHighlightColor() else Misc.getNegativeHighlightColor()
            Text.para(info, pad, "intel.month", listOf(Text.credits(it) to color))
        }
        Text.para(info, pad, "intel.tradesCompleted", a.tradesCompleted)
        a.bestTrade?.let {
            Text.para(info, pad, "intel.bestTrade", Text.commodityName(it.commodityId), it.sourceName, it.destName, Text.credits(it.profit))
        }
        val history = a.tradeHistory
        val clock = Global.getSector().clock
        val recent = history.filter { clock.getElapsedDaysSince(it.timestamp) <= 30f }
        if (recent.isNotEmpty()) {
            val days = clock.getElapsedDaysSince(recent.first().timestamp).coerceAtLeast(1f)
            Text.para(info, pad, "intel.profitPerDay30", Text.credits(recent.sumOf { it.profit.toDouble() }.toFloat() / days))
        }
        history.groupingBy { it.commodityId }.eachCount().maxByOrNull { it.value }?.let { (id, count) ->
            Text.para(info, pad, "intel.mostTraded", Text.commodityName(id), count)
        }
        if (history.isEmpty()) return

        heading(info, "intel.section.recent")
        val entries = history.takeLast(ModSettings.current.behavior.historyDisplayCount).asReversed()
        val columns = listOf(
            entries.map { Text.commodityName(it.commodityId) },
            entries.map { Text.format("intel.routeCell", it.sourceName, it.destName) },
            entries.map { Misc.getWithDGS(it.quantity.toFloat()) },
            entries.map { Text.credits(it.profit) },
        )
        val headers = listOf("intel.column.commodity", "intel.column.route", "intel.column.quantity", "intel.column.profit").map(Text::get)
        val widths = columnWidths(info, width, headers, columns)
        info.beginTable(
            Global.getSector().playerFaction, 20f,
            headers[0], widths[0], headers[1], widths[1], headers[2], widths[2], headers[3], widths[3],
        )
        val tc = Misc.getTextColor()
        entries.forEachIndexed { i, entry ->
            val profitColor = if (entry.profit >= 0f) Misc.getPositiveHighlightColor() else Misc.getNegativeHighlightColor()
            info.addRow(
                Alignment.LMID, tc, columns[0][i],
                Alignment.LMID, tc, columns[1][i],
                Alignment.RMID, h, columns[2][i],
                Alignment.RMID, profitColor, columns[3][i],
            )
        }
        info.addTable("", 0, opad)
    }

    /**
     * Widths of the commodity, route, quantity and profit columns, together [total]. Each column fits its
     * longest entry; the route takes what is left, and the commodity column gives way first so that the
     * route keeps at least [MIN_ROUTE_SHARE] of the table.
     */
    private fun columnWidths(info: TooltipMakerAPI, total: Float, headers: List<String>, columns: List<List<String>>): List<Float> {
        val settings = Global.getSettings()
        val fit = headers.indices.map { i ->
            maxOf(settings.computeStringWidth(headers[i], HEADER_FONT), columns[i].maxOf { info.computeStringWidth(it) }) + CELL_PADDING
        }
        val quantity = fit[2]
        val profit = fit[3]
        val commodity = minOf(fit[0], total - quantity - profit - total * MIN_ROUTE_SHARE).coerceAtLeast(total * MIN_COMMODITY_SHARE)
        return listOf(commodity, total - commodity - quantity - profit, quantity, profit)
    }

    override fun getArrowData(map: SectorMapAPI?): MutableList<IntelInfoPlugin.ArrowData>? {
        val leg = agent?.leg ?: return null
        val from = StarsectorTradeMarkets.entity(leg.sourceId) ?: return null
        val to = StarsectorTradeMarkets.entity(leg.destId) ?: return null
        return mutableListOf(IntelInfoPlugin.ArrowData(10f, from, to, Global.getSector().playerFaction.baseUIColor))
    }

    override fun getMapLocation(map: SectorMapAPI?): SectorEntityToken? =
        if (stopReasonKey == null) Fleets.byId(fleetId) else null

    override fun getCommMessageSound(): String? = null

    private fun heading(info: TooltipMakerAPI, key: String) {
        val faction = Global.getSector().playerFaction
        info.addSectionHeading(Text.get(key), faction.baseUIColor, faction.darkUIColor, Alignment.MID, 10f)
    }

    companion object {
        private const val serialVersionUID = 1L

        /** Room a table cell needs beside its text. */
        private const val CELL_PADDING = 16f

        /** Table headers are set in Orbitron, wider than the cells' font. */
        private const val HEADER_FONT = Fonts.ORBITRON_20AA
        private const val MIN_ROUTE_SHARE = 0.35f
        private const val MIN_COMMODITY_SHARE = 0.15f

        /**
         * The tags Nexerelin files task groups under, so trade fleets are listed next to them. Read once:
         * the game logs an error for every lookup of a missing string.
         */
        private val nexTags: List<String> by lazy {
            listOfNotNull(
                nexString("nex_specialForces", "intelTag"),
                nexString("exerelin_misc", "intelTagPersonal"),
            )
        }

        private fun nexString(category: String, key: String): String? = try {
            Global.getSettings().getString(category, key)
        } catch (e: RuntimeException) {
            null
        }
    }
}
