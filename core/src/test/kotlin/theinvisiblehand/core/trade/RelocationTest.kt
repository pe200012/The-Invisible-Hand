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

    @Test
    fun `nearby large markets beat a distant cluster of small stations`() {
        val list = listOf(
            m("home", "home", 0f),
            MarketView("big1", "big1", 7, "b1", 10f, 0f, false, emptyMap()),
            MarketView("big2", "big2", 6, "b2", 11f, 0f, false, emptyMap()),
            MarketView("s1", "s1", 3, "s1", 60f, 0f, false, emptyMap()),
            MarketView("s2", "s2", 3, "s2", 61f, 0f, false, emptyMap()),
            MarketView("s3", "s3", 3, "s3", 62f, 0f, false, emptyMap()),
        )
        val target = Relocation.pickTarget(list, "home", 0f, 0f, 5f, emptyList())
        assertEquals("big1", target?.id)
    }

    @Test
    fun `region with active imbalance signals beats an equally sized calm region`() {
        val imbalance = mapOf(
            "food" to CommodityQuote(10f, 8f, excess = 100, deficit = 0, shelf = 100, blackMarket = false),
            "ore" to CommodityQuote(5f, 4f, excess = 0, deficit = 100, shelf = 10, blackMarket = false),
        )
        val list = listOf(
            m("home", "home", 50f),
            MarketView("calm1", "calm1", 5, "c1", 30f, 0f, false, emptyMap()),
            MarketView("calm2", "calm2", 5, "c2", 31f, 0f, false, emptyMap()),
            MarketView("hot1", "hot1", 5, "h1", 70f, 0f, false, imbalance),
            MarketView("hot2", "hot2", 5, "h2", 71f, 0f, false, imbalance),
        )
        assertEquals("hot1", Relocation.pickTarget(list, "home", 50f, 0f, 5f, emptyList())?.id)
    }
}
