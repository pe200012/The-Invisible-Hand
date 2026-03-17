package theinvisiblehand.dispatch

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.awt.Color

class LootDispatchNotificationFormatterTest {
    @Test
    fun `launch notification highlights destination market with market color`() {
        val marketColor = Color(12, 34, 56)
        val content = LootDispatchNotificationFormatter.createLaunchContent(
            destinationMarketName = "Jangala",
            destinationMarketColor = marketColor
        )

        assertEquals("graphics/icons/loot-dispatch.png", LootDispatchNotificationFormatter.ICON_PATH)
        assertEquals("Loot dispatch launched", content.title)
        assertEquals(
            listOf(
                LootDispatchNotificationLine(
                    format = "Destination: %s",
                    highlights = listOf("Jangala"),
                    highlightColors = listOf(marketColor)
                )
            ),
            content.lines
        )
    }

    @Test
    fun `sold goods summary uses mixed when multiple different kinds were sold`() {
        assertEquals(
            "Ore",
            LootDispatchNotificationFormatter.summarizeSoldGoodsName(listOf("Ore"))
        )
        assertEquals(
            "Ore",
            LootDispatchNotificationFormatter.summarizeSoldGoodsName(listOf("Ore", "Ore"))
        )
        assertEquals(
            "mixed",
            LootDispatchNotificationFormatter.summarizeSoldGoodsName(listOf("Ore", "Heavy Mortar"))
        )
    }

    @Test
    fun `sale completion notification colors market sold goods and returned credits`() {
        val marketColor = Color(10, 20, 30)
        val soldGoodsColor = Color(40, 50, 60)
        val creditsColor = Color(70, 80, 90)

        val content = LootDispatchNotificationFormatter.createSaleCompletedContent(
            marketName = "Jangala",
            marketColor = marketColor,
            soldUnits = 87,
            soldGoodsLabel = "Ore",
            soldGoodsColor = soldGoodsColor,
            creditedAmount = "12,345 credits",
            creditedAmountColor = creditsColor
        )

        assertEquals("Loot dispatch sale completed", content.title)
        assertEquals(
            listOf(
                LootDispatchNotificationLine(
                    format = "Market: %s",
                    highlights = listOf("Jangala"),
                    highlightColors = listOf(marketColor)
                ),
                LootDispatchNotificationLine(
                    format = "Sold goods: %s %s",
                    highlights = listOf("87", "Ore"),
                    highlightColors = listOf(soldGoodsColor, soldGoodsColor)
                ),
                LootDispatchNotificationLine(
                    format = "Credits returned: %s",
                    highlights = listOf("12,345 credits"),
                    highlightColors = listOf(creditsColor)
                )
            ),
            content.lines
        )
    }
}
