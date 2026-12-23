package theinvisiblehand.core.trade

import theinvisiblehand.core.settings.InsuranceSettings
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/**
 * Pure route-insurance and escort-discount calculator for normal mode (M7).
 *
 * Extended Mode uses real off-screen encounters instead of synthetic route insurance, so
 * [quote] always returns `0L` when `extendedMode` is `true`.
 */
object RouteInsurance {
    /** Per-unit valuation cap for unique items (weapons, fighter LPCs, special items). */
    const val UNIQUE_ITEM_VALUE_CAP = 100_000.0

    /** One ship considered for effective combat escort DP. */
    data class EscortShip(
        val dp: Float,
        val cr: Float,
        val maxCr: Float,
        val hullFraction: Float,
        val active: Boolean = true,
        val civilian: Boolean = false,
        val combatDeployable: Boolean = true,
    )

    /** Breakdown of a single route-insurance quote for previews, logs and tests. */
    data class Quote(
        val premium: Long,
        val rate: Float,
        val risk: Float,
        val effectiveDp: Float,
        val requiredEscort: Float,
        val escortRatio: Float,
    )

    /**
     * Effective combat DP: `E = Σ DP * min(1, CR / max(0.01, maxCR)) * hullFraction`.
     * Counts only active, non-civilian, combat-deployable ships (excludes mothballed and towed ships).
     */
    fun effectiveCombatDp(ships: Iterable<EscortShip>): Float {
        var total = 0f
        for (ship in ships) {
            if (!ship.active || ship.civilian || !ship.combatDeployable) continue
            if (!ship.dp.isFinite() || ship.dp <= 0f) continue
            val maxCr = if (ship.maxCr.isFinite()) max(0.01f, ship.maxCr) else 0.01f
            val cr = if (ship.cr.isFinite()) ship.cr.coerceAtLeast(0f) else 0f
            val crFactor = min(1f, cr / maxCr)
            val hull = if (ship.hullFraction.isFinite()) ship.hullFraction.coerceIn(0f, 1f) else 0f
            total += ship.dp * crFactor * hull
        }
        return total
    }

    /** Escort DP required for cargo space [cargoSpace]: `D = 8 + S / 150`. */
    fun requiredEscort(cargoSpace: Float): Float {
        val s = if (cargoSpace.isFinite()) max(0f, cargoSpace) else 0f
        return 8f + s / 150f
    }

    /** Escort ratio `h = clamp(E / D, 0, 1)`. */
    fun escortRatio(effectiveDp: Float, cargoSpace: Float): Float {
        val e = if (effectiveDp.isFinite()) max(0f, effectiveDp) else 0f
        val d = requiredEscort(cargoSpace)
        return (e / d).coerceIn(0f, 1f)
    }

    /** Leg risk `r = clamp(0.10 + 0.01 * min(30, ly) + 0.25 * disrupted + 0.35 * knownHostileThreat, 0, 1)`. */
    fun legRisk(ly: Float, disrupted: Boolean, knownHostileThreat: Boolean): Float {
        val dist = if (ly.isFinite()) min(30f, max(0f, ly)) else 0f
        val d = if (disrupted) 0.25f else 0f
        val h = if (knownHostileThreat) 0.35f else 0f
        return (0.10f + 0.01f * dist + d + h).coerceIn(0f, 1f)
    }

    /** Effective premium rate `base + risk * r * (1 - discount * h)`. */
    fun rate(
        settings: InsuranceSettings,
        effectiveDp: Float,
        cargoSpace: Float,
        ly: Float,
        disrupted: Boolean,
        knownHostileThreat: Boolean,
    ): Float {
        val base = if (settings.baseRate.isFinite()) settings.baseRate.coerceAtLeast(0f) else 0f
        val riskMult = if (settings.riskRate.isFinite()) settings.riskRate.coerceAtLeast(0f) else 0f
        val discount = if (settings.escortDiscount.isFinite()) settings.escortDiscount.coerceIn(0f, 1f) else 0f
        val r = legRisk(ly, disrupted, knownHostileThreat)
        val h = escortRatio(effectiveDp, cargoSpace)
        return (base + riskMult * r * (1f - discount * h)).coerceAtLeast(0f)
    }

    /** Computes the full quote; always returns `premium = 0L` in Extended Mode. */
    fun quoteDetail(
        extendedMode: Boolean,
        settings: InsuranceSettings,
        insuredValue: Double,
        effectiveDp: Float,
        cargoSpace: Float,
        ly: Float,
        disrupted: Boolean,
        knownHostileThreat: Boolean,
    ): Quote {
        val e = if (effectiveDp.isFinite()) max(0f, effectiveDp) else 0f
        val d = requiredEscort(cargoSpace)
        val h = escortRatio(e, cargoSpace)
        val r = legRisk(ly, disrupted, knownHostileThreat)
        if (extendedMode || !insuredValue.isFinite() || insuredValue <= 0.0 || !cargoSpace.isFinite() || cargoSpace <= 0f) {
            return Quote(premium = 0L, rate = 0f, risk = r, effectiveDp = e, requiredEscort = d, escortRatio = h)
        }
        val effectiveRate = rate(settings, e, cargoSpace, ly, disrupted, knownHostileThreat)
        val premium = (insuredValue * effectiveRate.toDouble()).roundToLong().coerceAtLeast(0L)
        return Quote(premium = premium, rate = effectiveRate, risk = r, effectiveDp = e, requiredEscort = d, escortRatio = h)
    }

    /** Computes rounded insurance premium in credits; always `0L` in Extended Mode. */
    fun quote(
        extendedMode: Boolean,
        settings: InsuranceSettings,
        insuredValue: Double,
        effectiveDp: Float,
        cargoSpace: Float,
        ly: Float,
        disrupted: Boolean,
        knownHostileThreat: Boolean,
    ): Long = quoteDetail(extendedMode, settings, insuredValue, effectiveDp, cargoSpace, ly, disrupted, knownHostileThreat).premium

    /** Reroute surcharge: charges only the positive excess above the highest already-paid exposure. */
    fun incrementalPremium(newQuote: Long, alreadyPaid: Long): Long =
        max(0L, newQuote - max(0L, alreadyPaid))

    /** Caps a single unique item's replacement valuation at [UNIQUE_ITEM_VALUE_CAP]. */
    fun capItemUnitValue(unitValue: Double): Double {
        if (!unitValue.isFinite() || unitValue <= 0.0) return 0.0
        return min(unitValue, UNIQUE_ITEM_VALUE_CAP)
    }
}
