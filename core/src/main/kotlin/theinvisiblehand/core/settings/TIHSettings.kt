package theinvisiblehand.core.settings

import theinvisiblehand.core.settings.SettingDefs as D

/** Route search and scoring parameters. */
data class SearchSettings(
    val minProfitPerDay: Float,
    /** Net profit a leg must make for each day it takes, as a share of its purchase cost: prices drift while the cargo is under way. */
    val minMarginPerDay: Float,
    val creditsUsageFraction: Float,
    val maxSourcesPerCommodity: Int,
    val maxDestsPerCommodity: Int,
    val quantityQuadratic: Int,
    val quantityLinear: Int,
    val excessBonusMax: Float,
    val deficitBonusMax: Float,
    val disruptionBonus: Float,
    val uncertaintyPenaltyPerDay: Float,
    val commodityBlacklist: Set<String>,
    val marketBlacklist: Set<String>,
    val tradeFuel: Boolean,
    /** Only buy where there is excess and sell where there is a shortage, as v1 did. */
    val imbalancesOnly: Boolean,
    /** Net profit a leg must make, as a share of its purchase cost, when it trades beyond excess or shortage. */
    val priceTradeMinMargin: Float,
)

data class PlanningSettings(
    val lookaheadDepth: Int,
    val beamWidth: Int,
    val candidatesPerHop: Int,
    val futureDiscountPerHop: Float,
)

data class CoordinationSettings(
    val enabled: Boolean,
    val replanCooldownDays: Float,
    val planningSlotSpacingDays: Float,
)

data class IdleSettings(
    val relocationEnabled: Boolean,
    val relocateAfterDays: Float,
    val relocationRadiusLy: Float,
)

data class NotificationSettings(
    val buy: Boolean,
    /** Announce each fleet's first purchase after auto-trade starts, even when [buy] is off. */
    val firstPurchase: Boolean,
    /** Days between summary reports; 0 turns them off. */
    val summaryDays: Float,
    val sell: Boolean,
    val offload: Boolean,
    val idle: Boolean,
    val relocation: Boolean,
    val dispatch: Boolean,
    val procurement: Boolean,
    val transfer: Boolean,
)

/** Three-state rule switch: follows Extended Mode by default (`auto`), or forces `on`/`off`. */
enum class ModeRule(val wire: String) {
    AUTO("auto"),
    ON("on"),
    OFF("off");

    fun isEnabled(extendedMode: Boolean): Boolean = when (this) {
        AUTO -> extendedMode
        ON -> true
        OFF -> false
    }

    companion object {
        fun parse(raw: String): ModeRule = when (raw.trim().lowercase()) {
            "on", "true" -> ON
            "off", "false" -> OFF
            else -> AUTO
        }
    }
}

data class ProcurementSettings(
    /** A task group skips goods whose price rose more than this share above the price it planned with. */
    val priceTolerance: Float,
    /** Credits a day of travel counts as when the planner weighs a cheaper market against a nearer one. */
    val detourCostPerDay: Float,
    /** Days a rare-item channel snapshot stays marked fresh when rare intel gating is active. */
    val intelFreshDays: Float = 7f,
    /** Days between player-wide rotating wishlist contact polls (up to 5 channels per poll). */
    val wishIntervalDays: Float = 3f,
    /** Default expiration window (days) for newly created procurement wishes. */
    val wishExpiryDays: Float = 30f,
    /** Whether rare procurement uses port snapshots + finite wishlists (`auto` = Extended Mode only). */
    val rareIntelGating: ModeRule = ModeRule.AUTO,
)

