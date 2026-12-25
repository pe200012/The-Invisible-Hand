package theinvisiblehand.game

import com.fs.starfarer.api.Global
import theinvisiblehand.config.ModSettings

/**
 * Effective balance-rule policy resolving configurable `auto / on / off` switches against the
 * campaign's live [GameMode.isExtended] state.
 */
object BalancePolicy {
    internal const val FALLBACK_OPERATING_FEE_THRESHOLD = 200_000.0
    internal const val FALLBACK_OPERATING_FEE_EXPONENT = 2.0

    /**
     * True when logistics and trade fleets fly without artificial anti-engagement flags (and pay 0
     * normal-mode route insurance; couriers hire combat escorts instead).
     */
    fun unshieldedFleets(): Boolean =
        ModSettings.current.balance.unshieldedFleets.isEnabled(GameMode.isExtended())

    /** True when the standalone monthly auto-trade network operating fee is enabled. */
    fun networkOperatingFee(): Boolean =
        ModSettings.current.balance.networkOperatingFee.isEnabled(GameMode.isExtended())

    /** True when rare procurement items are gated behind port snapshots and finite wishlists. */
    fun rareIntelGating(): Boolean =
        ModSettings.current.procurement.rareIntelGating.isEnabled(GameMode.isExtended())

    /**
     * Resolves `(threshold, exponent)` for the standalone network operating fee:
     * - When disabled, returns `(0.0, 0.0)`.
     * - Under Extended Mode, reads `ext_corruptionThreshold` / `ext_corruptionExponent` directly
     *   (disabling the fee if the game config leaves them invalid or non-positive).
     * - When explicitly forced `on` outside Extended Mode, reads those keys if present and valid,
     *   otherwise falls back to the standard 200k / exponent 2.0 curve.
     */
    fun operatingFeeParams(): Pair<Double, Double> {
        if (!networkOperatingFee()) return 0.0 to 0.0
        if (GameMode.isExtended()) {
            return GameMode.corruptionThreshold().toDouble() to GameMode.corruptionExponent().toDouble()
        }
        val settings = runCatching { Global.getSettings() }.getOrNull()
        val threshold = readPositiveFloatOrFallback(settings, "ext_corruptionThreshold", FALLBACK_OPERATING_FEE_THRESHOLD)
        val exponent = readPositiveFloatOrFallback(settings, "ext_corruptionExponent", FALLBACK_OPERATING_FEE_EXPONENT)
        return threshold to exponent
    }

    private fun readPositiveFloatOrFallback(settings: com.fs.starfarer.api.SettingsAPI?, key: String, fallback: Double): Double {
        if (settings == null) return fallback
        return try {
            val raw = settings.getFloat(key).toDouble()
            if (raw.isFinite() && raw > 0.0) raw else fallback
        } catch (_: RuntimeException) {
            fallback
        }
    }
}
