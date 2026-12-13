package theinvisiblehand.core.dispatch

import theinvisiblehand.core.time.NEVER
import java.io.Serializable

/** What the fleet does at its destination. */
enum class DispatchMode {
    /** Sell the cargo at the market. */
    SELL,

    /** Put the cargo into the player's storage at the market. */
    STORE,
}

enum class DispatchStage {
    /** Requested; the fleet appears shortly after [DispatchRecord.requestedAt]. */
    PENDING_SPAWN,

    /** Flying to the player. */
    INTERCEPTING,

    /** Next to the player, waiting for the dialog. */
    AWAITING_ORDERS,

    /** Carrying the manifest to [DispatchRecord.targetMarketId], to sell or store it per [DispatchRecord.mode]. */
    TRAVELING,

    /** Bringing unsold cargo back to the player. */
    RETURNING,

    /** Leaving; despawns once out of the player's sight. */
    STANDING_DOWN,
}

/**
 * One loot dispatch. Persisted; the rules at the top of AgentState.kt apply.
 */
class DispatchRecord(
    val id: String,
    val requestedAt: Long,
) : Serializable {
    var stage: DispatchStage = DispatchStage.PENDING_SPAWN
    var mode: DispatchMode = DispatchMode.SELL
    var fleetId: String? = null
    var targetMarketId: String? = null
    var manifest: MutableList<ManifestLine> = ArrayList()
    var lastPromptAt: Long = NEVER
    var revenue: Float = 0f
    var unitsSold: Int = 0
    var soldGoodsName: String? = null
    var soldMixedGoods: Boolean = false

    fun manifestUnits(): Int = manifest.sumOf { it.quantity.toDouble() }.toInt()

    /** Adds one sale; the goods name becomes "mixed" once two different names were sold. */
    fun recordSale(revenue: Float, units: Int, goodsName: String?) {
        this.revenue += revenue
        unitsSold += units
        when {
            goodsName == null -> soldMixedGoods = true
            soldGoodsName == null && !soldMixedGoods -> soldGoodsName = goodsName
            soldGoodsName != goodsName -> soldMixedGoods = true
        }
    }

    fun soldGoodsLabel(): String? = if (soldMixedGoods) null else soldGoodsName

    @Suppress("SENSELESS_COMPARISON")
    private fun readResolve(): Any {
        if (stage == null) stage = DispatchStage.STANDING_DOWN
        if (mode == null) mode = DispatchMode.SELL
        if (manifest == null) manifest = ArrayList()
        return this
    }

    companion object {
        private const val serialVersionUID = 1L
    }
}

/** An estimate of selling a selection at one market, shown in the dialog. */
data class MarketChoice(
    val marketId: String,
    val estimatedRevenue: Float,
    val travelCost: Float,
    val days: Float,
) {
    val estimatedProfit: Float get() = estimatedRevenue - travelCost
}

object DispatchEstimates {
    /** What the player pays for a trip: the supplies and fuel the dispatch fleet burns getting there. */
    fun tripCost(days: Float, ly: Float, suppliesPerDay: Float, fuelPerLy: Float, supplyUnitCost: Float, fuelUnitCost: Float): Float =
        suppliesPerDay * maxOf(days, 1f) * supplyUnitCost + fuelPerLy * ly * fuelUnitCost

    /** Ranks markets by revenue minus the trip cost. */
    fun rank(
        marketIds: Collection<String>,
        revenueAt: (String) -> Float,
        daysTo: (String) -> Float,
        lyTo: (String) -> Float,
        suppliesPerDay: Float,
        fuelPerLy: Float,
        supplyUnitCost: Float,
        fuelUnitCost: Float,
    ): List<MarketChoice> = marketIds.map { id ->
        val days = maxOf(daysTo(id), 1f)
        MarketChoice(id, revenueAt(id), tripCost(days, lyTo(id), suppliesPerDay, fuelPerLy, supplyUnitCost, fuelUnitCost), days)
    }.sortedByDescending { it.estimatedProfit }
}
