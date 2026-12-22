package theinvisiblehand.core.transfer

import theinvisiblehand.core.dispatch.CargoKey

/** Pure route planning for multi-stop standing transfer pickups (milk runs). */
object MilkRun {
    private const val EPSILON = 1e-3f
    private const val MAX_TWO_OPT_ROUNDS = 50

    /**
     * Orders distinct [sourceIds] to minimize travel from [startId] through every stop to [endId],
     * using nearest-neighbor construction followed by 2-opt improvement.
     */
    fun orderStops(
        startId: String,
        sourceIds: List<String>,
        endId: String,
        distance: (from: String, to: String) -> Float,
    ): List<String> {
        val unique = sourceIds.distinct()
        if (unique.size <= 1) return unique
        if (unique.size == 2) {
            val a = unique[0]
            val b = unique[1]
            val ab = distance(startId, a) + distance(a, b) + distance(b, endId)
            val ba = distance(startId, b) + distance(b, a) + distance(a, endId)
            return if (ba + EPSILON < ab) listOf(b, a) else listOf(a, b)
        }

        val remaining = ArrayList(unique)
        val route = ArrayList<String>(unique.size)
        var cur = startId
        while (remaining.isNotEmpty()) {
            var bestIdx = 0
            var bestDist = distance(cur, remaining[0])
            for (i in 1 until remaining.size) {
                val d = distance(cur, remaining[i])
                if (d < bestDist) {
                    bestDist = d
                    bestIdx = i
                }
            }
            cur = remaining.removeAt(bestIdx)
            route += cur
        }

        // 2-opt with fixed startId and endId.
        var round = 0
        var improved = true
        while (improved && round < MAX_TWO_OPT_ROUNDS) {
            improved = false
            round++
            for (i in 0 until route.size - 1) {
                val before = if (i == 0) startId else route[i - 1]
                for (j in i + 1 until route.size) {
                    val after = if (j == route.lastIndex) endId else route[j + 1]
                    val curCost = distance(before, route[i]) + distance(route[j], after)
                    val newCost = distance(before, route[j]) + distance(route[i], after)
                    if (newCost + EPSILON < curCost) {
                        var l = i
                        var r = j
                        while (l < r) {
                            val tmp = route[l]
                            route[l] = route[r]
                            route[r] = tmp
                            l++
                            r--
                        }
                        improved = true
                    }
                }
            }
        }
        return route
    }

    /**
     * Picks the nearest sources to [endId] that cover [need], stopping as soon as every shortage is covered
     * so distant redundant sources are skipped.
     */
    fun selectTopUpSources(
        sourceIds: List<String>,
        endId: String,
        need: Map<CargoKey, Float>,
        stock: (sourceId: String) -> Map<CargoKey, Float>,
        distance: (from: String, to: String) -> Float,
    ): List<String> {
        val left = LinkedHashMap<CargoKey, Float>()
        for ((k, v) in need) if (v > EPSILON) left[k] = v
        if (left.isEmpty()) return emptyList()

        val chosen = ArrayList<String>()
        val byNearDest = sourceIds.distinct().sortedBy { distance(it, endId) }
        for (id in byNearDest) {
            if (left.values.all { it <= EPSILON }) break
            val s = stock(id)
            var contributes = false
            for ((k, missing) in left.toList()) {
                if (missing <= EPSILON) continue
                val avail = s[k] ?: 0f
                if (avail > EPSILON) {
                    contributes = true
                    left[k] = (missing - avail).coerceAtLeast(0f)
                }
            }
            if (contributes) chosen += id
        }
        return chosen
    }

    /** Selects the closest necessary sources for a TOP_UP run and orders them into a short milk run. */
    fun planTopUpStops(
        startId: String,
        sourceIds: List<String>,
        endId: String,
        need: Map<CargoKey, Float>,
        stock: (sourceId: String) -> Map<CargoKey, Float>,
        distance: (from: String, to: String) -> Float,
    ): List<String> {
        val picked = selectTopUpSources(sourceIds, endId, need, stock, distance)
        return orderStops(startId, picked, endId, distance)
    }
}
