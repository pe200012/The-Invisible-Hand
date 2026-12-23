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
    fun `unpayable soft reservations by other fleets are pruned instead of deadlocking`() {
        val big = planned.copy(plannedCost = 5_000f)
        assertEquals(1_000f, Coordination.availableBudget(1_000f, 1f, true, listOf(big), "f1"))
        val payable = planned.copy(plannedCost = 800f)
        assertEquals(200f, Coordination.availableBudget(1_000f, 1f, true, listOf(payable), "f1"))
    }

    @Test
    fun `flow claims follow purchase state`() {
        val flow = Coordination.flowClaimedByOthers(listOf(planned, bought), "f1", coordinated = true)

        assertEquals(100, flow.excessUsed("a", "food"))
        assertEquals(100, flow.deficitUsed("b", "food"))
        assertEquals(0, flow.excessUsed("c", "ore"))
        assertEquals(50, flow.deficitUsed("d", "ore"))
    }

    @Test
    fun `soft budget share splits pool among contenders only when coordinated`() {
        assertEquals(4_000f, Coordination.softBudgetShare(12_000f, contenders = 3, coordinated = true))
        assertEquals(12_000f, Coordination.softBudgetShare(12_000f, contenders = 1, coordinated = true))
        assertEquals(12_000f, Coordination.softBudgetShare(12_000f, contenders = 3, coordinated = false))
    }

    @Test
    fun `budget shadow price is zero for single fleet, uncoordinated mode, or plentiful capital`() {
        // 10_000 credits + 2_500 paid = 12_500 wealth; 2_500 used is 20% utilization (below 25% threshold).
        assertEquals(0f, Coordination.budgetShadowPrice(10_000f, 1f, true, listOf(bought), "f1", fleetCount = 2, anyBudgetBlocked = false))
        // Even at high utilization, a single fleet or uncoordinated mode pays no shadow price.
        assertEquals(0f, Coordination.budgetShadowPrice(1_000f, 1f, true, listOf(bought), "f1", fleetCount = 1, anyBudgetBlocked = false))
        assertEquals(0f, Coordination.budgetShadowPrice(1_000f, 1f, false, listOf(bought), "f1", fleetCount = 3, anyBudgetBlocked = true))
    }

    @Test
    fun `budget shadow price rises with utilization and activates when another fleet is budget-blocked`() {
        // wealth = 10_000 (7_500 credits + 2_500 paid), used = 2_500 paid + 3_000 reserved = 5_500 -> 55% utilization.
        val mid = Coordination.budgetShadowPrice(7_500f, 1f, true, listOf(planned, bought), "f1", fleetCount = 3, anyBudgetBlocked = false)
        assertEquals(Coordination.MAX_SHADOW_PRICE_PER_DAY * (0.55f - 0.25f) / 0.75f, mid, 1e-5f)

        // When another fleet is waiting on budget, effective utilization is at least STARVED_MIN_UTILIZATION.
        val starved = Coordination.budgetShadowPrice(100_000f, 1f, true, emptyList(), "f1", fleetCount = 2, anyBudgetBlocked = true)
        assertEquals(
            Coordination.MAX_SHADOW_PRICE_PER_DAY * (Coordination.STARVED_MIN_UTILIZATION - 0.25f) / 0.75f,
            starved,
            1e-5f,
        )
    }
}