data class DispatchSettings(
    val maxActive: Int,
    val protectedCommodities: Set<String>,
    /** Days after booking a dispatch before the ability can be used again; 0 turns the cooldown off. */
    val cooldownDays: Float,
    /** A cache goes on an uncolonized planet or an asteroid; otherwise the cargo is dropped where the fleet is. */
    val requireCacheSite: Boolean,
    /** No fleet but the player's own may see the player build a cache. */
    val requireUnseen: Boolean,
    /** Fixed heavy machinery and base supplies every cache uses up; see [theinvisiblehand.core.dispatch.CacheCost]. */
    val cacheMachinery: Int,
    val cacheSupplies: Int,
    /** Metals and extra supplies at 1,000 cargo space, scaled by the square root of cargo space. */
    val cacheMetalsPer1000: Int,
    val cacheSuppliesPer1000: Int,
    /** Days until salvagers empty a cache or a drop no carrier collected; 0 keeps it for good. */
    val cacheLifetimeDays: Float,
    /** Share of the sale proceeds a hired courier keeps, 0 to 1. */
    val courierFeeRate: Float,
    /** Credits a hired courier charges per unit of cargo and light-year to the storage. */
    val courierStoreFeePerUnitLy: Float,
    /** Freighter fleet points of a hired courier, which set its cargo space. */
    val courierFreighterPoints: Int,
    /** Task groups that are auto-trading may carry dispatches; they resume trading afterwards. */
    val useTradingTaskGroups: Boolean,
    /** Combat escort fleet points attached to couriers in Extended Mode (0 in normal mode). */
    val courierEscortFP: Int = 20,
    /** Days until salvagers empty a cache in Extended Mode; 0 keeps it for good. */
    val extendedCacheLifetimeDays: Float = 60f,
    /** Days a carrier waits with the player in normal mode after first rendezvous before returning to storage. */
    val handoverFollowDays: Float = 7f,
    /** Days a carrier waits with the player in Extended Mode after first rendezvous before returning to storage. */
    val extendedHandoverFollowDays: Float = 3f,
    /** Multiplier on remote player-handover dispatch fees. */
    val handoverFeeMult: Float = 1f,
    /** Multiplier on offline comm-relay command delivery delays. */
    val offlineDelayMult: Float = 1f,
    /** Fuel reserve percentage kept for outbound/return travel on Extended Mode remote fuel handovers. */
    val fuelReservePercent: Float = 20f,
)

data class BehaviorSettings(
    /** Trade fleets pay the open market's tariff on purchases and sales, as the player does. */
    val payTariffs: Boolean,
    val cacheRefreshDays: Float,
    val travelCacheMaxEntries: Int,
    val historyMaxSize: Int,
    val historyDisplayCount: Int,
    val arrivalDistance: Float,
    val taskTimeLimitDays: Float,
)

data class BudgetSettings(
    /** Fixed minimum cash balance auto-trading refuses to spend. */
    val cashReserveCredits: Float,
    /** Lock a snapshot of half a month's estimated task-group upkeep as a reserve floor (never shrinks per trade). */
    val reserveHalfMonthUpkeep: Boolean,
    /** Isolate direct trading profit XP on verified vanilla/LTV submarket plugins while keeping full trade reputation. */
    val suppressAutoTradeXP: Boolean,
)

/** Normal-mode route insurance parameters (inactive while fleets run unshielded). */
data class InsuranceSettings(
    val baseRate: Float,
    val riskRate: Float,
    val escortDiscount: Float,
)

/** Configurable mode-dependent balance rules (`auto` follows Extended Mode, `on`/`off` overrides). */
data class BalanceSettings(
    val unshieldedFleets: ModeRule = ModeRule.AUTO,
    val networkOperatingFee: ModeRule = ModeRule.AUTO,
)

