package theinvisiblehand.core.autotrade

/** What all auto-trading fleets did since a point in time, for the periodic report. */
data class TradeSummary(
    val fleets: Int,
    val trades: Int,
    val profit: Float,
    val bestFleetId: String?,
    val bestFleetProfit: Float,
    val idleFleetIds: List<String>,
) {
    companion object {
        /** Counts trades completed after [since]; fleets idle right now are listed regardless of the period. */
        fun of(agents: Collection<AutoTradeAgent>, since: Long): TradeSummary {
            var trades = 0
            var profit = 0f
            var bestFleet: String? = null
            var bestProfit = 0f
            for (agent in agents) {
                val recent = agent.tradeHistory.filter { it.timestamp > since }
                if (recent.isEmpty()) continue
                val fleetProfit = recent.sumOf { it.profit.toDouble() }.toFloat()
                trades += recent.size
                profit += fleetProfit
                if (bestFleet == null || fleetProfit > bestProfit) {
                    bestFleet = agent.fleetId
                    bestProfit = fleetProfit
                }
            }
            val idle = agents.filter { it.phase == AgentPhase.IDLE }.map { it.fleetId }
            return TradeSummary(agents.size, trades, profit, bestFleet, bestProfit, idle)
        }
    }
}
