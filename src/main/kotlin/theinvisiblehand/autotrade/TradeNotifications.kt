package theinvisiblehand.autotrade

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.impl.campaign.intel.MessageIntel
import com.fs.starfarer.api.util.Misc
import theinvisiblehand.config.ModSettings
import theinvisiblehand.core.autotrade.AgentEvent
import theinvisiblehand.core.autotrade.AgentEventSink
import theinvisiblehand.core.autotrade.Goods
import theinvisiblehand.core.autotrade.TradeFleet
import theinvisiblehand.core.autotrade.TradeSummary
import theinvisiblehand.game.Fleets
import theinvisiblehand.game.Markets
import theinvisiblehand.game.StarsectorTradeFleet
import theinvisiblehand.text.Text
import java.awt.Color
import kotlin.math.abs

/** Logs every agent event and shows the categories the player has not muted. */
class TradeNotifications(private val intelFor: (String) -> AutoTradeIntel?) : AgentEventSink {
    private val log = Global.getLogger(TradeNotifications::class.java)

    override fun emit(fleet: TradeFleet, event: AgentEvent) {
        log.info("${fleet.name} [${fleet.id}]: $event")
        if (event is AgentEvent.CargoLost) log.warn("${fleet.name}: goods missing from the hold; ${(fleet as? StarsectorTradeFleet)?.holdReport()}")
        val enabled = ModSettings.current.notifications
        val message = when (event) {
            is AgentEvent.Bought -> if (enabled.buy || (event.firstOfRun && enabled.firstPurchase)) bought(fleet, event) else null
            is AgentEvent.Sold -> if (enabled.sell) sold(fleet, event) else null
            is AgentEvent.CargoLost -> if (enabled.sell) lost(fleet, event) else null
            is AgentEvent.Offloaded -> if (enabled.offload) offloaded(fleet, event) else null
            is AgentEvent.Idle -> if (enabled.idle) idle(fleet, event) else null
            is AgentEvent.Relocating -> if (enabled.relocation) relocating(fleet, event) else null
            is AgentEvent.Rerouted, is AgentEvent.Replanned, is AgentEvent.Paused -> null
        } ?: return
        message.icon = ICON
        message.sound = SOUND
        Text.notify(message, intelFor(fleet.id))
    }

    private fun bought(fleet: TradeFleet, e: AgentEvent.Bought) = titled(fleet).apply {
        if (e.firstOfRun) Text.line(this, "notify.firstPurchase", emptyList())
        marketLine(e.marketId)
        goodsLine("notify.bought", "notify.boughtMixed", e.goods, e.cost)
    }

    private fun sold(fleet: TradeFleet, e: AgentEvent.Sold) = titled(fleet).apply {
        marketLine(e.marketId)
        goodsLine("notify.sold", "notify.soldMixed", e.goods, e.revenue)
        if (e.prepaid) {
            if (e.refunded > 0f) {
                Text.line(this, "notify.refundedPrincipal", listOf(Text.credits(e.refunded) to hl()))
            }
            val profit = Math.round(e.profit)
            if (profit > 0) {
                Text.line(this, "notify.profitBooked", listOf(Text.credits(profit.toFloat()) to profitColor(profit.toFloat())))
            } else if (e.absorbedLoss > 0f) {
                Text.line(this, "notify.lossAbsorbed", listOf(Text.credits(e.absorbedLoss) to Misc.getNegativeHighlightColor()))
            }
            return@apply
        }
        val profit = Math.round(e.profit)
        val key = when {
            e.booked && profit >= 0 -> "notify.profitBooked"
            e.booked -> "notify.lossBooked"
            profit >= 0 -> "notify.profitPaid"
            else -> "notify.lossPaid"
        }
        Text.line(this, key, listOf(Text.credits(abs(profit).toFloat()) to profitColor(profit.toFloat())))
    }

    private fun lost(fleet: TradeFleet, e: AgentEvent.CargoLost) = titled(fleet).apply {
        goodsLine("notify.lost", "notify.lostMixed", e.goods, e.cost)
        when {
            e.prepaid -> Text.line(this, "notify.lossAlreadyPrepaid", emptyList())
            e.booked -> Text.line(this, "notify.takenFromIncome", emptyList())
        }
    }

    private fun offloaded(fleet: TradeFleet, e: AgentEvent.Offloaded) = titled(fleet).apply {
        marketLine(e.marketId)
        Text.line(this, "notify.offloaded", listOf(Text.credits(e.revenue) to hl()))
        blackMarketLine(e.blackMarketGoods)
        Text.line(this, "notify.addedToIncome", emptyList())
    }

