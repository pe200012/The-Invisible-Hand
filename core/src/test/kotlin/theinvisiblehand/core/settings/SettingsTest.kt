package theinvisiblehand.core.settings

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SettingsTest {

    private fun source(vararg values: Pair<String, Any?>) = SettingsSource { mapOf(*values)[it] }

    @Test
    fun `earlier sources win and wrong types fall through`() {
        val luna = source("minProfitPerDay" to 50.0, "multiHopBeamWidth" to "not a number")
        val json = source("minProfitPerDay" to 80, "multiHopBeamWidth" to 7)

        val s = SettingsSnapshot.resolve(luna, json)

        assertEquals(50.0, s[SettingDefs.MIN_PROFIT_PER_DAY])
        assertEquals(7, s[SettingDefs.BEAM_WIDTH])
        assertEquals(SettingDefs.LOOKAHEAD_DEPTH.default, s[SettingDefs.LOOKAHEAD_DEPTH])
    }

    @Test
    fun `values are clamped to their bounds`() {
        val s = SettingsSnapshot.resolve(source("multiHopLookaheadDepth" to 9, "maxCreditsUsagePercent" to -5.0))

        assertEquals(3, s[SettingDefs.LOOKAHEAD_DEPTH])
        assertEquals(0.0, s[SettingDefs.MAX_CREDITS_USAGE_PERCENT])
    }

    @Test
    fun `id lists accept comma separated strings`() {
        val s = SettingsSnapshot.resolve(source("commodityBlacklist" to " drugs, organs ,,drugs"))

        assertEquals(listOf("drugs", "organs"), s[SettingDefs.COMMODITY_BLACKLIST])
    }

    @Test
    fun `cross-field rules hold in the typed view`() {
        val s = SettingsSnapshot.resolve(
            source("history.maxSize" to 5, "history.displayCount" to 20),
        )

        val typed = TIHSettings.from(s)

        assertEquals(5, typed.behavior.historyDisplayCount)
        assertEquals(0.5f, TIHSettings.from(SettingsSnapshot.resolve(source("maxCreditsUsagePercent" to 50))).search.creditsUsageFraction)
    }

    @Test
    fun `paths and LunaLib ids are unique`() {
        val all = SettingDefs.ALL
        assertEquals(all.size, all.map { it.path }.toSet().size)
        assertEquals(all.size, all.map { it.lunaId }.toSet().size)
        assertTrue(all.all { it.lunaId.startsWith("tih_") })
    }

    @Test
    fun `old impact durations do not override other fleet settings`() {
        val old = source("fleetBehavior.tradeModDuration" to 20, "fleetBehavior.arrivalDistance" to 450)
        val settings = TIHSettings.from(SettingsSnapshot.resolve(old))
        assertEquals(450f, settings.behavior.arrivalDistance)
        assertTrue(SettingDefs.ALL.none { it.lunaId == "tih_tradeModDuration" })
    }

    @Test
    fun `remaining v1 settings keep their LunaLib ids`() {
        val ids = SettingDefs.ALL.map { it.lunaId }.toSet()
        val v1 = listOf(
            "tih_minProfitPerDay", "tih_cacheRefreshDays", "tih_maxCreditsUsagePercent", "tih_multiHopLookaheadDepth",
            "tih_multiHopBeamWidth", "tih_multiHopCandidatesPerHop", "tih_multiHopFutureDiscountPerHop",
            "tih_multiHopUncertaintyPenaltyPerDay", "tih_multiFleetCoordinationEnabled", "tih_multiFleetReplanCooldownDays",
            "tih_multiFleetPlanningSlotSpacingDays", "tih_routeSearchMaxSourcesPerCommodity",
            "tih_routeSearchMaxDestsPerCommodity", "tih_travelCacheMaxEntries", "tih_quantityScalingQuadratic",
            "tih_quantityScalingLinear", "tih_excessBonusMax", "tih_deficitBonusMax", "tih_disruptionBonus",
            // The tih_resupply* settings went in v2.1.0 with the feature: task groups use no supplies or fuel.
            "tih_maxHistorySize", "tih_displayHistoryCount",
            "tih_arrivalDistance", "tih_taskTimeLimit",
        )
        assertEquals(emptyList<String>(), v1.filter { it !in ids })
    }
}
