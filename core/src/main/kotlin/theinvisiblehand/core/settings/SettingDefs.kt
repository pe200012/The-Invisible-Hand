package theinvisiblehand.core.settings

import theinvisiblehand.core.settings.SettingTab.ADVANCED
import theinvisiblehand.core.settings.SettingTab.DISPATCH
import theinvisiblehand.core.settings.SettingTab.GENERAL
import theinvisiblehand.core.settings.SettingTab.NOTIFICATIONS
import theinvisiblehand.core.settings.SettingTab.PROCUREMENT

/**
 * Every setting the mod reads. The JSON file, the LunaLib menu, validation and the
 * defaults test are all driven by [ALL]; add a setting here and nowhere else.
 */
object SettingDefs {
    private val MODE_RULE_CHOICES = listOf("auto", "on", "off")

    // --- General -------------------------------------------------------------------------------
    val MIN_PROFIT_PER_DAY = DoubleSetting("minProfitPerDay", 100.0, 0.0, 100_000.0, GENERAL)
    val MIN_MARGIN_PER_DAY_PERCENT = DoubleSetting("minMarginPerDayPercent", 1.0, 0.0, 100.0, GENERAL)
    val MAX_CREDITS_USAGE_PERCENT = DoubleSetting("maxCreditsUsagePercent", 100.0, 0.0, 100.0, GENERAL)
    val CASH_RESERVE_CREDITS = DoubleSetting("cashReserveCredits", 0.0, 0.0, 100_000_000.0, GENERAL)
    val RESERVE_HALF_MONTH_UPKEEP = BooleanSetting("reserveHalfMonthUpkeep", true, GENERAL)
    val SUPPRESS_AUTO_TRADE_XP = BooleanSetting("suppressAutoTradeXP", true, GENERAL)
    val COORDINATION_ENABLED = BooleanSetting("multiFleetCoordinationEnabled", true, GENERAL)
    val PAY_TARIFFS = BooleanSetting("payTariffs", true, GENERAL)
    val RELOCATION_ENABLED = BooleanSetting("idle.relocationEnabled", true, GENERAL)
    val RELOCATE_AFTER_DAYS = DoubleSetting("idle.relocateAfterDays", 10.0, 1.0, 365.0, GENERAL)

    // --- Notifications -------------------------------------------------------------------------
    val NOTIFY_BUY = BooleanSetting("notifications.buy", false, NOTIFICATIONS, "tih_notifyBuy")
    val NOTIFY_SELL = BooleanSetting("notifications.sell", true, NOTIFICATIONS, "tih_notifySell")
    val NOTIFY_OFFLOAD = BooleanSetting("notifications.offload", true, NOTIFICATIONS, "tih_notifyOffload")
    val NOTIFY_IDLE = BooleanSetting("notifications.idle", true, NOTIFICATIONS, "tih_notifyIdle")
    val NOTIFY_RELOCATION = BooleanSetting("notifications.relocation", true, NOTIFICATIONS, "tih_notifyRelocation")
    val NOTIFY_DISPATCH = BooleanSetting("notifications.dispatch", true, NOTIFICATIONS, "tih_notifyDispatch")
    val NOTIFY_PROCUREMENT = BooleanSetting("notifications.procurement", true, NOTIFICATIONS)
    val NOTIFY_TRANSFER = BooleanSetting("notifications.transfer", true, NOTIFICATIONS)
    val NOTIFY_FIRST_PURCHASE = BooleanSetting("notifications.firstPurchase", true, NOTIFICATIONS, "tih_notifyFirstPurchase")
    val SUMMARY_DAYS = DoubleSetting("notifications.summaryDays", 7.0, 0.0, 90.0, NOTIFICATIONS, "tih_notifySummaryDays")

