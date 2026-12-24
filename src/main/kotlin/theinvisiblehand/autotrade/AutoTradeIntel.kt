package theinvisiblehand.autotrade

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.SectorEntityToken
import com.fs.starfarer.api.campaign.comm.IntelInfoPlugin
import com.fs.starfarer.api.impl.campaign.ids.Factions
import com.fs.starfarer.api.impl.campaign.ids.Tags
import com.fs.starfarer.api.impl.campaign.intel.BaseIntelPlugin
import com.fs.starfarer.api.ui.Alignment
import com.fs.starfarer.api.ui.Fonts
import com.fs.starfarer.api.ui.IntelUIAPI
import com.fs.starfarer.api.ui.SectorMapAPI
import com.fs.starfarer.api.ui.TooltipMakerAPI
import com.fs.starfarer.api.util.Misc
import theinvisiblehand.config.ModSettings
import theinvisiblehand.core.autotrade.AgentPhase
import theinvisiblehand.core.autotrade.AutoTradeAgent
import theinvisiblehand.game.CampaignClock
import theinvisiblehand.game.CombatReconciler
import theinvisiblehand.game.Fleets
import theinvisiblehand.game.IntelEnding
import theinvisiblehand.game.NexBridge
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
            val cargo = Fleets.cargo(fleet)
            Text.para(info, pad, "intel.capacity", Misc.getWithDGS(cargo.maxCapacity), Misc.getWithDGS(cargo.maxFuel))
            Text.para(info, pad, "intel.burn", Misc.getRoundedValueMaxOneAfterDecimal(fleet.fleetData.minBurnLevel))
        }
        if (a == null) return

        heading(info, "intel.section.status")
        info.addPara(ActivityText.forAgent(a), opad)
        val paused = a.pausedReason
        if (paused != null) {
            when {
                paused.startsWith("external_unknown:") -> {
                    info.addPara(Text.get("combat.intel.pausedExternalUnknown"), Misc.getNegativeHighlightColor(), pad)
                    addGenericButton(info, width, Text.get("combat.intel.button.ackExternal"), BUTTON_ACK_EXTERNAL)
                }
                paused.startsWith(AutoTradeAgent.PAUSE_RETREAT_PREFIX) -> {
                    info.addPara(Text.get("combat.intel.pausedRetreat"), Misc.getNegativeHighlightColor(), pad)
                    addGenericButton(info, width, Text.get("combat.intel.button.resume"), BUTTON_RESUME_PAUSE)
                }
                paused == AutoTradeAgent.PAUSE_NEX_REBUILD -> {
                    info.addPara(Text.get("combat.intel.pausedRebuild"), Misc.getNegativeHighlightColor(), pad)
                }
                paused == AutoTradeAgent.PAUSE_NEX_DISBAND -> {
                    info.addPara(Text.get("combat.intel.pausedDisband"), Misc.getNegativeHighlightColor(), pad)
                }
                paused == AutoTradeAgent.PAUSE_STOP_PENDING -> {
                    info.addPara(Text.get("combat.intel.pausedStopPending"), Misc.getNegativeHighlightColor(), pad)
                }
                paused == AutoTradeAgent.PAUSE_MISSING_GRACE -> {
                    info.addPara(Text.get("combat.intel.pausedMissingGrace"), Misc.getNegativeHighlightColor(), pad)
                }
            }
        }
        if (fleet?.starSystem != null && CombatReconciler.get().defeatWarningFor(fleet.id, fleet.starSystem.id)) {
            Text.para(info, pad, "combat.warning.recentDefeat", fleet.starSystem.nameWithLowercaseTypeShort, color = Misc.getNegativeHighlightColor())
        }
        if (a.phase == AgentPhase.IDLE) {
            a.lastDiagnostics?.takeIf { it.pairsChecked > 0 }?.let { diag ->
                val topReasons = diag.rejections.entries
                    .filter { it.key in DIAGNOSTIC_REASON_KEYS && it.value > 0 }
                    .sortedByDescending { it.value }
                    .take(2)
                if (topReasons.isNotEmpty()) {
                    val reasons = topReasons.joinToString(Text.get("intel.diag.joiner")) { (key, count) ->
                        Text.format("intel.diag.item", count, Text.get("intel.diag.reason.$key"))
                    }
                    Text.para(info, pad, "intel.diag.summary", listOf(diag.pairsChecked to h, reasons to Misc.getGrayColor()))
                }
            }
        }
        val blackLots = a.leg?.lots.orEmpty().filter {
            when (a.phase) {
                AgentPhase.TO_SOURCE -> it.blackMarketBuy
                AgentPhase.TO_DEST -> it.blackMarketSale
                else -> false
            }
        }
        if (blackLots.isNotEmpty()) {
            Text.para(info, pad, "notify.blackMarket", blackLots.joinToString(", ") { Text.commodityName(it.commodityId) })
        }
        val openPrepaid = AutoTradeManager.get().lotLedger().openPrepaidCostFor(fleetId)
        if (openPrepaid > 0L) {
            Text.para(info, pad, "intel.prepaidAboard", Text.credits(openPrepaid.toFloat()))
        }
        val openLegacy = AutoTradeManager.get().lotLedger().openLegacyAccountCostFor(fleetId).toFloat() + a.unsettledCost
        if (openLegacy > 0f) Text.para(info, pad, "intel.onAccount", Text.credits(openLegacy))
        Text.para(info, pad, "intel.minProfit", Text.credits(ModSettings.current.search.minProfitPerDay))

        info.addPara(Text.get("intel.playerTrade"), opad)
        info.addPara(Text.get("intel.settlementRule"), Misc.getGrayColor(), pad)
        if (fleet != null) {
            val faction = Global.getSector().playerFaction
            val toggle = info.addAreaCheckbox(
                Text.get("intel.blackMarkets"), BUTTON_BLACK_MARKETS, faction.baseUIColor, faction.darkUIColor,
                faction.brightUIColor, width, 20f, opad,
            )
            toggle.isChecked = AutoTradeManager.get().allowsBlackMarkets(fleet)
            info.addTooltipToPrevious(object : TooltipMakerAPI.TooltipCreator {
                override fun isTooltipExpandable(tooltipParam: Any?) = false

                override fun getTooltipWidth(tooltipParam: Any?) = 350f

                override fun createTooltip(tooltip: TooltipMakerAPI, expanded: Boolean, tooltipParam: Any?) {
                    tooltip.addPara(Text.get("intel.blackMarketsTip"), 0f)
                }
            }, TooltipMakerAPI.TooltipLocation.BELOW)
        }

        heading(info, "intel.section.statistics")
        Text.para(info, opad, "intel.totalProfit", Text.credits(a.totalProfit.toFloat()))
        if (a.blackMarketSales > 0) Text.para(info, pad, "intel.blackMarketSales", Text.credits(a.blackMarketSales.toFloat()))
        TradeReport.pending(fleetId)?.let {
            val color = if (it >= 0f) Misc.getPositiveHighlightColor() else Misc.getNegativeHighlightColor()
            Text.para(info, pad, "intel.month", listOf(Text.credits(it) to color))
        }
        Text.para(info, pad, "intel.tradesCompleted", a.tradesCompleted)
        a.bestTrade?.let {
            val source = if (it.blackMarketBuy) Text.format("proc.blackMarket", it.sourceName) else it.sourceName
            val dest = if (it.blackMarketSale) Text.format("proc.blackMarket", it.destName) else it.destName
            Text.para(info, pad, "intel.bestTrade", Text.commodityName(it.commodityId), source, dest, Text.credits(it.profit))
        }
        val history = a.tradeHistory
        val avg = a.averageProfit(CampaignClock)
        avg?.let {
            val color = if (it.perDay >= 0f) h else Misc.getNegativeHighlightColor()
            Text.para(info, pad, "intel.profitPerDay", listOf(it.days to h, Text.credits(it.perDay) to color))
        }
        if (fleet != null) {
            NexBridge.estimatedMonthlyUpkeep(fleet)?.let { upkeep ->
                Text.para(info, pad, "intel.monthlyUpkeep", Text.credits(upkeep))
                if (avg != null) {
                    val estNet = avg.perDay * 30f - upkeep
                    val netColor = if (estNet >= 0f) Misc.getPositiveHighlightColor() else Misc.getNegativeHighlightColor()
                    Text.para(info, pad, "intel.monthlyNet", listOf(Text.credits(estNet) to netColor))
                }
            }
        }
        history.groupingBy { it.commodityId }.eachCount().maxByOrNull { it.value }?.let { (id, count) ->
            Text.para(info, pad, "intel.mostTraded", Text.commodityName(id), count)
        }
        if (history.isEmpty()) return

        heading(info, "intel.section.recent")
        val entries = history.takeLast(ModSettings.current.behavior.historyDisplayCount).asReversed()
        val columns = listOf(
            entries.map { Text.commodityName(it.commodityId) },
            entries.map {
                val source = if (it.blackMarketBuy) "*${it.sourceName}" else it.sourceName
                val dest = if (it.blackMarketSale) "*${it.destName}" else it.destName
                Text.format("intel.routeCell", source, dest)
            },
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
        if (entries.any { it.blackMarketBuy || it.blackMarketSale }) info.addPara(Text.get("intel.blackMarketKey"), pad)
    }

    override fun doesButtonHaveConfirmDialog(buttonId: Any?) = false

    override fun buttonPressConfirmed(buttonId: Any?, ui: IntelUIAPI) {
        if (stopReasonKey != null) return
        if (buttonId == BUTTON_ACK_EXTERNAL) {
            AutoTradeManager.get().acknowledgeExternalUnknown(fleetId)
            ui.updateUIForItem(this)
            return
        }
        if (buttonId == BUTTON_RESUME_PAUSE) {
            CombatReconciler.get().resumeFromPause(fleetId)
            ui.updateUIForItem(this)
            return
        }
        if (buttonId != BUTTON_BLACK_MARKETS) return
        val fleet = Fleets.byId(fleetId) ?: return
        val manager = AutoTradeManager.get()
        manager.setBlackMarkets(fleet, !manager.allowsBlackMarkets(fleet))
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
        private const val BUTTON_BLACK_MARKETS = "tih_auto_trade_black_markets"
        private const val BUTTON_RESUME_PAUSE = "tih_auto_trade_resume_pause"
        private const val BUTTON_ACK_EXTERNAL = "tih_auto_trade_ack_external"

        /** Room a table cell needs beside its text. */
        private const val CELL_PADDING = 16f

        /** Table headers are set in Orbitron, wider than the cells' font. */
        private const val HEADER_FONT = Fonts.ORBITRON_20AA
        private const val MIN_ROUTE_SHARE = 0.35f
        private const val MIN_COMMODITY_SHARE = 0.15f

        private val DIAGNOSTIC_REASON_KEYS = setOf(
            "below_min_profit",
            "thin_for_trip_length",
            "over_budget",
            "capital_cost",
            "no_quantity",
            "no_margin",
            "no_trade_margin",
            "thin_price_margin",
            "negative_net_profit",
        )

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
