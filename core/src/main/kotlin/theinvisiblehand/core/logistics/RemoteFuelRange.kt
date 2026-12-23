package theinvisiblehand.core.logistics

import kotlin.math.floor

/** Outcome of evaluating how much customer fuel a carrier can safely bring to a remote rendezvous. */
data class FuelRangeResult(
    val effectiveMaxFuel: Float,
    val tripFuel: Float,
    val requiredReserveFuel: Float,
    val maxDeliverableFuel: Float,
    val requestedFuel: Float,
    val safe: Boolean,
)

/**
 * Extended-Mode remote-handover fuel range estimator.
 * Customer fuel bound for the player is never counted as the carrier's own travel fuel; the carrier
 * reserves fuel for outbound travel, return to the nearest friendly supply port, and [reservePercent].
 * Returns an explicit [FuelRangeResult.maxDeliverableFuel] instead of a 0 ly deadlock when tanks are full.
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
    ): FuelRangeResult {
        val maxTank = if (effectiveMaxFuel.isFinite() && effectiveMaxFuel > 0f) effectiveMaxFuel else 0f
        val burnPerLy = if (fuelPerLy.isFinite() && fuelPerLy > 0f) fuelPerLy else 0f
        val reserve = if (reservePercent.isFinite()) reservePercent.coerceIn(0f, 50f) else 0f
        val outLy = if (outboundLy.isFinite() && outboundLy > 0f) outboundLy else 0f
        val retLy = if (returnToSupplyLy.isFinite() && returnToSupplyLy > 0f) returnToSupplyLy else 0f
        val req = if (requestedFuel.isFinite() && requestedFuel > 0f) requestedFuel else 0f
        val loaded = if (existingFuelLoad.isFinite() && existingFuelLoad > 0f) existingFuelLoad else 0f

        val tripFuel = (outLy + retLy) * burnPerLy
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
        )
    }
}
