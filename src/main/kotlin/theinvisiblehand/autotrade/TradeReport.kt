package theinvisiblehand.autotrade

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.econ.MonthlyReport
import com.fs.starfarer.api.campaign.econ.MonthlyReport.FDNode
import com.fs.starfarer.api.impl.campaign.shared.SharedData
import com.fs.starfarer.api.ui.TooltipMakerAPI
import com.fs.starfarer.api.util.Misc
import theinvisiblehand.core.autotrade.AutoTradeAgent
import theinvisiblehand.core.autotrade.FundingKind
import theinvisiblehand.core.autotrade.Ledger
import theinvisiblehand.core.autotrade.LotGroupKey
import theinvisiblehand.core.autotrade.LotLedger
import theinvisiblehand.core.autotrade.SaleSettlement
import theinvisiblehand.core.trade.BudgetSnapshot
import theinvisiblehand.game.Fleets
import theinvisiblehand.game.NexBridge
import theinvisiblehand.game.PlayerTreasury
import theinvisiblehand.text.Text

/**
 * Books auto-trade results into the current month's report and executes prepaid wallet refunds.
 * Spendable cash starts directly from real wallet balance `W` (never unpaid [TradeReport.pending]).
 */
class TradeLedger(
    private val fleetName: (String) -> String?,
    private val lotLedgerProvider: () -> LotLedger,
    private val reserveFloorProvider: () -> Float,
    private val hardCommitmentsProvider: () -> Float = { 0f },
    private val carrierEpochProvider: (String) -> String? = { null },
    private val groupIdProvider: (String) -> String? = { null },
) : Ledger {

    override fun lotLedger(): LotLedger = lotLedgerProvider()

    override fun currentPeriodId(): String {
        val clock = Global.getSector().clock
        return "${clock.cycle}-${clock.month}"
    }

    override fun budgetSnapshot(agents: Collection<AutoTradeAgent>): BudgetSnapshot {
        val book = lotLedgerProvider()
        val openPrepaid = book.openPrepaidCost().toFloat()
        val legacyU = book.openLegacyAccountCost().toFloat() + agents.sumOf { it.unsettledCost.toDouble() }.toFloat()
        return BudgetSnapshot(
            wallet = PlayerTreasury.credits(),
            debt = SharedData.getData().previousReport.debt.toFloat().coerceAtLeast(0f),
            reserveFloor = reserveFloorProvider().coerceAtLeast(0f),
            legacyAccountOwed = legacyU.coerceAtLeast(0f),
            hardCommitments = hardCommitmentsProvider().coerceAtLeast(0f),
            investedCapital = (openPrepaid + legacyU).coerceAtLeast(0f),
        )
    }

    override fun credits(): Float = budgetSnapshot(emptyList()).freeCash

    override fun settleSaleGroup(
        fleetId: String,
        groupKey: LotGroupKey,
        soldCost: Long,
        revenue: Long,
        blackMarketSales: Long,
    ): SaleSettlement {
        val settlement = SaleSettlement.compute(groupKey.fundingKind, soldCost, revenue)
        val groupId = groupIdProvider(fleetId)
        val epoch = carrierEpochProvider(fleetId)
        when (groupKey.fundingKind) {
            FundingKind.PREPAID_MONTHLY -> {
                if (settlement.immediateWallet > 0L) PlayerTreasury.deposit(settlement.immediateWallet.toFloat())
                // Only net profit enters income; absorbed losses are recorded for display and NEVER written to upkeep.
                if (settlement.monthlyIncome > 0L || settlement.absorbedLoss > 0L || blackMarketSales > 0L) {
                    TradeReport.book(
                        fleetId = fleetId,
                        fleetName = fleetName(fleetId),
                        groupId = groupId,
                        carrierEpoch = epoch,
                        incomeDelta = settlement.monthlyIncome.toFloat(),
                        upkeepDelta = 0f,
                    ) {
                        addPrepaidSale(
                            revenue = revenue.toFloat(),
                            cost = soldCost.toFloat(),
                            profit = settlement.monthlyIncome.toFloat(),
                            absorbedLoss = settlement.absorbedLoss.toFloat(),
                            blackMarket = blackMarketSales.toFloat(),
                        )
                    }
                }
            }
            FundingKind.LEGACY_ACCOUNT -> {
                TradeReport.book(
                    fleetId = fleetId,
                    fleetName = fleetName(fleetId),
                    groupId = groupId,
                    carrierEpoch = epoch,
                    incomeDelta = settlement.monthlyIncome.toFloat(),
                    upkeepDelta = settlement.monthlyExpense.toFloat(),
                ) {
                    addLegacyAccountSale(
                        revenue = revenue.toFloat(),
                        cost = soldCost.toFloat(),
                        blackMarket = blackMarketSales.toFloat(),
                    )
                }
            }
            FundingKind.LEGACY_CASH -> {
                if (settlement.immediateWallet > 0L) PlayerTreasury.deposit(settlement.immediateWallet.toFloat())
            }
        }
        return settlement
    }

    override fun recordPrepaidLoss(fleetId: String, cost: Long) {
        if (cost <= 0L) return
        TradeReport.book(
            fleetId = fleetId,
            fleetName = fleetName(fleetId),
            groupId = groupIdProvider(fleetId),
            carrierEpoch = carrierEpochProvider(fleetId),
            incomeDelta = 0f,
            upkeepDelta = 0f,
        ) {
            addCargoLoss(cost.toFloat())
        }
    }

    override fun recordLegacyAccountLoss(fleetId: String, cost: Long) {
        if (cost <= 0L) return
        val c = cost.toFloat()
        TradeReport.book(
            fleetId = fleetId,
            fleetName = fleetName(fleetId),
            groupId = groupIdProvider(fleetId),
            carrierEpoch = carrierEpochProvider(fleetId),
            incomeDelta = 0f,
            upkeepDelta = c,
        ) {
            addLegacyAccountLoss(c)
        }
    }

    override fun recordFeePaid(fleetId: String, fee: Long) {
        if (fee <= 0L) return
        TradeReport.book(
            fleetId = fleetId,
            fleetName = fleetName(fleetId),
            groupId = groupIdProvider(fleetId),
            carrierEpoch = carrierEpochProvider(fleetId),
            incomeDelta = 0f,
            upkeepDelta = 0f,
        ) {
            addFeePaid(fee.toFloat())
        }
    }

    // Whole credits, so tooltip figures add up cleanly to the report line.

    override fun bookSale(fleetId: String, revenue: Float, cost: Float, blackMarketSales: Float) {
        val r = whole(revenue)
        val c = whole(cost)
        val net = r - c
        TradeReport.book(
            fleetId = fleetId,
            fleetName = fleetName(fleetId),
            groupId = groupIdProvider(fleetId),
            carrierEpoch = carrierEpochProvider(fleetId),
            incomeDelta = if (net >= 0f) net else 0f,
            upkeepDelta = if (net < 0f) -net else 0f,
        ) {
            addSale(r, c, whole(blackMarketSales))
        }
    }

    override fun bookOffload(fleetId: String, revenue: Float, blackMarketSales: Float) {
        val r = whole(revenue)
        TradeReport.book(
            fleetId = fleetId,
            fleetName = fleetName(fleetId),
            groupId = groupIdProvider(fleetId),
            carrierEpoch = carrierEpochProvider(fleetId),
            incomeDelta = r,
            upkeepDelta = 0f,
        ) {
            addOffload(r, whole(blackMarketSales))
        }
    }

    override fun bookUnsold(fleetId: String, cost: Float) {
        val c = whole(cost)
        TradeReport.book(
            fleetId = fleetId,
            fleetName = fleetName(fleetId),
            groupId = groupIdProvider(fleetId),
            carrierEpoch = carrierEpochProvider(fleetId),
            incomeDelta = 0f,
            upkeepDelta = c,
        ) {
            addUnsold(c)
        }
    }

    private fun whole(credits: Float): Float = Math.round(credits).toFloat()

    override fun deposit(amount: Float) = PlayerTreasury.deposit(amount)
}

