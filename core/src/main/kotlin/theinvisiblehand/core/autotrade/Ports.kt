package theinvisiblehand.core.autotrade

import theinvisiblehand.core.trade.CommodityInfo
import theinvisiblehand.core.trade.CommodityQuote
import theinvisiblehand.core.trade.FleetLogistics
import theinvisiblehand.core.trade.MarketView
import theinvisiblehand.core.trade.PriceModel
import theinvisiblehand.core.trade.TravelModel
import theinvisiblehand.core.trade.UnitCosts

/** What a fleet is doing; the game layer turns it into localized status text and map arrows. */
sealed interface Activity {
    data class Staging(val marketId: String) : Activity
    data class Offloading(val marketId: String) : Activity
    data object WaitingToPlan : Activity
    data class Idle(val reason: IdleReason) : Activity
    data class Relocating(val marketId: String) : Activity
    /** [commodityIds]: the costliest lot first. */
    data class Buying(val commodityIds: List<String>, val sourceId: String) : Activity
    data class Selling(val commodityIds: List<String>, val sourceId: String, val destId: String) : Activity
}

/** The fleet an agent drives. */
interface TradeFleet {
    val id: String
    val name: String

    fun logistics(): FleetLogistics

    fun quantityOf(commodityId: String): Float

    fun addCargo(commodityId: String, quantity: Float)

    fun removeCargo(commodityId: String, quantity: Float)

    /** True when the holds contain anything the fleet would sell or store before trading. */
    fun hasCargoToOffload(): Boolean

    fun cargoFull(): Boolean

    fun isAt(marketId: String): Boolean

    fun systemId(): String?

    fun hyperspacePositionLy(): Pair<Float, Float>

    /** Orders the fleet to [marketId]. Repeated calls with the same target must not restart the order. */
    fun travelTo(marketId: String, activity: Activity)

    /** Parks the fleet, near [marketId] when given. */
    fun hold(marketId: String?, activity: Activity)

    /** Where the player wants the fleet to wait while it finds no trade; null leaves that to the agent. */
    fun idleMarketId(): String?
}

/** Outcome of attempting to execute and report a market trade batch. */
enum class TradeSubmitResult {
    COMMITTED,
    REJECTED,
    EXTERNAL_UNKNOWN,
}

/** Live market access for one fleet's faction. */
interface TradeMarkets {
    /** Markets the fleet may trade at, from a cache refreshed every few days. */
    fun snapshot(): List<MarketView>

    fun invalidateSnapshot()

    fun commodities(): Collection<CommodityInfo>

    fun unitCosts(): UnitCosts

    fun prices(): PriceModel

    fun travelFor(fleet: TradeFleet): TravelModel

    /** Live check: not hidden, has an open market, not hostile. */
    fun isAccessible(marketId: String): Boolean

    /** Refresh each venue once for all the lots in this stop. */
    fun refresh(marketId: String, commodities: List<String>, allowBlackMarkets: Boolean)

    fun liveQuote(marketId: String, commodityId: String, allowBlackMarkets: Boolean): CommodityQuote?

    fun nearestAccessible(fleet: TradeFleet): String?

    fun marketName(marketId: String): String

    /** Moves a stop's goods and reports each venue separately. False leaves all cargo where it was. */
    fun trade(fleet: TradeFleet, trades: List<CommodityTrade>): Boolean

    /**
     * Submits [trades] with monotonic [txId] for re-entrancy/idempotency protection.
     * [onCommitted] updates internal agent state and books after physical cargo movement succeeds,
     * strictly before external submarket plugins, sector listeners and UI notifications run.
     */
    fun tradeResult(
        fleet: TradeFleet,
        trades: List<CommodityTrade>,
        txId: Long = 0L,
        onCommitted: () -> Unit = {},
    ): TradeSubmitResult {
        if (!trade(fleet, trades)) return TradeSubmitResult.REJECTED
        onCommitted()
        return TradeSubmitResult.COMMITTED
    }

    /** Clears the holds and returns completed sales. Stored cargo earns nothing. */
    fun offload(fleet: TradeFleet, marketId: String, allowBlackMarkets: Boolean): List<CommodityTrade>
}

data class CommodityTrade(
    val marketId: String,
    val commodityId: String,
    val quantity: Float,
    val credits: Float,
    val sale: Boolean,
    val blackMarket: Boolean,
)

/**
 * Auto-trade's money. Each booking goes on the fleet's line of the month's income report, which the
 * game settles into the player's credits on the 1st. A purchase is booked only when its cargo sells,
 * together with the sale.
 */
interface Ledger {
    /** The player's credits once this month's booked results settle, less the debt last month left. */
    fun credits(): Float

    /** A leg's cargo sold for [revenue], bought for [cost]. */
    fun bookSale(fleetId: String, revenue: Float, cost: Float, blackMarketSales: Float)

    /** Cargo the player already owned, sold from the hold for [revenue]. */
    fun bookOffload(fleetId: String, revenue: Float, blackMarketSales: Float)

    /** A leg's cargo given up unsold, charged at its purchase [cost]: kept aboard when trading stops, or lost. */
    fun bookUnsold(fleetId: String, cost: Float)

    /** Pays [amount] into the player's credits now. */
    fun deposit(amount: Float)
}

/** Units of one commodity bought or sold. */
data class Goods(val commodityId: String, val quantity: Int, val blackMarket: Boolean = false)

/** Things worth telling the player or writing to the log. */
sealed interface AgentEvent {
    /** Everything a leg buys at its source. [firstOfRun]: the fleet's first purchase since auto-trade was started for it. */
    data class Bought(
        val marketId: String,
        val goods: List<Goods>,
        val cost: Float,
        val firstOfRun: Boolean,
    ) : AgentEvent
    /**
     * Everything a leg sells at its destination. [profit] subtracts the cost of the leg's cargo, including any
     * that did not sell, but not of goods missing from the hold, which [CargoLost] reports. [booked]: the result
     * went into the month's report; otherwise the revenue was paid at once, see [AutoTradeAgent.unsettledCost].
     */
    data class Sold(
        val marketId: String,
        val goods: List<Goods>,
        val revenue: Float,
        val profit: Float,
        val booked: Boolean,
    ) : AgentEvent
    /**
     * Goods of a leg that were no longer in the hold when the fleet came to sell. [cost]: their share of what
     * the leg cost, charged to the month's report when [booked], otherwise paid at purchase.
     */
    data class CargoLost(val goods: List<Goods>, val cost: Float, val booked: Boolean) : AgentEvent
    data class Offloaded(val marketId: String, val revenue: Float, val blackMarketGoods: List<String> = emptyList()) : AgentEvent
    /** The fleet found no trade; sent once per idle spell, see [AutoTradeAgent]. */
    data class Idle(val reason: IdleReason) : AgentEvent
    data class Relocating(val marketId: String) : AgentEvent
    data class Rerouted(val fromMarketId: String, val toMarketId: String, val reason: String) : AgentEvent
    data class Replanned(val reason: String) : AgentEvent
    data class Paused(val reason: String) : AgentEvent
}

fun interface AgentEventSink {
    fun emit(fleet: TradeFleet, event: AgentEvent)
}
