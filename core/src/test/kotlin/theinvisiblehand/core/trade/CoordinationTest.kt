package theinvisiblehand.core.trade

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class CoordinationTest {
    private val planned = Commitment("f2", "a", "b", mapOf("food" to 100), plannedCost = 3_000f, paidCost = 0f)
    private val bought = Commitment("f3", "c", "d", mapOf("ore" to 50), plannedCost = 2_000f, paidCost = 2_500f)

    @Test
    fun `budget counts cargo in transit as wealth and subtracts other fleets' claims`() {
        // wealth 10_000 + 2_500, half allowed = 6_250; minus 2_500 paid and 3_000 reserved
        assertEquals(750f, Coordination.availableBudget(10_000f, 0.5f, true, listOf(planned, bought), "f1"))
    }

    @Test
    fun `a fleet's own reservation does not reduce its budget`() {
        assertEquals(3_750f, Coordination.availableBudget(10_000f, 0.5f, true, listOf(planned, bought), "f2"))
    }

    @Test
    fun `without coordination the budget is a fraction of current credits`() {
        assertEquals(5_000f, Coordination.availableBudget(10_000f, 0.5f, false, listOf(planned, bought), "f1"))
    }

    @Test
    fun `budget is zero when other fleets reserved more than the player has`() {
        val big = planned.copy(plannedCost = 5_000f)
        assertEquals(0f, Coordination.availableBudget(1_000f, 1f, true, listOf(big), "f1"))
    }

    @Test
    fun `flow claims follow purchase state`() {
        val flow = Coordination.flowClaimedByOthers(listOf(planned, bought), "f1", coordinated = true)

        assertEquals(100, flow.excessUsed("a", "food"))
        assertEquals(100, flow.deficitUsed("b", "food"))
        assertEquals(0, flow.excessUsed("c", "ore"))
        assertEquals(50, flow.deficitUsed("d", "ore"))
    }
}
