package theinvisiblehand.core.trade

/**
 * Searches over trade quantities. The game's total price is convex in the quantity bought and concave in the
 * quantity sold, so a trade's margin rises with the quantity up to a peak and falls after it, up to small
 * discrete ripples from floored totals.
 */
internal object QuantitySearch {

    /**
     * Where [value] peaks in 1..[max], tolerant of small discrete rounding ripples.
     * Samples across the range first, narrows with wide-step trisection, and finishes with a local scan.
     */
    fun peak(max: Int, value: (Int) -> Float): Int {
        if (max <= 1) return max
        if (max <= SCAN_LIMIT) return scanPeak(1, max, value)

        val samples = samplePoints(max)
        val vals = FloatArray(samples.size) { value(samples[it]) }
        var bestIdx = 0
        for (i in 1 until vals.size) {
            if (vals[i] > vals[bestIdx]) bestIdx = i
        }
        var leftIdx = bestIdx
        while (leftIdx > 0 && vals[leftIdx - 1] >= vals[bestIdx]) leftIdx--
        var rightIdx = bestIdx
        while (rightIdx < vals.lastIndex && vals[rightIdx + 1] >= vals[bestIdx]) rightIdx++

        var lo = if (leftIdx > 0) samples[leftIdx - 1] else samples[0]
        var hi = if (rightIdx < samples.lastIndex) samples[rightIdx + 1] else samples.last()

        while (hi - lo > SCAN_LIMIT) {
            val step = (hi - lo) / 3
            val m1 = lo + step
            val m2 = hi - step
            if (value(m1) < value(m2)) lo = m1 else hi = m2
        }
        return scanPeak(lo, hi, value)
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

    /**
     * Like [largest], tolerant of small rounding ripples where isolated small quantities fail [test]
     * while larger batches pass.
     */
    fun largestRobust(max: Int, test: (Int) -> Boolean): Int {
        if (max <= 0) return 0
        if (test(max)) return max
        var best = largest(max, test)
        if (best == 0 && max > 1) {
            for (q in samplePoints(max)) {
                if (test(q) && q > best) best = q
            }
            if (best > 0) {
                var lo = best
                var hi = max
                while (lo < hi) {
                    val mid = (lo + hi + 1) ushr 1
                    if (test(mid)) lo = mid else hi = mid - 1
                }
                best = lo
            }
        }
        val checkUp = minOf(max, best + NEIGHBOR_CHECK)
        for (q in checkUp downTo best + 1) {
            if (test(q)) return q
        }
        return best
    }

    private fun samplePoints(max: Int): IntArray {
        val points = ArrayList<Int>(SAMPLES + LOW_PROBES.size + 2)
        points += 1
        for (p in LOW_PROBES) if (p < max) points += p
        for (i in 1 until SAMPLES) {
            val q = (max.toLong() * i / SAMPLES).toInt()
            if (q in 2 until max) points += q
        }
        points += max
        return points.distinct().sorted().toIntArray()
    }

    private fun scanPeak(lo: Int, hi: Int, value: (Int) -> Float): Int {
        var bestQ = lo
        var bestV = value(lo)
        for (q in lo + 1..hi) {
            val v = value(q)
            if (v > bestV) {
                bestV = v
                bestQ = q
            }
        }
        return bestQ
    }

    private val LOW_PROBES = intArrayOf(4, 16, 64)
    private const val SAMPLES = 12
    private const val SCAN_LIMIT = 8
    private const val NEIGHBOR_CHECK = 4
}