/**
 * Auto-trade's lines in the current month's report: keyed by stable task-group id plus entity generation
 * so rebuilding a task group within the same month never overwrites an existing node's `custom` line.
 */
internal object TradeReport {
    private const val NODE_ID = "tih_node_auto_trade"

    /** Deterministic subnode key combining stable group identity, fleet id and generation epoch. */
    internal fun nodeKey(groupId: String?, fleetId: String, carrierEpoch: String?): String {
        val epochSuffix = carrierEpoch?.substringAfterLast('|', missingDelimiterValue = "")?.takeIf { it.isNotBlank() }
        val gen = if (epochSuffix != null) "${fleetId}_e$epochSuffix" else fleetId
        return if (!groupId.isNullOrBlank()) "${NODE_ID}_${groupId}_$gen" else "${NODE_ID}_$gen"
    }

    /** What this month's lines will add to the player's credits; negative when they will take. */
    fun pending(): Float = lines().sumOf { (it.income - it.upkeep).toDouble() }.toFloat()

    /** [fleetId]'s share of [pending]; null when the fleet has no line this month. */
    fun pending(fleetId: String): Float? {
        val matching = lines().filter { (it.custom as TradeReportLine).fleetId == fleetId }
        if (matching.isEmpty()) return null
        return matching.sumOf { (it.income - it.upkeep).toDouble() }.toFloat()
    }

