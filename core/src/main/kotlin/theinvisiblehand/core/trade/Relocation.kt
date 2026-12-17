package theinvisiblehand.core.trade

/**
 * Chooses where an idle fleet should move to find trade: the market with the most markets within [radiusLy]
 * for each auto-trading fleet already working there, outside the fleet's current system and not among
 * [recentTargets]. A fleet works near a market when one of the markets it trades between or moves to is
 * within [radiusLy] of it. Ties go to the market closer to the fleet. Returns null when no market has a
 * neighbour.
 */
object Relocation {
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
            val neighbours = markets.count { it.id != candidate.id && it.lyTo(candidate) <= radiusLy }
            if (neighbours == 0) continue
            val working = otherFleets.count { worked -> worked.any { id -> byId[id]?.let { it.lyTo(candidate) <= radiusLy } == true } }
            val score = (neighbours + 1f) / (working + 1f)
            val dx = candidate.hyperX - fleetHyperX
            val dy = candidate.hyperY - fleetHyperY
            val distance = kotlin.math.sqrt(dx * dx + dy * dy)
            if (score > bestScore || (score == bestScore && distance < bestDistance)) {
                best = candidate
                bestScore = score
                bestDistance = distance
            }
        }
        return best
    }
}
