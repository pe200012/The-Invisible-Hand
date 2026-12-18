package theinvisiblehand.core.autotrade

import theinvisiblehand.core.time.GameClock

/** What all auto-trading fleets did since a point in time, and what they are doing now, for the periodic report. */
data class TradeSummary(
    val fleets: Int,
    val trades: Int,
    val profit: Float,
    val bestFleetId: String?,
    val bestFleetProfit: Float,
    /** Working normally: travelling, buying, selling or getting ready. */
    val underwayFleetIds: List<String>,
    /** Found no route and are waiting. */
    val idleFleetIds: List<String>,
    /** Took far longer than planned on the current leg; probably stuck. */
    val overdueFleetIds: List<String>,
    val blackMarketSales: Float = 0f,
) {
    companion object {
        /** Counts trades completed after [since]; fleet states are as of now. */
        fun of(agents: Collection<AutoTradeAgent>, since: Long, clock: GameClock): TradeSummary {
            var trades = 0
            var profit = 0f
            var blackMarketSales = 0f
            var bestFleet: String? = null
            var bestProfit = 0f
            val underway = ArrayList<String>()
            val idle = ArrayList<String>()
            val overdue = ArrayList<String>()
            for (agent in agents) {
                when {
                    agent.phase == AgentPhase.IDLE -> idle += agent.fleetId
                    agent.isOverdue(clock) -> overdue += agent.fleetId
                    else -> underway += agent.fleetId
                }
                val recent = agent.tradeHistory.filter { it.timestamp > since }
                if (recent.isEmpty()) continue
                val fleetProfit = recent.sumOf { it.profit.toDouble() }.toFloat()
                trades += recent.size
                profit += fleetProfit
                for (entry in recent) if (entry.blackMarketSale) blackMarketSales += entry.revenue
                if (bestFleet == null || fleetProfit > bestProfit) {
                    bestFleet = agent.fleetId
                    bestProfit = fleetProfit
                }
            }
            return TradeSummary(agents.size, trades, profit, bestFleet, bestProfit, underway, idle, overdue, blackMarketSales)
        }
    }
}
