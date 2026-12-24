package theinvisiblehand.core.logistics

import java.io.Serializable
import kotlin.math.roundToLong

// Classes in this file are written into saves; PersistenceContractTest guards them.

enum class PendingIntentKind {
    DISPATCH_LAUNCH,
    DISPATCH_REDIRECT,
    DISPATCH_CANCEL,
    ORDER_CANCEL,
    ORDER_REDIRECT_STORAGE,
    /** Queued new procurement/transfer order dispatch while the player is outside comm relay range (M13). */
    START_ORDER,
    /** Explicit rendezvous update for an active player-handover order (M15). */
    ORDER_CHANGE_RENDEZVOUS,
}

/**
 * Latest queued remote command for one dispatch/order while the player is outside comm relay range.
 * Only one intent per order is ever retained; newer edits overwrite it with a higher [version], and
 * local revocation bumps the order's version so stale intents can never resurrect.
 */
class PendingOrderIntent(
    val kind: PendingIntentKind,
    val version: Int,
    val createdAt: Long,
    val deliverAt: Long,
    val targetMarketId: String? = null,
    val modeName: String? = null,
    val carrierKindName: String? = null,
    val carrierFleetId: String? = null,
    val carrierOriginMarketId: String? = null,
    val priceLimit: Float = 0f,
    val escortFP: Int = 0,
    val escortFee: Float = 0f,
    val expectedTripCost: Float = 0f,
    /** True when [priceLimit] is an explicit cap (including 0f = free cap); false means unlimited (M14). */
    var hasPriceLimit: Boolean = false,
    /** Optional hyperspace target coordinates for [PendingIntentKind.ORDER_CHANGE_RENDEZVOUS] (M15). */
    val targetHyperX: Float = 0f,
    val targetHyperY: Float = 0f,
) : Serializable {

    /** Explicit nullable cap: null = unlimited, 0f = must stay free, >0f = max allowed charge (M14). */
    fun effectivePriceLimit(): Float? = if (hasPriceLimit) priceLimit else null

    /** True when [actualCost] exceeds an explicit cap (including a free cap of 0f). */
    fun exceedsPriceLimit(actualCost: Float, tolerance: Float = 0f): Boolean {
        val cap = effectivePriceLimit() ?: return false
        return actualCost > cap + tolerance
    }

    fun isDue(now: Long): Boolean = now >= deliverAt

    fun shouldDeliver(inCommRange: Boolean, now: Long): Boolean = inCommRange || now >= deliverAt

    private fun readResolve(): Any {
        // Legacy saves lacked hasPriceLimit; preserve positive numeric caps saved before M14.
        if (!hasPriceLimit && priceLimit > 0f) hasPriceLimit = true
        return this
    }

    companion object {
        private const val serialVersionUID = 1L

        fun of(
            kind: PendingIntentKind,
            version: Int,
            createdAt: Long,
            deliverAt: Long,
            targetMarketId: String? = null,
            modeName: String? = null,
            carrierKindName: String? = null,
            carrierFleetId: String? = null,
            carrierOriginMarketId: String? = null,
            priceLimit: Float? = null,
            escortFP: Int = 0,
            escortFee: Float = 0f,
            expectedTripCost: Float = 0f,
            targetHyperX: Float = 0f,
            targetHyperY: Float = 0f,
        ): PendingOrderIntent = PendingOrderIntent(
            kind = kind,
            version = version,
            createdAt = createdAt,
            deliverAt = deliverAt,
            targetMarketId = targetMarketId,
            modeName = modeName,
            carrierKindName = carrierKindName,
            carrierFleetId = carrierFleetId,
            carrierOriginMarketId = carrierOriginMarketId,
            priceLimit = priceLimit ?: 0f,
            escortFP = escortFP,
            escortFee = escortFee,
            expectedTripCost = expectedTripCost,
            hasPriceLimit = priceLimit != null,
            targetHyperX = targetHyperX,
            targetHyperY = targetHyperY,
        )
    }
}

object CommDelayRules {
    /** Starsector's CampaignClock timestamp advances by exactly one calendar day per 86,400,000 ms. */
    const val MS_PER_DAY = 86_400_000L

    /** Maximum distance inside hyperspace that counts as direct local contact (same as handover range). */
    const val LOCAL_HYPERSPACE_RANGE = 600f

    /**
     * Offline command delivery delay in days:
     * - Normal:   `min(3.0, 0.5 + 0.05 * d) * offlineDelayMult`
     * - Extended: `min(7.0, 1.0 + 0.10 * d) * offlineDelayMult`
     */
    fun delayDays(extendedMode: Boolean, distanceLy: Float, offlineDelayMult: Float): Float {
        val d = if (distanceLy.isFinite() && distanceLy > 0f) distanceLy.toDouble() else 0.0
        val mult = if (offlineDelayMult.isFinite() && offlineDelayMult > 0f) offlineDelayMult.toDouble() else 0.0
        val base = if (extendedMode) {
            minOf(7.0, 1.0 + 0.10 * d)
        } else {
            minOf(3.0, 0.5 + 0.05 * d)
        }
        return (base * mult).toFloat()
    }

    /** Computes `deliverAt` in CampaignClock milliseconds from [createdAt] and [delayDays]. */
    fun deliverAt(createdAt: Long, delayDays: Float): Long {
        val safeDays = if (delayDays.isFinite() && delayDays > 0f) delayDays.toDouble() else 0.0
        return createdAt + (safeDays * MS_PER_DAY).roundToLong()
    }

    /**
     * True only when player and target share the same non-empty star system, or are physically close in
     * hyperspace (`<= contactRange`). Never treats the shared hyperspace container as local.
     */
    fun isLocalSamePlace(
        playerInHyperspace: Boolean,
        targetInHyperspace: Boolean,
        playerSystemId: String?,
        targetSystemId: String?,
        distanceUnits: Float,
        contactRange: Float = LOCAL_HYPERSPACE_RANGE,
    ): Boolean {
        if (!playerInHyperspace && !targetInHyperspace) {
            return !playerSystemId.isNullOrEmpty() && playerSystemId == targetSystemId
        }
        if (playerInHyperspace && targetInHyperspace) {
            return distanceUnits.isFinite() && distanceUnits >= 0f && distanceUnits <= contactRange
        }
        return false
    }

    fun isInstantDelivery(inCommRange: Boolean, isLocal: Boolean): Boolean = inCommRange || isLocal

    /** Increments the order's version and builds a replacement intent that supersedes any previous one. */
    fun queueIntent(currentVersion: Int, build: (nextVersion: Int) -> PendingOrderIntent): Pair<Int, PendingOrderIntent> {
        val nextVersion = currentVersion + 1
        return nextVersion to build(nextVersion)
    }

    /** Local revocation bumps version so any stale queued intent is rejected. */
    fun revokeVersion(currentVersion: Int): Int = currentVersion + 1

    /** True when [intent] has not been superseded or revoked by a newer [latestVersion]. */
    fun isFresh(intent: PendingOrderIntent?, latestVersion: Int): Boolean =
        intent != null && intent.version >= latestVersion
}
