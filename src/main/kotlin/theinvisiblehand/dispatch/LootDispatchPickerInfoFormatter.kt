package theinvisiblehand.dispatch

import kotlin.math.roundToInt

internal data class LootDispatchPickerInfo(
    val marketName: String,
    val systemName: String,
    val travelTimeDaysText: String?,
    val predictedProfitText: String?
)

internal object LootDispatchPickerInfoFormatter {
    fun build(
        marketName: String,
        systemName: String,
        choice: LootDispatchManager.MarketChoice?
    ): LootDispatchPickerInfo {
        return LootDispatchPickerInfo(
            marketName = marketName,
            systemName = systemName,
            travelTimeDaysText = choice?.let { formatOneDecimal(it.estimatedDays) },
            predictedProfitText = null
        )
    }

    private fun formatOneDecimal(value: Float): String {
        val rounded = (value * 10f).roundToInt() / 10f
        return if (rounded == rounded.toInt().toFloat()) {
            rounded.toInt().toString()
        } else {
            rounded.toString()
        }
    }
}
