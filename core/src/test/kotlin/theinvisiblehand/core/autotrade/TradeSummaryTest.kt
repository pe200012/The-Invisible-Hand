package theinvisiblehand.core.autotrade

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class TradeSummaryTest {
    private fun entry(timestamp: Long, profit: Float) = TradeHistoryEntry(timestamp, "food", "A", "B", 100, 0f, profit)

    private fun agent(id: String, phase: AgentPhase, vararg history: TradeHistoryEntry) =
        AutoTradeAgent(id, phase, startedAt = 0L).apply {
            restoreFromLegacy(null, 0f, 0.0, history.size, history.toList())
        }

    @Test
    fun `counts trades after the cut-off and sorts fleets by state`() {
        val agents = listOf(
            agent("f1", AgentPhase.EVALUATING, entry(50, 1_000f), entry(150, 2_000f), entry(160, 500f)),
            agent("f2", AgentPhase.EVALUATING, entry(170, 4_000f)),
            agent("f3", AgentPhase.IDLE, entry(20, 9_000f)),
        )

        val summary = TradeSummary.of(agents, since = 100, clock = FakeWorld())

        assertEquals(TradeSummary(3, 3, 6_500f, "f2", 4_000f, listOf("f1", "f2"), listOf("f3"), emptyList()), summary)
    }
}
