package theinvisiblehand.autotrade

import com.fs.starfarer.api.campaign.econ.MonthlyReport
import com.fs.starfarer.api.campaign.econ.MonthlyReport.FDNode
import com.fs.starfarer.api.impl.campaign.shared.SharedData
import com.fs.starfarer.api.ui.TooltipMakerAPI
import com.fs.starfarer.api.util.Misc
import theinvisiblehand.core.autotrade.Ledger
import theinvisiblehand.game.Fleets
import theinvisiblehand.game.NexBridge
import theinvisiblehand.game.PlayerTreasury
import theinvisiblehand.text.Text

/**
 * Books auto-trade into the month's income report, which the game settles into the player's credits on
 * the 1st. [fleetName] names the line of a fleet that is no task group any more.
 */
class TradeLedger(private val fleetName: (String) -> String?) : Ledger {
    override fun credits(): Float =
        PlayerTreasury.credits() + TradeReport.pending() - SharedData.getData().previousReport.debt

    // Whole credits, so that the tooltip's figures add up to the line's as the game displays them.

    override fun bookSale(fleetId: String, revenue: Float, cost: Float, blackMarketSales: Float) {
        val r = whole(revenue)
        val c = whole(cost)
        TradeReport.book(fleetId, fleetName(fleetId), r - c) { addSale(r, c, whole(blackMarketSales)) }
    }

    override fun bookOffload(fleetId: String, revenue: Float, blackMarketSales: Float) {
        val r = whole(revenue)
        TradeReport.book(fleetId, fleetName(fleetId), r) { addOffload(r, whole(blackMarketSales)) }
    }

    override fun bookUnsold(fleetId: String, cost: Float) {
        val c = whole(cost)
        TradeReport.book(fleetId, fleetName(fleetId), -c) { addUnsold(c) }
    }

    private fun whole(credits: Float): Float = Math.round(credits).toFloat()

    override fun deposit(amount: Float) = PlayerTreasury.deposit(amount)
}

/**
 * Auto-trade's lines in the current month's report: one per fleet, under the task group's own entry
 * beside the upkeep Nexerelin books there, so that entry's net shows whether trading pays for the group.
 */
internal object TradeReport {
    private const val NODE_ID = "tih_node_auto_trade"

    /** What this month's lines will add to the player's credits; negative when they will take. */
    fun pending(): Float = lines().sumOf { (it.income - it.upkeep).toDouble() }.toFloat()

    /** [fleetId]'s share of [pending]; null when the fleet has no line this month. */
    fun pending(fleetId: String): Float? = line(fleetId)?.let { it.income - it.upkeep }

    /** Adds [net] to [fleetId]'s line, as income when positive and as an expense when negative, and [details] to its tooltip. */
    fun book(fleetId: String, fleetName: String?, net: Float, details: TradeReportLine.() -> Unit) {
        val node = line(fleetId) ?: newLine(fleetId, fleetName)
        if (net >= 0f) node.income += net else node.upkeep -= net
        (node.custom as TradeReportLine).details()
    }

    private fun report(): MonthlyReport = SharedData.getData().currentReport

    private fun lines(): List<FDNode> = report().allNodes.filter { it.custom is TradeReportLine }

    private fun line(fleetId: String): FDNode? = lines().firstOrNull { (it.custom as TradeReportLine).fleetId == fleetId }

    private fun newLine(fleetId: String, fleetName: String?): FDNode {
        val report = report()
        val fleetNode = report.getNode(MonthlyReport.FLEET)
        if (fleetNode.name == null) { // CoreScript fills it in like this on every economy tick
            fleetNode.name = "Fleet"
            fleetNode.custom = MonthlyReport.FLEET
            fleetNode.tooltipCreator = report.monthlyReportTooltip
        }
        val fleet = Fleets.byId(fleetId)
        val group = fleet?.let { NexBridge.reportNode(report, fleetNode, it) }
        val node = if (group != null) report.getNode(group, NODE_ID) else report.getNode(fleetNode, "${NODE_ID}_$fleetId")
        node.name = if (group != null) Text.get("report.line") else Text.format("report.lineOf", fleet?.name ?: fleetName ?: "?")
        node.icon = TradeNotifications.ICON
        node.custom = TradeReportLine(fleetId)
        node.tooltipCreator = TradeReportTooltip()
        return node
    }
}

/**
 * What one fleet's auto-trade line in a month's report adds up; its net equals the line's.
 * Saved with the report: never rename or move this class.
 */
class TradeReportLine(val fleetId: String) {
    /** Proceeds of the legs' cargo sold. */
    var sales: Float = 0f
        private set

    /** What the cargo behind [sales] cost. */
    var salesCost: Float = 0f
        private set
    var offloaded: Float = 0f
        private set

    /** Purchase price of cargo given up unsold. */
    var unsold: Float = 0f
        private set

    /** Included in [sales] and [offloaded]. */
    var blackMarketSales: Float = 0f
        private set

    fun addSale(revenue: Float, cost: Float, blackMarket: Float) {
        blackMarketSales += blackMarket
        sales += revenue
        salesCost += cost
    }

    fun addOffload(revenue: Float, blackMarket: Float) {
        blackMarketSales += blackMarket
        offloaded += revenue
    }

    fun addUnsold(cost: Float) {
        unsold += cost
    }
}

/** Tooltip of an auto-trade line in the income report. Saved with the report: never rename or move this class. */
class TradeReportTooltip : TooltipMakerAPI.TooltipCreator {
    override fun isTooltipExpandable(tooltipParam: Any?): Boolean = false

    override fun getTooltipWidth(tooltipParam: Any?): Float = WIDTH

    /** The income panel passes the line's node as [tooltipParam]. */
    override fun createTooltip(tooltip: TooltipMakerAPI, expanded: Boolean, tooltipParam: Any?) {
        val line = (tooltipParam as? FDNode)?.custom as? TradeReportLine ?: return
        val good = Misc.getPositiveHighlightColor()
        val bad = Misc.getNegativeHighlightColor()
        val rows = buildList {
            if (line.sales > 0f) {
                add("report.tooltip.sales" to (Text.credits(line.sales) to good))
                add("report.tooltip.salesCost" to (Text.credits(-line.salesCost) to bad))
            }
            if (line.offloaded > 0f) add("report.tooltip.offloaded" to (Text.credits(line.offloaded) to good))
            if (line.blackMarketSales > 0f) add("report.tooltip.blackMarketSales" to (Text.credits(line.blackMarketSales) to Misc.getHighlightColor()))
            if (line.unsold > 0f) add("report.tooltip.unsold" to (Text.credits(-line.unsold) to bad))
        }
        rows.forEachIndexed { i, (key, value) -> Text.para(tooltip, if (i == 0) 0f else PAD, key, listOf(value)) }
    }

    private companion object {
        const val WIDTH = 400f
        const val PAD = 3f
    }
}
