package theinvisiblehand.dispatch

import java.awt.Color
import java.util.LinkedHashSet

internal data class LootDispatchNotificationLine(
    val format: String,
    val highlights: List<String> = emptyList(),
    val highlightColors: List<Color> = emptyList()
)

internal data class LootDispatchNotificationContent(
    val title: String,
    val lines: List<LootDispatchNotificationLine>
)

internal object LootDispatchNotificationFormatter {
    const val ICON_PATH = "graphics/icons/loot-dispatch.png"

    fun summarizeSoldGoodsName(soldGoodsNames: Collection<String>): String {
        val distinctNames = LinkedHashSet<String>()
        for (name in soldGoodsNames) {
            val trimmed = name.trim()
            if (trimmed.isNotEmpty()) {
                distinctNames += trimmed
            }
        }

        return if (distinctNames.size == 1) {
            distinctNames.first()
        } else {
            "mixed"
        }
    }

    fun createLaunchContent(
        destinationMarketName: String,
        destinationMarketColor: Color
    ): LootDispatchNotificationContent {
        return LootDispatchNotificationContent(
            title = "Loot dispatch launched",
            lines = listOf(
                LootDispatchNotificationLine(
                    format = "Destination: %s",
                    highlights = listOf(destinationMarketName),
                    highlightColors = listOf(destinationMarketColor)
                )
            )
        )
    }

    fun createSaleCompletedContent(
        marketName: String,
        marketColor: Color,
        soldUnits: Int,
        soldGoodsLabel: String,
        soldGoodsColor: Color,
        creditedAmount: String,
        creditedAmountColor: Color
    ): LootDispatchNotificationContent {
        return LootDispatchNotificationContent(
            title = "Loot dispatch sale completed",
            lines = listOf(
                LootDispatchNotificationLine(
                    format = "Market: %s",
                    highlights = listOf(marketName),
                    highlightColors = listOf(marketColor)
                ),
                LootDispatchNotificationLine(
                    format = "Sold goods: %s %s",
                    highlights = listOf(soldUnits.toString(), soldGoodsLabel),
                    highlightColors = listOf(soldGoodsColor, soldGoodsColor)
                ),
                LootDispatchNotificationLine(
                    format = "Credits returned: %s",
                    highlights = listOf(creditedAmount),
                    highlightColors = listOf(creditedAmountColor)
                )
            )
        )
    }
}
