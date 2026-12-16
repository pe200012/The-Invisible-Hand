package theinvisiblehand.core.trade

/**
 * Searches over trade quantities. The game's total price is convex in the quantity bought and concave in the
 * quantity sold, so a trade's margin rises with the quantity up to a peak and falls after it.
 */
internal object QuantitySearch {

    /** Where [value] peaks in 1..[max], for a [value] that rises up to the peak and falls after it. */
    fun peak(max: Int, value: (Int) -> Float): Int {
        if (max <= 1 || value(max) >= value(max - 1)) return max
        var lo = 1
        var hi = max - 1 // value falls from hi to hi + 1
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (value(mid + 1) > value(mid)) lo = mid + 1 else hi = mid
        }
        return lo
    }

    /** The largest quantity in 0..[max] that passes [test], for a [test] that fails for every quantity above one it fails for. */
    fun largest(max: Int, test: (Int) -> Boolean): Int {
        var lo = 0
        var hi = max
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            if (test(mid)) lo = mid else hi = mid - 1
        }
        return lo
    }
}
