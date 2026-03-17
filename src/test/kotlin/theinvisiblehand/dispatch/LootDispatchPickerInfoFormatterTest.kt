package theinvisiblehand.dispatch

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class LootDispatchPickerInfoFormatterTest {
    @Test
    fun `picker info omits predicted profit but keeps travel time`() {
        val choice = LootDispatchManager.MarketChoice(
            marketId = "jangala",
            marketName = "Jangala",
            estimatedRevenue = 12345f,
            estimatedProfit = 10000f,
            estimatedDays = 4.5f,
            score = 10000f
        )

        val info = LootDispatchPickerInfoFormatter.build(
            marketName = "Jangala",
            systemName = "Corvus system",
            choice = choice
        )

        assertEquals("Jangala", info.marketName)
        assertEquals("Corvus system", info.systemName)
        assertEquals("4.5", info.travelTimeDaysText)
        assertNull(info.predictedProfitText)
    }

    @Test
    fun `picker info has no extra details when no choice is available`() {
        val info = LootDispatchPickerInfoFormatter.build(
            marketName = "Jangala",
            systemName = "Corvus system",
            choice = null
        )

        assertNull(info.travelTimeDaysText)
        assertNull(info.predictedProfitText)
    }
}