    private fun idle(fleet: TradeFleet, e: AgentEvent.Idle) = titled(fleet).apply {
        Text.line(this, "notify.idle.${e.reason.name}", emptyList())
    }

    private fun relocating(fleet: TradeFleet, e: AgentEvent.Relocating) = titled(fleet).apply {
        Text.line(this, "notify.relocating", listOf(marketName(e.marketId) to marketColor(e.marketId)))
    }

    /** The periodic report covering every auto-trading fleet. */
    fun summary(summary: TradeSummary, periodDays: Float) {
        val message = MessageIntel(Text.format("notify.summary.title", Text.days(periodDays)), Misc.getBasePlayerColor())
        when {
            summary.trades > 0 -> Text.line(
                message, "notify.summary.trades",
                listOf(summary.trades to hl(), Text.credits(summary.profit) to profitColor(summary.profit)),
            )
            summary.underwayFleetIds.isNotEmpty() ->
                Text.line(message, "notify.summary.noSalesUnderway", listOf(summary.underwayFleetIds.size to hl()))
            else -> Text.line(message, "notify.summary.noSales", emptyList())
        }
        if (summary.blackMarketSales > 0f) {
            Text.line(message, "intel.blackMarketSales", listOf(Text.credits(summary.blackMarketSales) to hl()))
        }
        val best = summary.bestFleetId
        if (best != null && summary.fleets > 1) {
            Text.line(message, "notify.summary.best", listOf(fleetName(best) to hl(), Text.credits(summary.bestFleetProfit) to profitColor(summary.bestFleetProfit)))
        }
        problemLine(message, "notify.summary.idle", summary.idleFleetIds)
        problemLine(message, "notify.summary.overdue", summary.overdueFleetIds)
        message.icon = ICON
        message.sound = SOUND
        Text.notify(message, null)
    }

    /** Names the fleets that need the player's attention, if any. */
    private fun problemLine(message: MessageIntel, key: String, fleetIds: List<String>) {
        if (fleetIds.isEmpty()) return
        val names = fleetIds.take(MAX_LISTED_NAMES).joinToString(", ") { fleetName(it) }
        Text.line(message, key, listOf(fleetIds.size to Misc.getNegativeHighlightColor(), names to hl()))
    }

    private fun fleetName(fleetId: String) = Fleets.byId(fleetId)?.name ?: fleetId

    private fun titled(fleet: TradeFleet) = MessageIntel(fleet.name, Misc.getBasePlayerColor())

    /** Quantity and name of a single commodity, or for several how many commodities and units in all, then the price. */
    private fun MessageIntel.goodsLine(singleKey: String, mixedKey: String, goods: List<Goods>, price: Float) {
        val single = goods.singleOrNull()
        if (single != null) {
            val name = Text.commodityName(single.commodityId)
            val label = if (single.blackMarket) Text.format("proc.blackMarket", name) else name
            Text.line(
                this, singleKey,
                listOf(units(single.quantity) to hl(), label to hl(), Text.credits(price) to hl()),
            )
        } else {
            Text.line(this, mixedKey, listOf(goods.size to hl(), units(goods.sumOf { it.quantity }) to hl(), Text.credits(price) to hl()))
            blackMarketLine(goods.filter { it.blackMarket }.map { it.commodityId })
        }
    }

    private fun MessageIntel.blackMarketLine(ids: List<String>) {
        if (ids.isNotEmpty()) Text.line(this, "notify.blackMarket", listOf(ids.joinToString(", ", transform = Text::commodityName) to hl()))
    }

    private fun MessageIntel.marketLine(marketId: String) =
        Text.line(this, "notify.market", listOf(marketName(marketId) to marketColor(marketId)))

    private fun marketName(id: String) = Markets.byId(id)?.name ?: id

    private fun marketColor(id: String): Color = Markets.byId(id)?.textColorForFactionOrPlanet ?: hl()

    private fun units(quantity: Int) = Misc.getWithDGS(quantity.toFloat())

    private fun hl() = Misc.getHighlightColor()

    private fun profitColor(profit: Float) =
        if (profit >= 0f) Misc.getPositiveHighlightColor() else Misc.getNegativeHighlightColor()

    companion object {
        const val ICON = "graphics/icons/trade.png"
        private const val SOUND = "ui_intel_log_update"
        private const val MAX_LISTED_NAMES = 3
    }
}
