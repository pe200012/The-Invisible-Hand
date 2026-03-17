package theinvisiblehand.dispatch

import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale
import kotlin.math.roundToLong

internal data class LootDispatchTargetSelectionFeedback(
    val selectionLine: String,
    val estimatedProfitText: String?
)

internal object LootDispatchTargetSelectionFormatter {
    fun forManualSelection(
        marketName: String,
        choice: LootDispatchManager.MarketChoice?
    ): LootDispatchTargetSelectionFeedback {
        return createFeedback(
            selectionLine = "Target market set to $marketName.",
            choice = choice
        )
    }

    fun forBestRouteSelection(
        marketName: String,
        choice: LootDispatchManager.MarketChoice?
    ): LootDispatchTargetSelectionFeedback {
        return createFeedback(
            selectionLine = "Best route selected: $marketName.",
            choice = choice
        )
    }

    fun estimatedProfitText(choice: LootDispatchManager.MarketChoice?): String? {
        return choice?.let { formatCredits(it.estimatedProfit) }
    }

    private fun createFeedback(
        selectionLine: String,
        choice: LootDispatchManager.MarketChoice?
    ): LootDispatchTargetSelectionFeedback {
        return LootDispatchTargetSelectionFeedback(
            selectionLine = selectionLine,
            estimatedProfitText = estimatedProfitText(choice)
        )
    }

    private fun formatCredits(amount: Float): String {
        val rounded = amount.roundToLong()
        val formatter = DecimalFormat("#,###", DecimalFormatSymbols(Locale.US))
        return "${formatter.format(rounded)} credits"
    }
}
