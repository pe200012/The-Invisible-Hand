package theinvisiblehand.core.autotrade

import theinvisiblehand.core.trade.TradeLeg
import java.io.Serializable

/*
 * Classes in this file are written into save files by XStream.
 *  - Never rename or move them; a missing class makes old saves fail to load.
 *  - Removing a field is safe (the game ignores unknown elements). Adding one is safe only if
 *    readResolve() gives it a value, because XStream bypasses constructors and initializers.
 *  - Store IDs and numbers only, never game objects.
 */

enum class AgentPhase {
    /** Travelling to the market the player chose before trading starts. */
    STAGING,

    /** Selling or storing cargo that is not part of a trade. */
    OFFLOADING,

    /** Waiting for a planning slot. */
    EVALUATING,

    /** Planning found nothing; retries, and relocates after a while. */
    IDLE,

    /** Moving to a busier region after idling too long. */
    RELOCATING,

    /** Travelling to buy [AutoTradeAgent.leg]. */
    TO_SOURCE,

    /** Carrying the cargo of [AutoTradeAgent.leg] to its destination. */
    TO_DEST,
}

/** Why planning failed. [CLAIMED_BY_OTHERS]: a route exists, but other fleets hold the budget or market flow it needs. */
enum class IdleReason { NO_ROUTE, CLAIMED_BY_OTHERS, NO_MARKETS }

class PlannedLeg(
    val sourceId: String,
    val destId: String,
    val commodityId: String,
    val quantity: Int,
    val expectedBuyCost: Float,
    val expectedRevenue: Float,
    val expectedNetProfit: Float,
    val estimatedDays: Float,
) : Serializable {

    fun withDestination(destId: String, expectedRevenue: Float, expectedNetProfit: Float, estimatedDays: Float) =
        PlannedLeg(sourceId, destId, commodityId, quantity, expectedBuyCost, expectedRevenue, expectedNetProfit, estimatedDays)

    override fun toString(): String = "$commodityId x$quantity $sourceId->$destId"

    companion object {
        private const val serialVersionUID = 1L

        fun of(leg: TradeLeg) = PlannedLeg(
            leg.sourceId, leg.destId, leg.commodityId, leg.quantity,
            leg.buyCost, leg.sellRevenue, leg.netProfit, leg.days,
        )
    }
}

/** A purchase or sale whose effect on prices the game may not show yet; see [AutoTradeAgent.RECENT_TRADE_DAYS]. */
class RecentTrade(
    val marketId: String,
    val commodityId: String,
    val quantity: Int,
    val sale: Boolean,
    val timestamp: Long,
) : Serializable {
    companion object {
        private const val serialVersionUID = 1L
    }
}

class TradeHistoryEntry(
    val timestamp: Long,
    val commodityId: String,
    val sourceName: String,
    val destName: String,
    val quantity: Int,
    val revenue: Float,
    val profit: Float,
) : Serializable {
    companion object {
        private const val serialVersionUID = 1L
    }
}