    // --- Loot dispatch -------------------------------------------------------------------------
    val DISPATCH_MAX_ACTIVE = IntSetting("dispatch.maxActive", 2, 1, 10, DISPATCH, "tih_dispatchMaxActive")
    val DISPATCH_PROTECTED_COMMODITIES = IdListSetting(
        "dispatch.protectedCommodities",
        listOf("alpha_core", "beta_core", "gamma_core"),
        DISPATCH,
        "tih_dispatchProtectedCommodities",
    )
    val DISPATCH_COOLDOWN_DAYS = DoubleSetting("dispatch.cooldownDays", 7.0, 0.0, 365.0, DISPATCH)
    val DISPATCH_REQUIRE_CACHE_SITE = BooleanSetting("dispatch.requireCacheSite", true, DISPATCH)
    val DISPATCH_REQUIRE_UNSEEN = BooleanSetting("dispatch.requireUnseen", true, DISPATCH)
    val DISPATCH_CACHE_MACHINERY = IntSetting("dispatch.cacheMachinery", 15, 0, 1000, DISPATCH)
    val DISPATCH_CACHE_SUPPLIES = IntSetting("dispatch.cacheSupplies", 15, 0, 1000, DISPATCH)
    val DISPATCH_CACHE_METALS_PER_1000 = IntSetting("dispatch.cacheMetalsPer1000", 30, 0, 1000, DISPATCH)
    val DISPATCH_CACHE_SUPPLIES_PER_1000 = IntSetting("dispatch.cacheSuppliesPer1000", 25, 0, 1000, DISPATCH)
    val DISPATCH_CACHE_LIFETIME_DAYS = DoubleSetting("dispatch.cacheLifetimeDays", 120.0, 0.0, 3650.0, DISPATCH)
    val DISPATCH_EXTENDED_CACHE_LIFETIME_DAYS = DoubleSetting("dispatch.extendedCacheLifetimeDays", 60.0, 0.0, 3650.0, DISPATCH)
    val DISPATCH_HANDOVER_FOLLOW_DAYS = DoubleSetting("dispatch.handoverFollowDays", 7.0, 1.0, 60.0, DISPATCH)
    val DISPATCH_EXTENDED_HANDOVER_FOLLOW_DAYS = DoubleSetting("dispatch.extendedHandoverFollowDays", 3.0, 1.0, 60.0, DISPATCH)
    val DISPATCH_HANDOVER_FEE_MULT = DoubleSetting("dispatch.handoverFeeMult", 1.0, 0.0, 5.0, DISPATCH)
    val DISPATCH_OFFLINE_DELAY_MULT = DoubleSetting("dispatch.offlineDelayMult", 1.0, 0.0, 5.0, DISPATCH)
    val DISPATCH_FUEL_RESERVE_PERCENT = DoubleSetting("dispatch.fuelReservePercent", 20.0, 0.0, 50.0, DISPATCH)
    val DISPATCH_COURIER_FEE_PERCENT = DoubleSetting("dispatch.courierFeePercent", 15.0, 0.0, 100.0, DISPATCH)
    val DISPATCH_COURIER_STORE_FEE = DoubleSetting("dispatch.courierStoreFeePerUnitLy", 0.25, 0.0, 100.0, DISPATCH)
    val DISPATCH_COURIER_FREIGHTER_POINTS = IntSetting("dispatch.courierFreighterPoints", 40, 5, 300, DISPATCH)
    val DISPATCH_COURIER_ESCORT_FP = IntSetting("dispatch.courierEscortFP", 20, 0, 150, DISPATCH)
    val DISPATCH_USE_TRADING_GROUPS = BooleanSetting("dispatch.useTradingTaskGroups", true, DISPATCH)

    // --- Procurement ---------------------------------------------------------------------------
    val PROCUREMENT_PRICE_TOLERANCE_PERCENT = DoubleSetting("procurement.priceTolerancePercent", 10.0, 0.0, 1000.0, PROCUREMENT)
    val PROCUREMENT_DETOUR_COST_PER_DAY = DoubleSetting("procurement.detourCostPerDay", 1000.0, 0.0, 1_000_000.0, PROCUREMENT)
    val PROCUREMENT_RARE_INTEL_GATING = ChoiceSetting("procurement.rareIntelGating", "auto", MODE_RULE_CHOICES, PROCUREMENT)
    val PROCUREMENT_INTEL_FRESH_DAYS = DoubleSetting("procurement.intelFreshDays", 7.0, 1.0, 90.0, PROCUREMENT)
    val PROCUREMENT_WISH_INTERVAL_DAYS = DoubleSetting("procurement.wishIntervalDays", 3.0, 1.0, 30.0, PROCUREMENT)
    val PROCUREMENT_WISH_EXPIRY_DAYS = DoubleSetting("procurement.wishExpiryDays", 30.0, 3.0, 180.0, PROCUREMENT)

