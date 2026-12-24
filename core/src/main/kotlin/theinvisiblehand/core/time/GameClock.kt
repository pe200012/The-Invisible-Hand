package theinvisiblehand.core.time

/**
 * Campaign time. Timestamps are the game's own `long` values, which are far too large to keep
 * as float days without losing precision, so durations are always measured by the clock.
 */
interface GameClock {
    fun now(): Long

    fun daysSince(timestamp: Long): Float
}

/** Marker for "never happened" in persisted timestamp fields. */
const val NEVER: Long = Long.MIN_VALUE

/** Campaign dates can precede the epoch. Zero also denotes an absent field in older saves. */
fun isRecordedTime(timestamp: Long): Boolean = timestamp != NEVER && timestamp != 0L

fun GameClock.daysSinceOrInfinity(timestamp: Long): Float =
    if (timestamp == NEVER) Float.POSITIVE_INFINITY else daysSince(timestamp)
