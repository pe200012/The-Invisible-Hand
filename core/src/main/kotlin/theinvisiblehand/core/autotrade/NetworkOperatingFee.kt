package theinvisiblehand.core.autotrade

import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToLong

/**
 * Pure calculator for the Extended Mode standalone-threshold network operating fee (C6 / M3).
 *
 * Only `PREPAID_MONTHLY` realized profit, confirmed losses and direct self-run fees enter [PeriodSummary]:
 * `P = ΣG - ΣL_confirmed - ΣdirectFees`.
 * `OUTPOSTS`, legacy lots (`LEGACY_*`), procurement, transfers, loot dispatches, unsold stock,
 * player handovers and the fee itself are strictly excluded.
 */
object NetworkOperatingFee {
    /** Unique leaf node ID under `MonthlyReport.FLEET`. */
    const val NODE_ID = "tih_network_operating_fee"

    /** Current-month realized inputs aggregated across all self-run `PREPAID_MONTHLY` lines. */
    data class PeriodSummary(
        val grossProfit: Long,
        val confirmedLoss: Long,
        val directFees: Long,
    ) {
        /** Realized net profit base `P = ΣG - ΣL_confirmed - ΣdirectFees`. */
        val profitBase: Long get() = grossProfit - confirmedLoss - directFees
    }

    /** Derived monthly fee snapshot stored on the single `FLEET` leaf node and written by absolute overwrite. */
    data class Calculation(
        val openingLoss: Long,
        val profitBase: Long,
        val taxableProfit: Long,
        val fee: Long,
        val closingLoss: Long,
        val shadowOnly: Boolean,
    )

    /**
     * Evaluates the monthly operating fee curve:
     * - `X = max(0, P - openingLoss)`
     * - If `X > T` and parameters are valid and not [shadowOnly]: `fee = round(X * (1 - (T / X)^(1 / e)))`
     * - Clamped to `[0, max(0, grossProfit)]` (cannot exceed unpaid self-run gross profit this month).
     * - `closingLoss = max(0, -P)` carries over solely to the immediately following month.
     */
    fun compute(
        openingLoss: Long,
        summary: PeriodSummary,
        threshold: Double,
        exponent: Double,
        shadowOnly: Boolean = false,
    ): Calculation {
        val open = max(0L, openingLoss)
        val p = summary.profitBase
        val x = max(0L, p - open)
        // Migration shadow months neither charge fees nor accumulate loss carry-over (Q02 locked).
        val closing = if (shadowOnly) 0L else max(0L, -p)
        val validParams = threshold.isFinite() && threshold > 0.0 && exponent.isFinite() && exponent > 0.0
        val cap = max(0L, summary.grossProfit)
        val fee = if (shadowOnly || !validParams || x.toDouble() <= threshold) {
            0L
        } else {
            val xd = x.toDouble()
            val raw = xd * (1.0 - (threshold / xd).pow(1.0 / exponent))
            if (raw.isFinite()) raw.roundToLong().coerceIn(0L, cap) else 0L
        }
        return Calculation(
            openingLoss = open,
            profitBase = p,
            taxableProfit = x,
            fee = fee,
            closingLoss = closing,
            shadowOnly = shadowOnly,
        )
    }

    /** Formats a campaign cycle and month (1..12) into a stable period identifier. */
    fun formatPeriodId(cycle: Int, month: Int): String = "$cycle-$month"

    /** Parses a period identifier written by [formatPeriodId], or null when invalid. */
    fun parsePeriodId(periodId: String?): Pair<Int, Int>? {
        if (periodId.isNullOrBlank()) return null
        val parts = periodId.split('-')
        if (parts.size != 2) return null
        val cycle = parts[0].toIntOrNull() ?: return null
        val month = parts[1].toIntOrNull() ?: return null
        if (month !in 1..12) return null
        return cycle to month
    }

    /** Returns the immediately following full month after [periodId]. */
    fun nextFullPeriod(periodId: String): String {
        val (cycle, month) = parsePeriodId(periodId) ?: return periodId
        return if (month >= 12) formatPeriodId(cycle + 1, 1) else formatPeriodId(cycle, month + 1)
    }

    /**
     * Returns true when fees are active for [currentPeriodId] given the anchored [startPeriodId].
     * When [startPeriodId] is null or unparseable, stays in shadow mode rather than back-charging.
     */
    fun isActiveForPeriod(currentPeriodId: String, startPeriodId: String?): Boolean {
        val cur = parsePeriodId(currentPeriodId) ?: return false
        val start = parsePeriodId(startPeriodId) ?: return false
        return cur.first > start.first || (cur.first == start.first && cur.second >= start.second)
    }
}