    // --- Advanced: route search ----------------------------------------------------------------
    val CACHE_REFRESH_DAYS = DoubleSetting("cacheRefreshDays", 1.0, 0.05, 30.0, ADVANCED)
    val ROUTE_MAX_SOURCES = IntSetting("routeSearchMaxSourcesPerCommodity", 8, 1, 50, ADVANCED)
    val ROUTE_MAX_DESTS = IntSetting("routeSearchMaxDestsPerCommodity", 8, 1, 50, ADVANCED)
    val TRAVEL_CACHE_MAX_ENTRIES = IntSetting("travelCacheMaxEntries", 5000, 0, 100_000, ADVANCED)
    val COMMODITY_BLACKLIST = IdListSetting("commodityBlacklist", emptyList(), ADVANCED)
    val MARKET_BLACKLIST = IdListSetting("marketBlacklist", emptyList(), ADVANCED)
    val TRADE_FUEL = BooleanSetting("tradeFuel", true, ADVANCED)
    val IMBALANCES_ONLY = BooleanSetting("tradeOnlyImbalances", false, ADVANCED)
    val PRICE_TRADE_MIN_MARGIN = DoubleSetting("priceTradeMinMargin", 0.1, 0.0, 1.0, ADVANCED)
    val RELOCATION_RADIUS_LY = DoubleSetting("idle.relocationRadiusLy", 10.0, 1.0, 100.0, ADVANCED)

    // --- Advanced: multi-hop planning ----------------------------------------------------------
    val LOOKAHEAD_DEPTH = IntSetting("multiHopLookaheadDepth", 2, 1, 3, ADVANCED)
    val BEAM_WIDTH = IntSetting("multiHopBeamWidth", 5, 1, 20, ADVANCED)
    val CANDIDATES_PER_HOP = IntSetting("multiHopCandidatesPerHop", 5, 1, 20, ADVANCED)
    val FUTURE_DISCOUNT_PER_HOP = DoubleSetting("multiHopFutureDiscountPerHop", 0.85, 0.0, 1.0, ADVANCED)
    val UNCERTAINTY_PENALTY_PER_DAY = DoubleSetting("multiHopUncertaintyPenaltyPerDay", 0.03, 0.0, 1.0, ADVANCED)

    // --- Advanced: multi-fleet coordination ----------------------------------------------------
    val REPLAN_COOLDOWN_DAYS = DoubleSetting("multiFleetReplanCooldownDays", 0.5, 0.0, 30.0, ADVANCED)
    val PLANNING_SLOT_SPACING_DAYS = DoubleSetting("multiFleetPlanningSlotSpacingDays", 0.1, 0.0, 10.0, ADVANCED)

    // --- Advanced: quantity and scoring --------------------------------------------------------
    val QUANTITY_QUADRATIC = IntSetting("quantityScaling.quadratic", 200, 0, 100_000, ADVANCED, "tih_quantityScalingQuadratic")
    val QUANTITY_LINEAR = IntSetting("quantityScaling.linear", 100, 0, 100_000, ADVANCED, "tih_quantityScalingLinear")
    val EXCESS_BONUS_MAX = DoubleSetting("economyScoring.excessBonusMax", 0.05, 0.0, 2.0, ADVANCED)
    val DEFICIT_BONUS_MAX = DoubleSetting("economyScoring.deficitBonusMax", 0.075, 0.0, 2.0, ADVANCED)
    val DISRUPTION_BONUS = DoubleSetting("economyScoring.disruptionBonus", 0.2, 0.0, 2.0, ADVANCED)

    // --- Advanced: route insurance & mode balance overrides ------------------------------------
    val INSURANCE_BASE_PERCENT = DoubleSetting("insurance.basePercent", 0.5, 0.0, 15.0, ADVANCED)
    val INSURANCE_RISK_PERCENT = DoubleSetting("insurance.riskPercent", 4.5, 0.0, 15.0, ADVANCED)
    val INSURANCE_ESCORT_DISCOUNT_PERCENT = DoubleSetting("insurance.escortDiscountPercent", 65.0, 0.0, 90.0, ADVANCED)
    val BALANCE_UNSHIELDED_FLEETS = ChoiceSetting("balance.unshieldedFleets", "auto", MODE_RULE_CHOICES, ADVANCED)
    val BALANCE_NETWORK_OPERATING_FEE = ChoiceSetting("balance.networkOperatingFee", "auto", MODE_RULE_CHOICES, ADVANCED)

