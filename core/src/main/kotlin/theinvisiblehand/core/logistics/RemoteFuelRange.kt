package theinvisiblehand.core.logistics

import kotlin.math.floor

/** Why Extended-Mode remote fuel handover cannot be approved. */
enum class FuelRangeBlockReason {
    /** Loaded outbound + return-to-supply + reserve leaves less than requested customer fuel. */
    EXCEEDS_RANGE,
    /** No tradeable, non-blockaded friendly supply port could be found for the return leg. */
    NO_RELIABLE_SUPPLY,
}

/** Outcome of evaluating how much customer fuel a carrier can safely bring to a remote rendezvous. */
data class FuelRangeResult(
    val effectiveMaxFuel: Float,
    val tripFuel: Float,
    val requiredReserveFuel: Float,
    val maxDeliverableFuel: Float,
    val requestedFuel: Float,
    val safe: Boolean,
    val hasSupplyPort: Boolean = true,
    val reason: FuelRangeBlockReason? = null,
)

/**
 * Extended-Mode remote-handover fuel range estimator.
 * Customer fuel bound for the player is never counted as the carrier's own travel fuel; the carrier
 * reserves fuel for every loaded leg (final pickup stop, intermediate stops, confirmed rendezvous),
 * return to the nearest legal friendly supply port, and [reservePercent].
 * Returns an explicit [FuelRangeResult.maxDeliverableFuel] or [FuelRangeBlockReason.NO_RELIABLE_SUPPLY]
 * instead of silently treating a missing supply port as 0 ly.
 */
object RemoteFuelRange {
    fun evaluate(
        effectiveMaxFuel: Float,
        fuelPerLy: Float,
        reservePercent: Float,
        outboundLy: Float,
        returnToSupplyLy: Float,
        requestedFuel: Float,
        existingFuelLoad: Float = 0f,
    ): FuelRangeResult = evaluateRoute(
        effectiveMaxFuel = effectiveMaxFuel,
        fuelPerLy = fuelPerLy,
        reservePercent = reservePercent,
        loadedLegDistancesLy = listOf(outboundLy),
        returnToSupplyLy = returnToSupplyLy,
        requestedFuel = requestedFuel,
        existingFuelLoad = existingFuelLoad,
    )

    /**
     * Evaluates segment-by-segment fuel consumption across [loadedLegDistancesLy] (from the first stop
     * loading customer fuel through any intermediate stops to the confirmed rendezvous) plus the return leg
     * to a legal friendly supply port. Passing `returnToSupplyLy = null` rejects the delivery with
     * [FuelRangeBlockReason.NO_RELIABLE_SUPPLY] instead of assuming 0 ly.
     */
    fun evaluateRoute(
        effectiveMaxFuel: Float,
        fuelPerLy: Float,
        reservePercent: Float,
        loadedLegDistancesLy: List<Float>,
        returnToSupplyLy: Float?,
        requestedFuel: Float,
        existingFuelLoad: Float = 0f,
    ): FuelRangeResult {
        val maxTank = if (effectiveMaxFuel.isFinite() && effectiveMaxFuel > 0f) effectiveMaxFuel else 0f
        val burnPerLy = if (fuelPerLy.isFinite() && fuelPerLy > 0f) fuelPerLy else 0f
        val reserve = if (reservePercent.isFinite()) reservePercent.coerceIn(0f, 50f) else 0f
        val outLy = loadedLegDistancesLy.sumOf { d -> if (d.isFinite() && d > 0f) d.toDouble() else 0.0 }.toFloat()
        val req = if (requestedFuel.isFinite() && requestedFuel > 0f) requestedFuel else 0f
        val loaded = if (existingFuelLoad.isFinite() && existingFuelLoad > 0f) existingFuelLoad else 0f

        if (returnToSupplyLy == null || !returnToSupplyLy.isFinite() || returnToSupplyLy < 0f) {
            return FuelRangeResult(
                effectiveMaxFuel = maxTank,
                tripFuel = outLy * burnPerLy,
                requiredReserveFuel = outLy * burnPerLy * (1f + reserve / 100f),
                maxDeliverableFuel = 0f,
                requestedFuel = req,
                safe = req <= 0f,
                hasSupplyPort = false,
                reason = if (req > 0f) FuelRangeBlockReason.NO_RELIABLE_SUPPLY else null,
            )
        }

        val tripFuel = (outLy + returnToSupplyLy) * burnPerLy
        val requiredReserve = tripFuel * (1f + reserve / 100f)
        val rawDeliverable = maxOf(0f, maxTank - loaded - requiredReserve)
        val maxDeliverable = floor(rawDeliverable + 1e-4f).coerceAtLeast(0f)
        val safe = req <= maxDeliverable + 0.01f
        return FuelRangeResult(
            effectiveMaxFuel = maxTank,
            tripFuel = tripFuel,
            requiredReserveFuel = requiredReserve,
            maxDeliverableFuel = maxDeliverable,
            requestedFuel = req,
            safe = safe,
            hasSupplyPort = true,
            reason = if (safe) null else FuelRangeBlockReason.EXCEEDS_RANGE,
        )
    }
}
