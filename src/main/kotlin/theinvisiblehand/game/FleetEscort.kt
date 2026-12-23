package theinvisiblehand.game

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.CampaignFleetAPI
import com.fs.starfarer.api.campaign.FactionAPI
import com.fs.starfarer.api.campaign.econ.MarketAPI
import com.fs.starfarer.api.impl.campaign.ids.Conditions
import com.fs.starfarer.api.util.Misc
import theinvisiblehand.config.ModSettings
import theinvisiblehand.core.dispatch.CargoKind
import theinvisiblehand.core.dispatch.ManifestLine
import theinvisiblehand.core.trade.RouteInsurance

/**
 * Shared normal-mode escort DP, cargo valuation and route-insurance helpers.
 * Never charges insurance in Extended Mode (real off-screen encounters apply instead).
 */
object FleetEscort {
    private val log = Global.getLogger(FleetEscort::class.java)
    private const val TRADE_DISRUPTION_CONDITION = "event_trade_disruption"

    /**
     * Effective combat escort DP for [fleet]:
     * `E = Σ DP * min(1, CR / max(0.01, maxCR)) * hullFraction`,
     * counting only active, non-civilian, combat-deployable ships (excludes mothballed and towed ships).
     */
    fun effectiveCombatDP(fleet: CampaignFleetAPI?): Float {
        if (fleet == null) return 0f
        val data = fleet.fleetData ?: return 0f
        val ships = data.membersListCopy.map { member ->
            val repair = member.repairTracker
            val status = member.status
            RouteInsurance.EscortShip(
                dp = member.deploymentPointsCost,
                cr = repair?.cr ?: 0f,
                maxCr = repair?.maxCR ?: 0f,
                hullFraction = status?.hullFraction ?: 0f,
                active = !member.isMothballed,
                civilian = member.isCivilian,
                combatDeployable = member.canBeDeployedForCombat(),
            )
        }
        return RouteInsurance.effectiveCombatDp(ships)
    }

    /** Verifiable replacement value of [manifest] with per-unit unique-item valuation capped at 100,000. */
    fun estimateManifestValue(manifest: List<ManifestLine>): Double {
        if (manifest.isEmpty()) return 0.0
        val economy = Global.getSector().economy
        val settings = Global.getSettings()
        var total = 0.0
        for (line in manifest) {
            if (!line.quantity.isFinite() || line.quantity <= 0f) continue
            val unitValue = when (line.kind) {
                CargoKind.COMMODITY -> (economy.getCommoditySpec(line.id)?.basePrice ?: 0f).toDouble()
                CargoKind.WEAPON -> (settings.getWeaponSpec(line.id)?.baseValue ?: 0f).toDouble()
                CargoKind.FIGHTER -> (settings.getFighterWingSpec(line.id)?.baseValue ?: 0f).toDouble()
                CargoKind.SPECIAL -> (runCatching { settings.getSpecialItemSpec(line.id)?.basePrice }.getOrNull() ?: 0f).toDouble()
            }
            total += RouteInsurance.capItemUnitValue(unitValue) * line.quantity.toDouble()
        }
        return total
    }

    fun isDisrupted(market: MarketAPI?): Boolean =
        market != null && (market.hasCondition(TRADE_DISRUPTION_CONDITION) || market.hasCondition(Conditions.BLOCKADED))

    fun hasKnownHostileThreat(market: MarketAPI?, faction: FactionAPI): Boolean =
        market != null && (market.hasCondition(Conditions.BLOCKADED) || faction.isHostileTo(market.faction))

    /**
     * Quotes and withdraws only the positive normal-mode surcharge above [alreadyPaid].
     * Always returns `0L` in Extended Mode, for empty cargo, or for same-port legs (`ly <= 0`).
     * Never throws or blocks an escape/reroute if the player cannot afford the surcharge.
     */
    fun chargeIncremental(
        fleet: CampaignFleetAPI?,
        destMarket: MarketAPI?,
        insuredValue: Double,
        cargoSpace: Float,
        alreadyPaid: Long,
        label: String,
    ): Long {
        if (fleet == null || destMarket == null || GameMode.isExtended()) return 0L
        if (!insuredValue.isFinite() || insuredValue <= 0.0 || !cargoSpace.isFinite() || cargoSpace <= 0f) return 0L
        val target = destMarket.primaryEntity ?: return 0L
        if (fleet.containingLocation != null && fleet.containingLocation === target.containingLocation &&
            Misc.getDistance(fleet.location, target.location) <= target.radius + ModSettings.current.behavior.arrivalDistance * 3f
        ) {
            return 0L
        }
        val ly = Misc.getDistanceLY(fleet, target)
        val detail = RouteInsurance.quoteDetail(
            extendedMode = false,
            settings = ModSettings.current.insurance,
            insuredValue = insuredValue,
            effectiveDp = effectiveCombatDP(fleet),
            cargoSpace = cargoSpace,
            ly = ly,
            disrupted = isDisrupted(destMarket),
            knownHostileThreat = hasKnownHostileThreat(destMarket, fleet.faction),
        )
        val delta = RouteInsurance.incrementalPremium(detail.premium, alreadyPaid)
        if (delta <= 0L) return 0L
        return if (PlayerTreasury.withdraw(delta.toFloat())) {
            log.info(
                "Insurance charged [$label] ${StarsectorTradeMarkets.diagTag(destMarket.id)} " +
                    "fleet=${fleet.name}[${fleet.id}] delta=$delta total=${alreadyPaid + delta} " +
                    "rate=${"%.4f".format(detail.rate)} risk=${"%.2f".format(detail.risk)} " +
                    "escort=${"%.2f".format(detail.escortRatio)}",
            )
            delta
        } else {
            log.warn("Insurance surcharge skipped (insufficient credits) [$label] fleet=${fleet.name}[${fleet.id}] delta=$delta")
            0L
        }
    }
}