    // --- Advanced: history and fleet behaviour -------------------------------------------------
    val HISTORY_MAX_SIZE = IntSetting("history.maxSize", 50, 1, 1000, ADVANCED, "tih_maxHistorySize")
    val HISTORY_DISPLAY_COUNT = IntSetting("history.displayCount", 10, 1, 100, ADVANCED, "tih_displayHistoryCount")
    val ARRIVAL_DISTANCE = DoubleSetting("fleetBehavior.arrivalDistance", 300.0, 50.0, 5000.0, ADVANCED)
    val TASK_TIME_LIMIT = DoubleSetting("fleetBehavior.taskTimeLimit", 999_999.0, 1.0, 10_000_000.0, ADVANCED)

    val ALL: List<SettingDef<*>> = listOf(
        MIN_PROFIT_PER_DAY, MIN_MARGIN_PER_DAY_PERCENT, MAX_CREDITS_USAGE_PERCENT,
        CASH_RESERVE_CREDITS, RESERVE_HALF_MONTH_UPKEEP, SUPPRESS_AUTO_TRADE_XP,
        COORDINATION_ENABLED, PAY_TARIFFS, RELOCATION_ENABLED,
        RELOCATE_AFTER_DAYS,
        NOTIFY_BUY, NOTIFY_SELL, NOTIFY_OFFLOAD, NOTIFY_IDLE, NOTIFY_RELOCATION, NOTIFY_DISPATCH,
        NOTIFY_PROCUREMENT, NOTIFY_TRANSFER, NOTIFY_FIRST_PURCHASE, SUMMARY_DAYS,
        DISPATCH_MAX_ACTIVE, DISPATCH_PROTECTED_COMMODITIES, DISPATCH_COOLDOWN_DAYS,
        DISPATCH_REQUIRE_CACHE_SITE, DISPATCH_REQUIRE_UNSEEN, DISPATCH_CACHE_MACHINERY, DISPATCH_CACHE_SUPPLIES,
        DISPATCH_CACHE_METALS_PER_1000, DISPATCH_CACHE_SUPPLIES_PER_1000, DISPATCH_CACHE_LIFETIME_DAYS,
        DISPATCH_EXTENDED_CACHE_LIFETIME_DAYS, DISPATCH_HANDOVER_FOLLOW_DAYS, DISPATCH_EXTENDED_HANDOVER_FOLLOW_DAYS,
        DISPATCH_HANDOVER_FEE_MULT, DISPATCH_OFFLINE_DELAY_MULT, DISPATCH_FUEL_RESERVE_PERCENT,
        DISPATCH_COURIER_FEE_PERCENT, DISPATCH_COURIER_STORE_FEE, DISPATCH_COURIER_FREIGHTER_POINTS,
        DISPATCH_COURIER_ESCORT_FP, DISPATCH_USE_TRADING_GROUPS,
        PROCUREMENT_PRICE_TOLERANCE_PERCENT,
        PROCUREMENT_DETOUR_COST_PER_DAY,
        PROCUREMENT_RARE_INTEL_GATING,
        PROCUREMENT_INTEL_FRESH_DAYS,
        PROCUREMENT_WISH_INTERVAL_DAYS,
        PROCUREMENT_WISH_EXPIRY_DAYS,
        CACHE_REFRESH_DAYS, ROUTE_MAX_SOURCES, ROUTE_MAX_DESTS, TRAVEL_CACHE_MAX_ENTRIES,
        COMMODITY_BLACKLIST, MARKET_BLACKLIST, TRADE_FUEL, IMBALANCES_ONLY, PRICE_TRADE_MIN_MARGIN, RELOCATION_RADIUS_LY,
        LOOKAHEAD_DEPTH, BEAM_WIDTH, CANDIDATES_PER_HOP, FUTURE_DISCOUNT_PER_HOP, UNCERTAINTY_PENALTY_PER_DAY,
        REPLAN_COOLDOWN_DAYS, PLANNING_SLOT_SPACING_DAYS,
        QUANTITY_QUADRATIC, QUANTITY_LINEAR, EXCESS_BONUS_MAX, DEFICIT_BONUS_MAX, DISRUPTION_BONUS,
        INSURANCE_BASE_PERCENT, INSURANCE_RISK_PERCENT, INSURANCE_ESCORT_DISCOUNT_PERCENT,
        BALANCE_UNSHIELDED_FLEETS, BALANCE_NETWORK_OPERATING_FEE,
        HISTORY_MAX_SIZE, HISTORY_DISPLAY_COUNT, ARRIVAL_DISTANCE, TASK_TIME_LIMIT,
    )
}
