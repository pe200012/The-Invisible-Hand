package theinvisiblehand.core.trade

/**
 * Chooses where an idle fleet should move to find trade: each region within [radiusLy] of a candidate is
 * scored by its market sizes and active imbalance signals, divided by competing fleets and a gentle
 * distance penalty. Outside the fleet's current system and not among [recentTargets]. Ties go to the
 * market closer to the fleet. Returns null when no market has a neighbour.
 */
object Relocation {
    const val IMBALANCE_WEIGHT = 3f
    const val MAX_IMBALANCE_SIGNALS = 10
    const val DISTANCE_DECAY_PER_LY = 0.008f

    fun pickTarget(
        markets: List<MarketView>,
        fleetSystemId: String?,
        fleetHyperX: Float,
        fleetHyperY: Float,
        radiusLy: Float,
        recentTargets: Collection<String>,
        /** The markets each other fleet trades between or moves to, one set per fleet. */
        otherFleets: Collection<Set<String>> = emptyList(),
    ): MarketView? {
        val byId = markets.associateBy { it.id }
        var best: MarketView? = null
        var bestScore = 0f
        var bestDistance = Float.MAX_VALUE
        for (candidate in markets) {
            if (candidate.id in recentTargets) continue
            if (fleetSystemId != null && candidate.systemId == fleetSystemId) continue
            val nearby = markets.filter { it.lyTo(candidate) <= radiusLy }
            if (nearby.none { it.id != candidate.id }) continue
            val working = otherFleets.count { worked -> worked.any { id -> byId[id]?.let { it.lyTo(candidate) <= radiusLy } == true } }
            val dx = candidate.hyperX - fleetHyperX
            val dy = candidate.hyperY - fleetHyperY
            val distance = kotlin.math.sqrt(dx * dx + dy * dy)
            val totalWeight = nearby.sumOf { marketWeight(it).toDouble() }.toFloat()
            val score = totalWeight / ((working + 1f) * (1f + DISTANCE_DECAY_PER_LY * distance))
            if (score > bestScore || (score == bestScore && distance < bestDistance)) {
                best = candidate
                bestScore = score
                bestDistance = distance
            }
        }
        return best
    }

    private fun marketWeight(m: MarketView): Float {
        val s = maxOf(m.size, 1)
        val signals = m.quotes.values.count { it.excess > 0 || it.deficit > 0 }.coerceAtMost(MAX_IMBALANCE_SIGNALS)
        return s * s + IMBALANCE_WEIGHT * signals
    }
}