    /**
     * Adds [incomeDelta] and [upkeepDelta] to the node matching `(fleetId, groupId, carrierEpoch)` and
     * applies [details]. Never overwrites an existing [TradeReportLine] belonging to a different entity.
     */
    fun book(
        fleetId: String,
        fleetName: String?,
        groupId: String? = null,
        carrierEpoch: String? = null,
        incomeDelta: Float,
        upkeepDelta: Float,
        details: TradeReportLine.() -> Unit,
    ) {
        val node = findOrCreateLine(fleetId, fleetName, groupId, carrierEpoch)
        if (incomeDelta > 0f) node.income += incomeDelta
        if (upkeepDelta > 0f) node.upkeep += upkeepDelta
        (node.custom as TradeReportLine).details()
    }

    private fun report(): MonthlyReport = SharedData.getData().currentReport

    private fun lines(): List<FDNode> = report().allNodes.filter { it.custom is TradeReportLine }

    private fun findOrCreateLine(
        fleetId: String,
        fleetName: String?,
        groupId: String?,
        carrierEpoch: String?,
    ): FDNode {
        val existing = lines().firstOrNull { node ->
            val line = node.custom as TradeReportLine
            line.fleetId == fleetId && line.carrierEpoch == carrierEpoch
        }
        if (existing != null) return existing
        return newLine(fleetId, fleetName, groupId, carrierEpoch)
    }

    private fun newLine(
        fleetId: String,
        fleetName: String?,
        explicitGroupId: String?,
        carrierEpoch: String?,
    ): FDNode {
        val report = report()
        val fleetNode = report.getNode(MonthlyReport.FLEET)
        if (fleetNode.name == null) {
            fleetNode.name = "Fleet"
            fleetNode.custom = MonthlyReport.FLEET
            fleetNode.tooltipCreator = report.monthlyReportTooltip
        }
        val fleet = Fleets.byId(fleetId)
        val group = fleet?.let { NexBridge.reportNode(report, fleetNode, it) }
        val resolvedGroupId = explicitGroupId ?: fleet?.let { NexBridge.groupId(it) }
        val parent = group ?: fleetNode
        var key = nodeKey(resolvedGroupId, fleetId, carrierEpoch)
        var node = report.getNode(parent, key)
        // Guard against colliding with an existing node belonging to a different entity generation.
        var suffix = 1
        while (node.custom is TradeReportLine && ((node.custom as TradeReportLine).let { it.fleetId != fleetId || it.carrierEpoch != carrierEpoch })) {
            key = "${nodeKey(resolvedGroupId, fleetId, carrierEpoch)}_g$suffix"
            node = report.getNode(parent, key)
            suffix++
        }
        val isGenFollowUp = lines().any { (it.custom as TradeReportLine).let { l -> l.groupId != null && l.groupId == resolvedGroupId && l.fleetId != fleetId } }
        node.name = when {
            group != null && !isGenFollowUp -> Text.get("report.line")
            else -> Text.format("report.lineOf", fleet?.name ?: fleetName ?: "?")
        }
        node.icon = TradeNotifications.ICON
        if (node.custom !is TradeReportLine) {
            node.custom = TradeReportLine(fleetId, resolvedGroupId, carrierEpoch)
        }
        node.tooltipCreator = TradeReportTooltip()
        return node
    }
}