/** Typed, cross-validated view of a [SettingsSnapshot]. */
data class TIHSettings(
    val search: SearchSettings,
    val planning: PlanningSettings,
    val coordination: CoordinationSettings,
    val idle: IdleSettings,
    val notifications: NotificationSettings,
    val dispatch: DispatchSettings,
    val procurement: ProcurementSettings,
    val behavior: BehaviorSettings,
    val budget: BudgetSettings = BudgetSettings(
        cashReserveCredits = 0f,
        reserveHalfMonthUpkeep = true,
        suppressAutoTradeXP = true,
    ),
    val insurance: InsuranceSettings = InsuranceSettings(
        baseRate = 0.005f,
        riskRate = 0.045f,
        escortDiscount = 0.65f,
    ),
    val balance: BalanceSettings = BalanceSettings(),
) {
    companion object {
        val DEFAULTS: TIHSettings = from(SettingsSnapshot.DEFAULTS)

        fun from(s: SettingsSnapshot): TIHSettings {
            val historyMax = s[D.HISTORY_MAX_SIZE]
            return TIHSettings(
                search = SearchSettings(
                    minProfitPerDay = s[D.MIN_PROFIT_PER_DAY].toFloat(),
                    minMarginPerDay = (s[D.MIN_MARGIN_PER_DAY_PERCENT] / 100.0).toFloat(),
                    creditsUsageFraction = (s[D.MAX_CREDITS_USAGE_PERCENT] / 100.0).toFloat(),
                    maxSourcesPerCommodity = s[D.ROUTE_MAX_SOURCES],
                    maxDestsPerCommodity = s[D.ROUTE_MAX_DESTS],
                    quantityQuadratic = s[D.QUANTITY_QUADRATIC],
                    quantityLinear = s[D.QUANTITY_LINEAR],
                    excessBonusMax = s[D.EXCESS_BONUS_MAX].toFloat(),
                    deficitBonusMax = s[D.DEFICIT_BONUS_MAX].toFloat(),
                    disruptionBonus = s[D.DISRUPTION_BONUS].toFloat(),
                    uncertaintyPenaltyPerDay = s[D.UNCERTAINTY_PENALTY_PER_DAY].toFloat(),
                    commodityBlacklist = s[D.COMMODITY_BLACKLIST].toSet(),
                    marketBlacklist = s[D.MARKET_BLACKLIST].toSet(),
                    tradeFuel = s[D.TRADE_FUEL],
                    imbalancesOnly = s[D.IMBALANCES_ONLY],
                    priceTradeMinMargin = s[D.PRICE_TRADE_MIN_MARGIN].toFloat(),
                ),
                planning = PlanningSettings(
                    lookaheadDepth = s[D.LOOKAHEAD_DEPTH],
                    beamWidth = s[D.BEAM_WIDTH],
                    candidatesPerHop = s[D.CANDIDATES_PER_HOP],
                    futureDiscountPerHop = s[D.FUTURE_DISCOUNT_PER_HOP].toFloat(),
                ),
                coordination = CoordinationSettings(
                    enabled = s[D.COORDINATION_ENABLED],
                    replanCooldownDays = s[D.REPLAN_COOLDOWN_DAYS].toFloat(),
                    planningSlotSpacingDays = s[D.PLANNING_SLOT_SPACING_DAYS].toFloat(),
                ),
                idle = IdleSettings(
                    relocationEnabled = s[D.RELOCATION_ENABLED],
                    relocateAfterDays = s[D.RELOCATE_AFTER_DAYS].toFloat(),
                    relocationRadiusLy = s[D.RELOCATION_RADIUS_LY].toFloat(),
                ),
                notifications = NotificationSettings(
                    buy = s[D.NOTIFY_BUY],
                    firstPurchase = s[D.NOTIFY_FIRST_PURCHASE],
                    summaryDays = s[D.SUMMARY_DAYS].toFloat(),
                    sell = s[D.NOTIFY_SELL],
                    offload = s[D.NOTIFY_OFFLOAD],
                    idle = s[D.NOTIFY_IDLE],
                    relocation = s[D.NOTIFY_RELOCATION],
                    dispatch = s[D.NOTIFY_DISPATCH],
                    procurement = s[D.NOTIFY_PROCUREMENT],
                    transfer = s[D.NOTIFY_TRANSFER],
                ),
                dispatch = DispatchSettings(
                    maxActive = s[D.DISPATCH_MAX_ACTIVE],
                    protectedCommodities = s[D.DISPATCH_PROTECTED_COMMODITIES].toSet(),
                    cooldownDays = s[D.DISPATCH_COOLDOWN_DAYS].toFloat(),
                    requireCacheSite = s[D.DISPATCH_REQUIRE_CACHE_SITE],
                    requireUnseen = s[D.DISPATCH_REQUIRE_UNSEEN],
                    cacheMachinery = s[D.DISPATCH_CACHE_MACHINERY],
                    cacheSupplies = s[D.DISPATCH_CACHE_SUPPLIES],
                    cacheMetalsPer1000 = s[D.DISPATCH_CACHE_METALS_PER_1000],
                    cacheSuppliesPer1000 = s[D.DISPATCH_CACHE_SUPPLIES_PER_1000],
                    cacheLifetimeDays = s[D.DISPATCH_CACHE_LIFETIME_DAYS].toFloat(),
                    courierFeeRate = (s[D.DISPATCH_COURIER_FEE_PERCENT] / 100.0).toFloat(),
                    courierStoreFeePerUnitLy = s[D.DISPATCH_COURIER_STORE_FEE].toFloat(),
                    courierFreighterPoints = s[D.DISPATCH_COURIER_FREIGHTER_POINTS],
                    useTradingTaskGroups = s[D.DISPATCH_USE_TRADING_GROUPS],
                    courierEscortFP = s[D.DISPATCH_COURIER_ESCORT_FP],
                    extendedCacheLifetimeDays = s[D.DISPATCH_EXTENDED_CACHE_LIFETIME_DAYS].toFloat(),
                    handoverFollowDays = s[D.DISPATCH_HANDOVER_FOLLOW_DAYS].toFloat(),
                    extendedHandoverFollowDays = s[D.DISPATCH_EXTENDED_HANDOVER_FOLLOW_DAYS].toFloat(),
                    handoverFeeMult = s[D.DISPATCH_HANDOVER_FEE_MULT].toFloat(),
                    offlineDelayMult = s[D.DISPATCH_OFFLINE_DELAY_MULT].toFloat(),
                    fuelReservePercent = s[D.DISPATCH_FUEL_RESERVE_PERCENT].toFloat(),
                ),
                procurement = ProcurementSettings(
                    priceTolerance = (s[D.PROCUREMENT_PRICE_TOLERANCE_PERCENT] / 100.0).toFloat(),
                    detourCostPerDay = s[D.PROCUREMENT_DETOUR_COST_PER_DAY].toFloat(),
                    intelFreshDays = s[D.PROCUREMENT_INTEL_FRESH_DAYS].toFloat(),
                    wishIntervalDays = s[D.PROCUREMENT_WISH_INTERVAL_DAYS].toFloat(),
                    wishExpiryDays = s[D.PROCUREMENT_WISH_EXPIRY_DAYS].toFloat(),
                    rareIntelGating = ModeRule.parse(s[D.PROCUREMENT_RARE_INTEL_GATING]),
                ),
                behavior = BehaviorSettings(
                    payTariffs = s[D.PAY_TARIFFS],
                    cacheRefreshDays = s[D.CACHE_REFRESH_DAYS].toFloat(),
                    travelCacheMaxEntries = s[D.TRAVEL_CACHE_MAX_ENTRIES],
                    historyMaxSize = historyMax,
                    historyDisplayCount = minOf(s[D.HISTORY_DISPLAY_COUNT], historyMax),
                    arrivalDistance = s[D.ARRIVAL_DISTANCE].toFloat(),
                    taskTimeLimitDays = s[D.TASK_TIME_LIMIT].toFloat(),
                ),
                budget = BudgetSettings(
                    cashReserveCredits = s[D.CASH_RESERVE_CREDITS].toFloat(),
                    reserveHalfMonthUpkeep = s[D.RESERVE_HALF_MONTH_UPKEEP],
                    suppressAutoTradeXP = s[D.SUPPRESS_AUTO_TRADE_XP],
                ),
                insurance = InsuranceSettings(
                    baseRate = (s[D.INSURANCE_BASE_PERCENT] / 100.0).toFloat(),
                    riskRate = (s[D.INSURANCE_RISK_PERCENT] / 100.0).toFloat(),
                    escortDiscount = (s[D.INSURANCE_ESCORT_DISCOUNT_PERCENT] / 100.0).toFloat(),
                ),
                balance = BalanceSettings(
                    unshieldedFleets = ModeRule.parse(s[D.BALANCE_UNSHIELDED_FLEETS]),
                    networkOperatingFee = ModeRule.parse(s[D.BALANCE_NETWORK_OPERATING_FEE]),
                ),
            )
        }
    }
}
