@file:Suppress("unused", "PackageDirectoryMismatch")

/*
 * Deserialization targets for saves made with v0.1.0 - v1.0.2. The game's XStream skips XML elements
 * whose field does not exist but fails on classes that do not exist, so every v1 class that appears in
 * a save keeps its name here.
 *
 * A skipped subtree must not contain the first occurrence of a game object: later references to it
 * would then fail. Shells whose v1 fields could hold game objects (markets in TradeRoute) therefore
 * keep all of those fields. TIHTradeCoordinator held only strings and numbers, so its shell has no
 * fields and its whole subtree (Reservation, PlanningBudgetQueue) is skipped.
 *
 * Do not rename, move or remove anything in this file.
 */
package theinvisiblehand

import com.fs.starfarer.api.EveryFrameScript
import com.fs.starfarer.api.campaign.CampaignFleetAPI
import com.fs.starfarer.api.campaign.econ.MarketAPI
import com.fs.starfarer.api.impl.campaign.intel.BaseIntelPlugin
import com.fs.starfarer.api.util.IntervalUtil
import java.io.Serializable

/** v1 coordinator in `persistentData["tih_trade_coordinator"]`. Its state is rebuilt, not migrated. */
class TIHTradeCoordinator private constructor() : Serializable {
    companion object {
        private const val serialVersionUID = 1L
    }
}

/** v1 per-fleet script. Finishes immediately; the migration reads the trade from the fleet's memory keys. */
class TradeFleetScript private constructor() : EveryFrameScript {
    private var fleet: CampaignFleetAPI? = null
    private var impactEventCounter: Long = 0L
    private var interval: IntervalUtil? = null

    /** v1 stored the `TradeState` enum here; its XML is the constant name, which reads fine as a String. */
    private var state: String? = null
    private var currentRoute: TradeRoute? = null
    private var currentPlan: TradePlan? = null
    private var planIndex: Int = 0
    private var lastSellRerouteTimestamp: Long = 0L

    override fun isDone(): Boolean = true

    override fun runWhilePaused(): Boolean = false

    override fun advance(amount: Float) = Unit
}

/** v1 intel; [tradeHistory] is carried over to the new intel. */
class AutoTradeIntel private constructor() : BaseIntelPlugin() {
    var fleet: CampaignFleetAPI? = null
        private set
    var tradeHistory: MutableList<TradeRecord>? = null
        private set

    override fun shouldRemoveIntel(): Boolean = true
}

class TradeRoute private constructor() {
    private var source: MarketAPI? = null
    private var dest: MarketAPI? = null
    private var commodityId: String? = null
    private var quantity: Int = 0
    private var expectedProfit: Float = 0f
    private var estimatedDays: Float = 0f
    private var expectedBuyCost: Float = 0f
    private var expectedSellRevenue: Float = 0f
}

class TradePlan private constructor() {
    private var legs: List<TradeRoute>? = null
    private var scorePerDay: Float = 0f
    private var debug: String? = null
}

class TradeRecord private constructor() : Serializable {
    var timestamp: Long = 0L
        private set
    var commodityId: String? = null
        private set
    var sourceMarketName: String? = null
        private set
    var destMarketName: String? = null
        private set
    var quantity: Int = 0
        private set
    var profit: Float = 0f
        private set

    companion object {
        private const val serialVersionUID = 1L
    }
}
