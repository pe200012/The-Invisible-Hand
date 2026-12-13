package theinvisiblehand.core.trade

/**
 * Chooses where an idle fleet should move to find trade: the market with the most other markets
 * within [radiusLy], outside the fleet's current system and not among [recentTargets].
 * Ties go to the market closer to the fleet. Returns null when no market has a neighbour.
 */
object Relocation {
    fun pickTarget(
        markets: List<MarketView>,
        fleetSystemId: String?,
        fleetHyperX: Float,
        fleetHyperY: Float,
        radiusLy: Float,
        recentTargets: Collection<String>,
    ): MarketView? {
        var best: MarketView? = null
        var bestNeighbours = 0
        var bestDistance = Float.MAX_VALUE
        for (candidate in markets) {
            if (candidate.id in recentTargets) continue
            if (fleetSystemId != null && candidate.systemId == fleetSystemId) continue
            val neighbours = markets.count { it.id != candidate.id && it.lyTo(candidate) <= radiusLy }
            if (neighbours == 0) continue
            val dx = candidate.hyperX - fleetHyperX
            val dy = candidate.hyperY - fleetHyperY
            val distance = kotlin.math.sqrt(dx * dx + dy * dy)
            if (neighbours > bestNeighbours || (neighbours == bestNeighbours && distance < bestDistance)) {
                best = candidate
                bestNeighbours = neighbours
                bestDistance = distance
            }
        }
        return best
    }
}
