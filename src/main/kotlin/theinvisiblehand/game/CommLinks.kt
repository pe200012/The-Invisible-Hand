package theinvisiblehand.game

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.CampaignFleetAPI
import com.fs.starfarer.api.campaign.SectorEntityToken
import com.fs.starfarer.api.campaign.econ.MarketAPI
import com.fs.starfarer.api.util.Misc
import theinvisiblehand.config.ModSettings
import theinvisiblehand.core.logistics.CommDelayRules
import theinvisiblehand.core.logistics.FuelRangeResult
import theinvisiblehand.core.logistics.HandoverRules
import theinvisiblehand.core.logistics.PendingIntentKind
import theinvisiblehand.core.logistics.PendingOrderIntent
import theinvisiblehand.core.logistics.RemoteFuelRange

/** Result of checking whether a remote player-handover service fee applies. */
data class HandoverQuote(
    val isLocal: Boolean,
    val distanceLy: Float,
    val fee: Long,
    val pursuitDays: Float,
    val followDays: Float,
)

/**
 * Game-layer helpers for comm relay coverage, offline intent queueing, remote handover fees,
 * rendezvous anchors and Extended Mode remote fuel range estimates.
 */
object CommLinks {

    /** True when the player fleet is inside comm relay reception range (built-in 0.98a & RC10 API). */
    fun inCommRange(): Boolean = Global.getSector()?.intelManager?.isPlayerInRangeOfCommRelay() == true

    /**
     * True only when the player fleet and [target] share the same non-empty star system or are within
     * direct physical contact in hyperspace (`<= 600f`). Never treats the whole hyperspace as local.
     */
    fun isLocal(target: SectorEntityToken?): Boolean {
        val player = Global.getSector()?.playerFleet ?: return false
        if (target == null || target.isExpired) return false
        val playerHyper = player.isInHyperspace
        val targetHyper = target.isInHyperspace
        val dist = if (playerHyper && targetHyper) Misc.getDistance(player.location, target.location) else Float.POSITIVE_INFINITY
        return CommDelayRules.isLocalSamePlace(
            playerInHyperspace = playerHyper,
            targetInHyperspace = targetHyper,
            playerSystemId = player.starSystem?.id,
            targetSystemId = target.starSystem?.id,
            distanceUnits = dist,
        )
    }

    /** True when a command to [target] takes effect immediately (comm relay range or local contact). */
    fun isInstant(target: SectorEntityToken?): Boolean = CommDelayRules.isInstantDelivery(inCommRange(), isLocal(target))

    /** Delay in days for a command to reach [target]; 0 when online or local. */
    fun delayDays(target: SectorEntityToken?): Float {
        if (isInstant(target)) return 0f
        val player = Global.getSector()?.playerFleet ?: return 0f
        val ly = if (target != null && !target.isExpired) Misc.getDistanceLY(player, target) else 0f
        return CommDelayRules.delayDays(GameMode.isExtended(), ly, ModSettings.current.dispatch.offlineDelayMult)
    }

    /** Builds a versioned [PendingOrderIntent] scheduled for delivery after [delayDays]. */
    fun buildIntent(
        currentVersion: Int,
        kind: PendingIntentKind,
        delayTarget: SectorEntityToken?,
        targetMarketId: String? = null,
        modeName: String? = null,
        carrierKindName: String? = null,
        carrierFleetId: String? = null,
        carrierOriginMarketId: String? = null,
        priceLimit: Float = 0f,
        escortFP: Int = 0,
        escortFee: Float = 0f,
        expectedTripCost: Float = 0f,
    ): Pair<Int, PendingOrderIntent> {
        val now = CampaignClock.now()
        val delay = delayDays(delayTarget)
        return CommDelayRules.queueIntent(currentVersion) { nextVersion ->
            PendingOrderIntent(
                kind = kind,
                version = nextVersion,
                createdAt = now,
                deliverAt = CommDelayRules.deliverAt(now, delay),
                targetMarketId = targetMarketId,
                modeName = modeName,
                carrierKindName = carrierKindName,
                carrierFleetId = carrierFleetId,
                carrierOriginMarketId = carrierOriginMarketId,
                priceLimit = priceLimit,
                escortFP = escortFP,
                escortFee = escortFee,
                expectedTripCost = expectedTripCost,
            )
        }
    }

