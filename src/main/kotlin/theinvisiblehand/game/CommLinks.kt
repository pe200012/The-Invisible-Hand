package theinvisiblehand.game

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.CampaignFleetAPI
import com.fs.starfarer.api.campaign.FactionAPI
import com.fs.starfarer.api.campaign.SectorEntityToken
import com.fs.starfarer.api.campaign.econ.MarketAPI
import com.fs.starfarer.api.impl.campaign.ids.Commodities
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

    /** Non-persistent hyperspace token cache keyed by rounded coordinates so navigation never thrashes. */
    private val hyperTokenCache = HashMap<String, SectorEntityToken>()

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

    /** True when [fleet] and the confirmed rendezvous share the same non-empty star system or close hyperspace contact. */
    fun isFleetLocalToRendezvous(fleet: CampaignFleetAPI, systemId: String?, hyperX: Float, hyperY: Float): Boolean {
        val targetHyper = systemId.isNullOrEmpty()
        val fleetHyper = fleet.isInHyperspace
        val dist = if (fleetHyper && targetHyper) {
            val dx = (fleet.locationInHyperspace?.x ?: 0f) - hyperX
            val dy = (fleet.locationInHyperspace?.y ?: 0f) - hyperY
            kotlin.math.sqrt((dx * dx + dy * dy).toDouble()).toFloat()
        } else {
            Float.POSITIVE_INFINITY
        }
        return CommDelayRules.isLocalSamePlace(
            playerInHyperspace = targetHyper,
            targetInHyperspace = fleetHyper,
            playerSystemId = systemId,
            targetSystemId = fleet.starSystem?.id,
            distanceUnits = dist,
        )
    }

    /** True when the player fleet is still inside the confirmed rendezvous system (or close hyperspace contact). */
    fun isPlayerAtRendezvous(systemId: String?, hyperX: Float, hyperY: Float): Boolean {
        val player = Global.getSector()?.playerFleet ?: return false
        val targetHyper = systemId.isNullOrEmpty()
        val playerHyper = player.isInHyperspace
        val dist = if (playerHyper && targetHyper) {
            val dx = (player.locationInHyperspace?.x ?: 0f) - hyperX
            val dy = (player.locationInHyperspace?.y ?: 0f) - hyperY
            kotlin.math.sqrt((dx * dx + dy * dy).toDouble()).toFloat()
        } else {
            Float.POSITIVE_INFINITY
        }
        return CommDelayRules.isLocalSamePlace(
            playerInHyperspace = playerHyper,
            targetInHyperspace = targetHyper,
            playerSystemId = player.starSystem?.id,
            targetSystemId = systemId,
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
        priceLimit: Float? = null,
        escortFP: Int = 0,
        escortFee: Float = 0f,
        expectedTripCost: Float = 0f,
        targetHyperX: Float = 0f,
        targetHyperY: Float = 0f,
    ): Pair<Int, PendingOrderIntent> {
        val now = CampaignClock.now()
        val delay = delayDays(delayTarget)
        return CommDelayRules.queueIntent(currentVersion) { nextVersion ->
            PendingOrderIntent.of(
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
                targetHyperX = targetHyperX,
                targetHyperY = targetHyperY,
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

    /** Computes handover fee from [fleet] to an explicit confirmed rendezvous anchor (system or hyperspace coords). */
    fun handoverQuoteToRendezvous(fleet: CampaignFleetAPI, systemId: String?, hyperX: Float, hyperY: Float): HandoverQuote {
        val dispatch = ModSettings.current.dispatch
        val extended = GameMode.isExtended()
        val local = isFleetLocalToRendezvous(fleet, systemId, hyperX, hyperY)
        val target = rendezvousTarget(systemId, hyperX, hyperY)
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
     * Returns a stable non-persistent navigation token for the confirmed rendezvous.
     * Reuses cached hyperspace tokens by coordinates so `Fleets.goTo` never thrashes assignments.
     */
    fun rendezvousTarget(systemId: String?, hyperX: Float, hyperY: Float): SectorEntityToken? {
        val sector = Global.getSector() ?: return null
        if (!systemId.isNullOrEmpty()) {
            sector.getStarSystem(systemId)?.center?.let { return it }
        }
        val hyper = sector.hyperspace ?: return null
        val key = "${Math.round(hyperX)}:${Math.round(hyperY)}"
        val cached = hyperTokenCache[key]
        if (cached != null && !cached.isExpired && cached.containingLocation === hyper) {
            return cached
        }
        // Keep cache bounded across long campaigns.
        if (hyperTokenCache.size > 64) hyperTokenCache.clear()
        val created = hyper.createToken(hyperX, hyperY) ?: return null
        hyperTokenCache[key] = created
        return created
    }

    internal const val HYPER_RENDEZVOUS_HOME_RADIUS = 2000f
    internal const val HYPER_LOCAL_MEET_RADIUS = 1500f

    /**
     * True when a fleet delivering to the player should home in directly on the player fleet rather than
     * waiting at the fixed rendezvous anchor: the player is in the confirmed star system, already in the
     * same star system as the fleet, or within local range of the confirmed hyperspace rendezvous / fleet.
     * Leaving the confirmed system still holds the fleet at the anchor until rendezvous is moved (M15).
     */
    internal fun shouldHomeInOnPlayer(
        rendezvousSystemId: String?,
        playerInHyperspace: Boolean,
        playerSystemId: String?,
        sameStarSystemAsFleet: Boolean,
        bothInHyperspace: Boolean,
        playerDistToHyperAnchor: Float,
        fleetDistToPlayer: Float,
    ): Boolean {
        if (!playerInHyperspace) {
            if (sameStarSystemAsFleet) return true
            if (!rendezvousSystemId.isNullOrEmpty() && playerSystemId == rendezvousSystemId) return true
            return false
        }
        if (rendezvousSystemId.isNullOrEmpty() && playerDistToHyperAnchor.isFinite() && playerDistToHyperAnchor <= HYPER_RENDEZVOUS_HOME_RADIUS) {
            return true
        }
        return bothInHyperspace && fleetDistToPlayer.isFinite() && fleetDistToPlayer <= HYPER_LOCAL_MEET_RADIUS
    }

    /**
     * Navigation target for a fleet on its way to hand cargo to [player]: flies directly to [player] when
     * the player is at/inside the confirmed rendezvous or already in the same local space, otherwise holds
     * at the confirmed rendezvous anchor.
     */
    fun pursuitNavTarget(
        fleet: CampaignFleetAPI,
        player: CampaignFleetAPI,
        rendezvousSystemId: String?,
        rendezvousHyperX: Float,
        rendezvousHyperY: Float,
    ): SectorEntityToken {
        val playerInHyper = player.isInHyperspace
        val playerSystemId = if (!playerInHyper) player.starSystem?.id else null
        val sameStarSystem = !playerInHyper &&
            fleet.containingLocation != null &&
            fleet.containingLocation === player.containingLocation
        val bothInHyper = playerInHyper && fleet.isInHyperspace
        val playerDistToAnchor = if (playerInHyper && rendezvousSystemId.isNullOrEmpty()) {
            val loc = player.locationInHyperspace
            if (loc != null) Misc.getDistance(loc.x, loc.y, rendezvousHyperX, rendezvousHyperY) else Float.POSITIVE_INFINITY
        } else {
            Float.POSITIVE_INFINITY
        }
        val fleetDistToPlayer = if (bothInHyper && fleet.location != null && player.location != null) {
            Misc.getDistance(fleet.location, player.location)
        } else {
            Float.POSITIVE_INFINITY
        }
        if (
            shouldHomeInOnPlayer(
                rendezvousSystemId = rendezvousSystemId,
                playerInHyperspace = playerInHyper,
                playerSystemId = playerSystemId,
                sameStarSystemAsFleet = sameStarSystem,
                bothInHyperspace = bothInHyper,
                playerDistToHyperAnchor = playerDistToAnchor,
                fleetDistToPlayer = fleetDistToPlayer,
            )
        ) {
            return player
        }
        return rendezvousTarget(rendezvousSystemId, rendezvousHyperX, rendezvousHyperY) ?: player
    }

    /** Returns the follow window duration (days) for the active mode. */
    fun followWindowDays(): Float {
        val dispatch = ModSettings.current.dispatch
        return HandoverRules.followWindowDays(GameMode.isExtended(), dispatch.handoverFollowDays, dispatch.extendedHandoverFollowDays)
    }

    /**
     * Nearest legal friendly supply market reachable from [from]: tradeable, non-blockaded, non-hostile,
     * with an open market and fuel commodity data. Returns null if none exists (never assumed to be 0 ly).
     */
    fun nearestSupplyMarket(from: SectorEntityToken, faction: FactionAPI): MarketAPI? =
        Markets.tradeable(faction)
            .filter { market ->
                val entity = market.primaryEntity
                entity != null && !entity.isExpired && market.getCommodityData(Commodities.FUEL) != null
            }
            .minByOrNull { Misc.getDistanceLY(from, it.primaryEntity) }

    /**
     * Evaluates Extended Mode remote-handover fuel range segment-by-segment:
     * [loadedLegEntities] (first fuel pickup stop through any intermediate stops) -> [rendezvousEntity]
     * -> nearest legal friendly supply port. Never assumes 0 ly when no supply port is found (M16).
     */
    fun evaluateRouteFuel(
        fleet: CampaignFleetAPI,
        loadedLegEntities: List<SectorEntityToken>,
        rendezvousEntity: SectorEntityToken?,
        requestedFuel: Float,
        towedFuelPerLy: Float = 0f,
        existingFuelLoad: Float = 0f,
    ): Pair<FuelRangeResult, MarketAPI?> {
        val target = rendezvousEntity ?: Global.getSector().playerFleet
        val maxTank = Fleets.cargo(fleet).maxFuel
        val nearestSupply = target?.let { nearestSupplyMarket(it, fleet.faction) }
        if (!GameMode.isExtended() || requestedFuel <= 0f || target == null) {
            return RemoteFuelRange.evaluateRoute(
                effectiveMaxFuel = maxTank,
                fuelPerLy = 0f,
                reservePercent = 0f,
                loadedLegDistancesLy = emptyList(),
                returnToSupplyLy = 0f,
                requestedFuel = requestedFuel,
                existingFuelLoad = existingFuelLoad,
            ) to nearestSupply
        }
        val fuelPerLy = fleet.logistics.fuelCostPerLightYear + maxOf(0f, towedFuelPerLy)
        val waypoints = ArrayList<SectorEntityToken>(loadedLegEntities.size + 1)
        for (entity in loadedLegEntities) {
            if (!entity.isExpired) waypoints += entity
        }
        if (waypoints.isEmpty()) waypoints += fleet
        waypoints += target
        val legDistances = ArrayList<Float>((waypoints.size - 1).coerceAtLeast(1))
        for (i in 0 until waypoints.size - 1) {
            legDistances += Misc.getDistanceLY(waypoints[i], waypoints[i + 1])
        }
        val returnLy = nearestSupply?.primaryEntity?.let { Misc.getDistanceLY(target, it) }
        val reserve = ModSettings.current.dispatch.fuelReservePercent
        val result = RemoteFuelRange.evaluateRoute(
            effectiveMaxFuel = maxTank,
            fuelPerLy = fuelPerLy,
            reservePercent = reserve,
            loadedLegDistancesLy = legDistances,
            returnToSupplyLy = returnLy,
            requestedFuel = requestedFuel,
            existingFuelLoad = existingFuelLoad,
        )
        return result to nearestSupply
    }

    /**
     * Evaluates Extended Mode remote-handover fuel range for [fleet] bringing [requestedFuel] to the player.
     * Kept as a convenience wrapper over [evaluateRouteFuel].
     */
    fun evaluateRemoteFuel(
        fleet: CampaignFleetAPI,
        requestedFuel: Float,
        towedFuelPerLy: Float = 0f,
        existingFuelLoad: Float = 0f,
    ): Pair<FuelRangeResult, MarketAPI?> = evaluateRouteFuel(
        fleet = fleet,
        loadedLegEntities = listOf(fleet),
        rendezvousEntity = Global.getSector().playerFleet,
        requestedFuel = requestedFuel,
        towedFuelPerLy = towedFuelPerLy,
        existingFuelLoad = existingFuelLoad,
    )
}
