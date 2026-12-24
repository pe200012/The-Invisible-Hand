package theinvisiblehand.core.autotrade

import theinvisiblehand.core.trade.TradeLeg
import java.io.Serializable

// Classes in this file are written into saves; PersistenceContractTest guards them.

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

    /** Travelling to buy the lots of [AutoTradeAgent.leg]. */
    TO_SOURCE,

    /** Carrying the cargo of [AutoTradeAgent.leg] to its destination. */
    TO_DEST,
}

/**
 * Why planning failed.
 * - [BUDGET_CLAIMED]: a route exists once the shared budget frees up.
 * - [MARKET_CLAIMED]: a route exists once other fleets' stock or market claims clear.
 * - [CLAIMED_BY_OTHERS]: both budget and market claims block the routes (also kept for older saves).
 */
enum class IdleReason { NO_ROUTE, CLAIMED_BY_OTHERS, BUDGET_CLAIMED, MARKET_CLAIMED, NO_MARKETS }

/** One commodity of a leg. [buyCost] is the expected price until the purchase, and the price paid after it. */
data class PlannedLot(
    val commodityId: String,
    val quantity: Int,
    val buyCost: Float,
    val blackMarketBuy: Boolean = false,
    /** Cargo already aboard can finish its planned sale after the player turns black markets off. */
    val blackMarketSale: Boolean = false,
) : Serializable {
    override fun toString(): String = "$commodityId x$quantity"

    companion object {
        private const val serialVersionUID = 1L
    }
}

class PlannedLeg(
    val sourceId: String,
    val destId: String,
    lots: List<PlannedLot>,
    val expectedRevenue: Float,
    val expectedNetProfit: Float,
    val estimatedDays: Float,
) : Serializable {

    /** No commodity has two lots. */
    var lots: List<PlannedLot> = ArrayList(lots)
        private set

    // A leg saved before v2.1.0 carried one commodity in these; readResolve turns them into a lot.
    private var commodityId: String? = null
    private var quantity: Int = 0
    private var expectedBuyCost: Float = 0f

    /** True once [buy] has committed; keeps the highest paid normal-mode insurance exposure across reroutes. */
    var insurancePaid: Long = 0L

    /** Planned normal-mode insurance premium reserved before buying (not yet paid). */
    var estimatedInsurance: Long = 0L

    /** Highest insured cargo value baseline locked for this leg (normal mode only). */
    var insuranceValueBase: Double = 0.0

    /** True when this leg was contracted under Extended Mode without the three combat-avoidance flags. */
    var unshieldedContract: Boolean = false

    /** The sum of the lots' [PlannedLot.buyCost]. */
    val buyCost: Float get() = lots.sumOf { it.buyCost.toDouble() }.toFloat()

    /** Units of each commodity. */
    fun goods(): Map<String, Int> = lots.associate { it.commodityId to it.quantity }

    /** The commodities, the costliest lot first. */
    fun commodities(): List<String> = lots.sortedByDescending { it.buyCost }.map { it.commodityId }

    fun withLots(lots: List<PlannedLot>, expectedRevenue: Float = this.expectedRevenue) =
        PlannedLeg(sourceId, destId, lots, expectedRevenue, expectedNetProfit, estimatedDays).also {
            it.insurancePaid = insurancePaid
            it.estimatedInsurance = estimatedInsurance
            it.insuranceValueBase = insuranceValueBase
            it.unshieldedContract = unshieldedContract
        }

    /** Shrinks an in-transit lot after surviving-combat write-off so subsequent cargo never sells under unmatchedRev (M10). */
    fun shrinkLot(commodityId: String, lostQty: Int, lostCost: Float) {
        if (lostQty <= 0) return
        val updated = ArrayList<PlannedLot>(lots.size)
        for (lot in lots) {
            if (lot.commodityId != commodityId) {
                updated += lot
                continue
            }
            val newQty = (lot.quantity - lostQty).coerceAtLeast(0)
            if (newQty > 0) {
                val newCost = (lot.buyCost - lostCost.coerceAtLeast(0f)).coerceAtLeast(0f)
                updated += lot.copy(quantity = newQty, buyCost = newCost)
            }
        }
        lots = updated
    }

    override fun toString(): String = "${lots.joinToString(", ")} $sourceId->$destId"

    /** Called by XStream after reading. */
    @Suppress("SENSELESS_COMPARISON")
    private fun readResolve(): Any {
        if (lots == null) lots = arrayListOf(PlannedLot(commodityId ?: "", quantity, expectedBuyCost))
        if (insurancePaid < 0L) insurancePaid = 0L
        if (estimatedInsurance < 0L) estimatedInsurance = 0L
        if (!insuranceValueBase.isFinite() || insuranceValueBase < 0.0) insuranceValueBase = 0.0
        return this
    }

    companion object {
        private const val serialVersionUID = 1L

        fun of(leg: TradeLeg) = PlannedLeg(
            leg.sourceId, leg.destId, leg.lots.map { PlannedLot(it.commodityId, it.quantity, it.buyCost, it.blackMarketBuy, it.blackMarketSale) },
            leg.sellRevenue, leg.netProfit, leg.days,
        ).also {
            it.estimatedInsurance = leg.estimatedInsurance.coerceAtLeast(0L)
        }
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
    val blackMarketBuy: Boolean = false,
    val blackMarketSale: Boolean = false,
) : Serializable {
    companion object {
        private const val serialVersionUID = 1L
    }
}