/**
 * What one fleet entity generation's auto-trade line in a month's report adds up.
 * Saved with the report: never rename or move this class.
 */
class TradeReportLine(
    val fleetId: String,
    val groupId: String? = null,
    val carrierEpoch: String? = null,
) {
    /** Proceeds of legacy legs' cargo sold. */
    var sales: Float = 0f
        private set

    /** What legacy cargo behind [sales] cost. */
    var salesCost: Float = 0f
        private set
    var offloaded: Float = 0f
        private set

    /** Purchase price of legacy cargo given up unsold. */
    var unsold: Float = 0f
        private set

    /** Included in sales totals. */
    var blackMarketSales: Float = 0f
        private set

    /** Pending monthly net profit from PREPAID_MONTHLY sales (`max(R - C, 0)`). */
    var prepaidProfit: Float = 0f
        private set

    /** Loss absorbed by reduced wallet refund on PREPAID_MONTHLY sales (`max(C - R, 0)`); never written to upkeep. */
    var absorbedLoss: Float = 0f
        private set

    /** Confirmed cargo loss on PREPAID_MONTHLY lots; never written to upkeep. */
    var cargoLoss: Float = 0f
        private set

    /** Fees already paid directly from the wallet (displayed for transparency, never double-charged). */
    var feesPaid: Float = 0f
        private set

    /** Net monthly settlement from LEGACY_ACCOUNT lots (`R - C`, or `-C` on loss/handover). */
    var legacyAccountNet: Float = 0f
        private set

    fun addPrepaidSale(revenue: Float, cost: Float, profit: Float, absorbedLoss: Float, blackMarket: Float) {
        sales += revenue
        salesCost += cost
        blackMarketSales += blackMarket
        prepaidProfit += profit
        this.absorbedLoss += absorbedLoss
    }

    fun addCargoLoss(cost: Float) {
        cargoLoss += cost
    }

    fun addFeePaid(fee: Float) {
        feesPaid += fee
    }

    fun addLegacyAccountSale(revenue: Float, cost: Float, blackMarket: Float) {
        sales += revenue
        salesCost += cost
        blackMarketSales += blackMarket
        legacyAccountNet += revenue - cost
    }

    fun addLegacyAccountLoss(cost: Float) {
        unsold += cost
        legacyAccountNet -= cost
    }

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
        val hl = Misc.getHighlightColor()
        val rows = buildList {
            if (line.prepaidProfit > 0f) {
                add("report.tooltip.prepaidProfit" to (Text.credits(line.prepaidProfit) to good))
            }
            if (line.absorbedLoss > 0f || line.cargoLoss > 0f) {
                val totalAbsorbed = line.absorbedLoss + line.cargoLoss
                add("report.tooltip.absorbedLoss" to (Text.credits(-totalAbsorbed) to bad))
            }
            if (line.feesPaid > 0f) {
                add("report.tooltip.feesPaid" to (Text.credits(-line.feesPaid) to hl))
            }
            if (line.legacyAccountNet != 0f) {
                val color = if (line.legacyAccountNet >= 0f) good else bad
                add("report.tooltip.legacyAccountNet" to (Text.credits(line.legacyAccountNet) to color))
            }
            if (line.sales > 0f && line.prepaidProfit == 0f && line.absorbedLoss == 0f && line.legacyAccountNet == 0f) {
                add("report.tooltip.sales" to (Text.credits(line.sales) to good))
                add("report.tooltip.salesCost" to (Text.credits(-line.salesCost) to bad))
            }
            if (line.offloaded > 0f) add("report.tooltip.offloaded" to (Text.credits(line.offloaded) to good))
            if (line.blackMarketSales > 0f) add("report.tooltip.blackMarketSales" to (Text.credits(line.blackMarketSales) to hl))
            if (line.unsold > 0f && line.legacyAccountNet == 0f) add("report.tooltip.unsold" to (Text.credits(-line.unsold) to bad))
        }
        rows.forEachIndexed { i, (key, value) -> Text.para(tooltip, if (i == 0) 0f else PAD, key, listOf(value)) }
    }

    private companion object {
        const val WIDTH = 400f
        const val PAD = 3f
    }
}
