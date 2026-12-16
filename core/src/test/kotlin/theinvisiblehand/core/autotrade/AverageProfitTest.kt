package theinvisiblehand.core.autotrade

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class AverageProfitTest {
    private val world = FakeWorld().apply { advanceDays(300f) }

    private fun daysAgo(days: Float) = world.now() - (days * FakeWorld.DAY_MS).toLong()

    private fun sale(daysAgo: Float, profit: Float) = TradeHistoryEntry(daysAgo(daysAgo), "food", "A", "B", 100, 0f, profit)

    private fun agent(startedDaysAgo: Float, vararg history: TradeHistoryEntry) =
        AutoTradeAgent("f1", AgentPhase.EVALUATING, startedAt = daysAgo(startedDaysAgo)).apply {
            restoreFromLegacy(null, 0f, 0.0, history.size, history.toList())
        }

    @Test
    fun `sales older than 90 days are left out and the profit is spread over all 90`() {
        val agent = agent(200f, sale(100f, 50_000f), sale(60f, 10_000f), sale(10f, 8_000f))

        assertEquals(ProfitRate(200f, 90), agent.averageProfit(world))
    }

    @Test
    fun `a group trading for 30 days spreads its profit over those 30, not over the days since its first sale`() {
        val agent = agent(30f, sale(5f, 6_000f))

        assertEquals(ProfitRate(200f, 30), agent.averageProfit(world))
    }

    @Test
    fun `history carried over from v1 counts from its first sale`() {
        val agent = agent(1f, sale(45f, 4_500f), sale(20f, 4_500f))

        assertEquals(ProfitRate(200f, 45), agent.averageProfit(world))
    }

    @Test
    fun `no figure in the first week or before anything sold`() {
        assertNull(agent(5f, sale(1f, 9_000f)).averageProfit(world))
        assertNull(agent(40f).averageProfit(world))
    }

    @Test
    fun `trades of the last 90 days outlast the history size`() {
        val history = mutableListOf(sale(120f, 1f), sale(100f, 2f), sale(50f, 3f), sale(20f, 4f))

        AutoTradeAgent.trim(history, max = 1, clock = world)

        assertEquals(listOf(3f, 4f), history.map { it.profit })
    }
}
