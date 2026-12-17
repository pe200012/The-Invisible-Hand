package theinvisiblehand.core.trade

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class RelocationTest {
    private fun m(id: String, system: String, x: Float) = MarketView(id, id, 5, system, x, 0f, false, emptyMap())

    private val markets = listOf(
        m("home", "home", 50f),
        m("core1", "c1", 0f), m("core2", "c2", 1f), m("core3", "c3", 2f),
        m("pair1", "p", 30f), m("pair2", "p2", 31f),
    )

    @Test
    fun `picks the densest cluster outside the current system`() {
        assertEquals("core3", Relocation.pickTarget(markets, "home", 50f, 0f, 5f, emptyList())?.id)
    }

    @Test
    fun `skips recent targets`() {
        val target = Relocation.pickTarget(markets, "home", 50f, 0f, 5f, listOf("core1", "core2", "core3"))
        assertEquals("pair2", target?.id)
    }

    @Test
    fun `prefers markets that fewer other fleets work`() {
        // Three markets shared by two fleets lose to two markets nobody trades at; pair2 is the nearer of those.
        val others = listOf(setOf("core1", "core2"), setOf("core3"))
        assertEquals("pair2", Relocation.pickTarget(markets, "home", 50f, 0f, 5f, emptyList(), others)?.id)
    }

    @Test
    fun `isolated markets are never chosen`() {
        assertNull(Relocation.pickTarget(listOf(m("x", "x", 0f), m("y", "y", 100f)), null, 0f, 0f, 5f, emptyList()))
    }
}
