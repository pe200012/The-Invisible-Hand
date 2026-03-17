package theinvisiblehand.dispatch

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class LootDispatchTargetSelectionFormatterTest {
    @Test
    fun `manual selection feedback includes estimated profit text`() {
        val choice = LootDispatchManager.MarketChoice(
            marketId = "jangala",
            marketName = "Jangala",
            estimatedRevenue = 15000f,
            estimatedProfit = 12345f,
            estimatedDays = 4.5f,
            score = 12345f
        )

        val feedback = LootDispatchTargetSelectionFormatter.forManualSelection(
            marketName = "Jangala",
            choice = choice
        )

        assertEquals("Target market set to Jangala.", feedback.selectionLine)
        assertEquals("12,345 credits", feedback.estimatedProfitText)
    }

    @Test
    fun `best route feedback includes estimated profit text`() {
        val choice = LootDispatchManager.MarketChoice(
            marketId = "jangala",
            marketName = "Jangala",
            estimatedRevenue = 15000f,
            estimatedProfit = 12345f,
            estimatedDays = 4.5f,
            score = 12345f
        )

        val feedback = LootDispatchTargetSelectionFormatter.forBestRouteSelection(
            marketName = "Jangala",
            choice = choice
        )

        assertEquals("Best route selected: Jangala.", feedback.selectionLine)
        assertEquals("12,345 credits", feedback.estimatedProfitText)
    }

    @Test
    fun `selected market feedback omits estimated profit when no choice is available`() {
        val feedback = LootDispatchTargetSelectionFormatter.forManualSelection(
            marketName = "Jangala",
            choice = null
        )

        assertEquals("Target market set to Jangala.", feedback.selectionLine)
        assertNull(feedback.estimatedProfitText)
    }
}
