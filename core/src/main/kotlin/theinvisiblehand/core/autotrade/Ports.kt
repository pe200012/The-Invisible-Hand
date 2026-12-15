package theinvisiblehand.core.autotrade

import theinvisiblehand.core.trade.CommodityInfo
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
    data class Buying(val commodityId: String, val sourceId: String) : Activity
    data class Selling(val commodityId: String, val sourceId: String, val destId: String) : Activity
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

    fun excess(marketId: String, commodityId: String): Int

    fun deficit(marketId: String, commodityId: String): Int

    /** Live: the market has the commodity and may trade it legally. */
    fun hasSupply(marketId: String, commodityId: String): Boolean

    /** Live: the market uses the commodity and may trade it legally. */
    fun hasDemand(marketId: String, commodityId: String): Boolean

    fun nearestAccessible(fleet: TradeFleet): String?

    fun marketName(marketId: String): String

    fun applyBuyImpact(marketId: String, commodityId: String, quantity: Float)

    fun applySellImpact(marketId: String, commodityId: String, quantity: Float)

    /** Sells or stores everything [TradeFleet.hasCargoToOffload] counts; returns credits earned. */
    fun offload(fleet: TradeFleet, marketId: String): Float

    /** Tops up supplies and fuel at [marketId] when [lifetimeProfit] covers the configured buffer. */
    fun resupply(fleet: TradeFleet, marketId: String, lifetimeProfit: Double)
}

/** The player's credits. */
interface Treasury {
    fun credits(): Float

    /** Returns false, and changes nothing, when the player cannot pay [amount]. */
    fun withdraw(amount: Float): Boolean

    fun deposit(amount: Float)
}

/** Things worth telling the player or writing to the log. */
sealed interface AgentEvent {
    /** [firstOfRun]: the fleet's first purchase since auto-trade was started for it. */
    data class Bought(
        val marketId: String,
        val commodityId: String,
        val quantity: Int,
        val cost: Float,
        val firstOfRun: Boolean,
    ) : AgentEvent
    data class Sold(
        val marketId: String,
        val commodityId: String,
        val quantity: Int,
        val revenue: Float,
        val profit: Float,
    ) : AgentEvent
    data class Offloaded(val marketId: String, val revenue: Float) : AgentEvent
    data class Idle(val reason: IdleReason, val minProfitPerDay: Float, val credits: Float, val budget: Float) : AgentEvent
    data class Relocating(val marketId: String) : AgentEvent
    data class Rerouted(val commodityId: String, val fromMarketId: String, val toMarketId: String, val reason: String) : AgentEvent
    data class Replanned(val reason: String) : AgentEvent
}

fun interface AgentEventSink {
    fun emit(fleet: TradeFleet, event: AgentEvent)
}