    /** True when [intent] should be delivered now (comm relay reconnected or scheduled delay elapsed). */
    fun shouldDeliver(intent: PendingOrderIntent): Boolean =
        intent.shouldDeliver(inCommRange(), CampaignClock.now())

    /** Computes the remote handover fee and dual cutoff window parameters from [fleet] to the player. */
    fun handoverQuote(fleet: CampaignFleetAPI, target: SectorEntityToken? = Global.getSector().playerFleet): HandoverQuote {
        val dispatch = ModSettings.current.dispatch
        val extended = GameMode.isExtended()
        val local = isLocal(fleet)
        val ly = if (local || target == null || target.isExpired) 0f else Misc.getDistanceLY(fleet, target)
        val fee = HandoverRules.handoverFee(GameMode.resupplyBaseCost(), ly, local, dispatch.handoverFeeMult)
        val estDays = if (target != null && !target.isExpired) TravelTime.days(fleet, fleet, target) else 0f
        return HandoverQuote(
            isLocal = local,
            distanceLy = ly,
            fee = fee,
            pursuitDays = HandoverRules.pursuitWindowDays(estDays),
            followDays = HandoverRules.followWindowDays(extended, dispatch.handoverFollowDays, dispatch.extendedHandoverFollowDays),
        )
    }

    /** Captures the player's current star system id and hyperspace coordinates as a confirmed rendezvous. */
    fun playerRendezvous(): Triple<String?, Float, Float> {
        val player = Global.getSector().playerFleet ?: return Triple(null, 0f, 0f)
        val systemId = if (!player.isInHyperspace) player.starSystem?.id else null
        val hyper = player.locationInHyperspace
        return Triple(systemId, hyper?.x ?: 0f, hyper?.y ?: 0f)
    }

    /**
     * Returns a non-persistent navigation token for the last confirmed rendezvous when offline.
     * Never tracks the player fleet live across sectors while outside comm relay range.
     */
    fun rendezvousTarget(systemId: String?, hyperX: Float, hyperY: Float): SectorEntityToken? {
        val sector = Global.getSector() ?: return null
        if (!systemId.isNullOrEmpty()) {
            sector.getStarSystem(systemId)?.center?.let { return it }
        }
        return sector.hyperspace?.createToken(hyperX, hyperY)
    }

    /** Returns the follow window duration (days) for the active mode. */
    fun followWindowDays(): Float {
        val dispatch = ModSettings.current.dispatch
        return HandoverRules.followWindowDays(GameMode.isExtended(), dispatch.handoverFollowDays, dispatch.extendedHandoverFollowDays)
    }

    /**
     * Evaluates Extended Mode remote-handover fuel range for [fleet] bringing [requestedFuel] to the player.
     * Returns the evaluation alongside the nearest friendly supply market (for suggesting a safe storage).
     * Always reports `safe = true` outside Extended Mode or when [requestedFuel] is 0.
     */
    fun evaluateRemoteFuel(
        fleet: CampaignFleetAPI,
        requestedFuel: Float,
        towedFuelPerLy: Float = 0f,
    ): Pair<FuelRangeResult, MarketAPI?> {
        val player = Global.getSector().playerFleet
        val maxTank = Fleets.cargo(fleet).maxFuel
        val nearestSupply = player?.let { Markets.nearest(it) }
        if (!GameMode.isExtended() || requestedFuel <= 0f || player == null) {
            return RemoteFuelRange.evaluate(
                effectiveMaxFuel = maxTank,
                fuelPerLy = 0f,
                reservePercent = 0f,
                outboundLy = 0f,
                returnToSupplyLy = 0f,
                requestedFuel = requestedFuel,
            ) to nearestSupply
        }
        val fuelPerLy = fleet.logistics.fuelCostPerLightYear + maxOf(0f, towedFuelPerLy)
        val outboundLy = Misc.getDistanceLY(fleet, player)
        val returnLy = nearestSupply?.primaryEntity?.let { Misc.getDistanceLY(player, it) } ?: 0f
        val reserve = ModSettings.current.dispatch.fuelReservePercent
        val result = RemoteFuelRange.evaluate(
            effectiveMaxFuel = maxTank,
            fuelPerLy = fuelPerLy,
            reservePercent = reserve,
            outboundLy = outboundLy,
            returnToSupplyLy = returnLy,
            requestedFuel = requestedFuel,
        )
        return result to nearestSupply
    }
}
