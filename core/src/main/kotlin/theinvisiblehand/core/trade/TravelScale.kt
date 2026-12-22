package theinvisiblehand.core.trade

/**
 * Calibrates vanilla's fixed 1500 su/day travel-time estimate (burn 7.5) to a fleet's sustained burn speed.
 */
object TravelScale {
    const val VANILLA_BASE_SU_PER_DAY = 1500f
    const val MIN_BURN = 3f
    const val MIN_SCALE = 0.4f
    const val MAX_SCALE = 3.0f

    fun sustainedBurn(minBurnLevel: Float): Float =
        if (minBurnLevel.isFinite()) minBurnLevel.coerceAtLeast(MIN_BURN) else MIN_BURN

    fun fromSpeedPerDay(speedPerDay: Float): Float {
        if (!speedPerDay.isFinite() || speedPerDay <= 0f) return 1f
        return (VANILLA_BASE_SU_PER_DAY / speedPerDay.coerceAtLeast(1f)).coerceIn(MIN_SCALE, MAX_SCALE)
    }

    fun apply(baseDays: Float, scale: Float, unreachable: Float = Float.MAX_VALUE): Float =
        if (baseDays >= unreachable) baseDays else baseDays * scale
}
