package theinvisiblehand.core.dispatch

import theinvisiblehand.core.logistics.PendingOrderIntent
import theinvisiblehand.core.settings.DispatchSettings
import theinvisiblehand.core.time.NEVER
import java.io.Serializable
import kotlin.math.ceil
import kotlin.math.sqrt

/** What the carrier does at its destination. */
enum class DispatchMode {
    /** Sell the cargo at the market. */
    SELL,

    /** Put the cargo into the player's storage at the market. */
    STORE,
}

/** Who collects the cargo from the site. */
enum class CarrierKind {
    /** Freighters hired at the market nearest the site; they leave once they deliver. */
    COURIER,

    /** One of the player's Nexerelin special task groups; afterwards it resumes auto-trading or its previous order. */
    TASK_GROUP,
}

/**
 * Stages marked "v2.0.0" only occur in saves from that version, whose freighters met the player in person.
 * New dispatches go [TO_SITE] → [TRAVELING] and end on delivery; cargo left without a carrier waits [ORPHANED].
 */
enum class DispatchStage {
    /** v2.0.0: requested; the freighters had not appeared yet. Nothing was handed over. */
    PENDING_SPAWN,

    /** v2.0.0: flying to the player. Nothing was handed over. */
    INTERCEPTING,

    /** v2.0.0: next to the player, waiting for the dialog. Nothing was handed over. */
    AWAITING_ORDERS,

    /** Carrying the manifest to [DispatchRecord.targetMarketId], to sell or store it per [DispatchRecord.mode]. */
    TRAVELING,

    /** v2.0.0: bringing unsold cargo back to the player. Loaded saves send it to storage instead. */
    RETURNING,

    /** v2.0.0: the courier had delivered and was leaving. */
    STANDING_DOWN,

    /** The carrier flies to the cache or drop that holds the manifest. */
    TO_SITE,

    /** A cache or drop holds the manifest and no carrier is coming; the player takes it back or calls another. */
    ORPHANED,

    /** Cancelled while the carrier was in hyperspace: it drops the manifest once it is in a star system. */
    DROPPING,

    /**
     * Cargo is sealed in a local cache/drop while the player is outside comm relay range; the dispatch
     * command is queued in [DispatchRecord.pendingIntent] and charges/launches the carrier upon delivery.
     * Appended at the end so legacy [PENDING_SPAWN] cleanup stays intact.
     */
    AWAITING_DISPATCH,
}

/**
 * One loot dispatch. Persisted; PersistenceContractTest guards its fields.
 */
class DispatchRecord(
    val id: String,
    val requestedAt: Long,
) : Serializable {
    var stage: DispatchStage = DispatchStage.PENDING_SPAWN
    var mode: DispatchMode = DispatchMode.SELL
    var fleetId: String? = null
    var targetMarketId: String? = null
    var manifest: MutableList<ManifestLine> = ArrayList()
    var lastPromptAt: Long = NEVER
    var revenue: Float = 0f
    var unitsSold: Int = 0
    var soldGoodsName: String? = null
    var soldMixedGoods: Boolean = false
    var carrier: CarrierKind = CarrierKind.COURIER

    /** The cache or drop holding the manifest; null while a carrier has it aboard. */
    var siteId: String? = null

    /** When the manifest went into [siteId]; salvagers find it a set number of days later. */
    var siteSince: Long = NEVER

    /** The player was told salvagers will soon find [siteId]. */
    var expiryWarned: Boolean = false

    /** Share of the sale proceeds the carrier keeps, fixed when the trip was booked. */
    var feeRate: Float = 0f

    /** The cargo as booked, before anything was sold, stored or taken back. */
    var bookedManifest: MutableList<ManifestLine> = ArrayList()

    /** Paid to couriers up front: trip costs, freight and charges for new destinations. */
    var prepaid: Float = 0f

    /** The carriers' cut of all sales; [revenue] is what is left. */
    var feePaid: Float = 0f

    var storedUnits: Int = 0

    /** Name of the market whose storage took the cargo, kept for the ended dispatch. */
    var storedAtName: String? = null

    /** Units the player took back from a cache, a drop or the carrier. */
    var returnedUnits: Int = 0

    /** Monotonic assignment epoch paired with [id] on Nexerelin's LootHaulTask. */
    var assignmentEpoch: Int = 0

    /** Entity generation token (`groupId|fleetId|epoch`) for task-group carriers. */
    var carrierEpoch: String? = null

    /** Courier origin market id recorded at launch; used to prevent SELL->STORE freight evasion. */
    var originMarketId: String? = null

    /** Initial pickup-to-destination distance (ly) covered by the dispatch or last charged STORE freight. */
    var siteLy: Float = 0f

    /** Non-null when an external plugin failure or unrecoverable step paused automatic advancement. */
    var pausedReason: String? = null

    /** Highest normal-mode route insurance already paid for this task-group dispatch (never charged to couriers). */
    var insurancePaid: Long = 0L

    /** True when this contract runs unshielded under Extended Mode (legacy/insured contracts stay shielded). */
    var unshieldedContract: Boolean = false

    /** Combat fleet points hired as escort for an Extended Mode courier (0 in normal mode). */
    var escortFP: Int = 0

    /** Non-refundable escort hiring fee paid up front for an Extended Mode courier (0 in normal mode). */
    var escortFeePaid: Float = 0f

    /** Monotonic version for remote intent queue and local revocation. */
    var intentVersion: Int = 0

    /** Latest queued remote command while outside comm relay range. */
    var pendingIntent: PendingOrderIntent? = null

    /** Cumulative days this manifest has spent on the ground across caches/drops (never reset on re-drop). */
    var groundDaysUsed: Float = 0f

    /** Timestamp (ms) when the manifest most recently touched the ground; [NEVER] while aboard a carrier. */
    var groundSince: Long = NEVER

    /** Frozen lifetime cap (days) chosen when the site was first built; 0 means infinite once [cacheLifetimeFrozen] is true. */
    var cacheLifetimeLimit: Float = -1f

    /** True once [cacheLifetimeLimit] has been frozen; false distinguishes legacy saves whose Float defaulted to 0f. */
    var cacheLifetimeFrozen: Boolean = false

    /** Original site hyperspace coordinates (ly) used for consistent STORE freight pricing on redirects/reroutes (M17). */
    var siteHyperX: Float = 0f
    var siteHyperY: Float = 0f
    var hasSiteHyper: Boolean = false

    /** Cumulative courier storage freight actually paid for this manifest; preserved across STORE -> SELL -> STORE switches (M17). */
    var storeFreightPaid: Float = 0f

    fun manifestUnits(): Int = manifest.sumOf { it.quantity.toDouble() }.toInt()

    /** Freezes the site lifetime limit once at initial site creation; never overwrites an already-frozen limit. */
    fun freezeLifetimeLimit(extendedMode: Boolean, normalLimitDays: Float, extendedLimitDays: Float) {
        if (cacheLifetimeFrozen) return
        val raw = if (extendedMode) extendedLimitDays else normalLimitDays
        cacheLifetimeLimit = if (raw.isFinite() && raw >= 0f) raw else 0f
        cacheLifetimeFrozen = true
    }

    /**
     * One-time migration freeze for legacy sites loaded without [cacheLifetimeFrozen] (m04).
     * Freezes [cacheLifetimeLimit] to the compatible normal-mode [legacyLimitDays] without touching
     * [groundSince], [siteSince] or [groundDaysUsed]. Explicitly frozen infinite sites (`frozen=true && limit=0`)
     * stay infinite untouched.
     */
    fun migrateLegacyLifetime(legacyLimitDays: Float) {
        if (cacheLifetimeFrozen) return
        if (cacheLifetimeLimit <= 0f) {
            cacheLifetimeLimit = if (legacyLimitDays.isFinite() && legacyLimitDays >= 0f) legacyLimitDays else 0f
        }
        cacheLifetimeFrozen = true
    }

    /** Starts the ground clock when the manifest lands in a site, preserving [groundDaysUsed]. */
    fun startGroundClock(now: Long) {
        if (groundSince == NEVER || groundSince == 0L) {
            groundSince = now
        }
    }

    /** Stops the ground clock when loaded onto a carrier, accumulating elapsed ground days into [groundDaysUsed]. */
    fun pauseGroundClock(elapsedDaysSinceGround: Float) {
        if (groundSince != NEVER && groundSince != 0L) {
            if (elapsedDaysSinceGround.isFinite() && elapsedDaysSinceGround > 0f) {
                groundDaysUsed += elapsedDaysSinceGround
            }
            groundSince = NEVER
        }
    }

    /** Effective lifetime cap (days), falling back to [fallbackLimitDays] for un-frozen legacy saves. */
    fun effectiveLifetimeLimit(fallbackLimitDays: Float): Float =
        if (cacheLifetimeFrozen && cacheLifetimeLimit >= 0f) cacheLifetimeLimit else fallbackLimitDays

    /** Remaining ground days until salvagers find the manifest; null when lifetime is infinite (0). */
    fun remainingGroundDays(
        elapsedDaysSinceGround: Float,
        fallbackLimitDays: Float,
        onGround: Boolean = groundSince != NEVER && groundSince != 0L,
    ): Float? {
        val limit = effectiveLifetimeLimit(fallbackLimitDays)
        if (!limit.isFinite() || limit <= 0f) return null
        val live = if (onGround && elapsedDaysSinceGround.isFinite() && elapsedDaysSinceGround > 0f) {
            elapsedDaysSinceGround
        } else {
            0f
        }
        return (limit - (groundDaysUsed + live)).coerceAtLeast(0f)
    }

    /** Adds one sale; the goods name becomes "mixed" once two different names were sold. */
    fun recordSale(revenue: Float, units: Int, goodsName: String?) {
        this.revenue += revenue
        unitsSold += units
        when {
            goodsName == null -> soldMixedGoods = true
            soldGoodsName == null && !soldMixedGoods -> soldGoodsName = goodsName
            soldGoodsName != goodsName -> soldMixedGoods = true
        }
    }

    fun soldGoodsLabel(): String? = if (soldMixedGoods) null else soldGoodsName

    @Suppress("SENSELESS_COMPARISON")
    private fun readResolve(): Any {
        if (stage == null) stage = DispatchStage.STANDING_DOWN
        if (mode == null) mode = DispatchMode.SELL
        if (manifest == null) manifest = ArrayList()
        if (carrier == null) carrier = CarrierKind.COURIER // v2.0.0 only had couriers
        if (bookedManifest == null) bookedManifest = ArrayList()
        if (insurancePaid < 0L) insurancePaid = 0L
        if (escortFP < 0) escortFP = 0
        if (!escortFeePaid.isFinite() || escortFeePaid < 0f) escortFeePaid = 0f
        if (intentVersion < 0) intentVersion = 0
        if (!groundDaysUsed.isFinite() || groundDaysUsed < 0f) groundDaysUsed = 0f
        if (groundSince == 0L) groundSince = NEVER
        if (!cacheLifetimeFrozen) cacheLifetimeLimit = -1f
        if (!siteHyperX.isFinite()) siteHyperX = 0f
        if (!siteHyperY.isFinite()) siteHyperY = 0f
        if (!storeFreightPaid.isFinite() || storeFreightPaid < 0f) storeFreightPaid = 0f
        return this
    }

    companion object {
        private const val serialVersionUID = 1L
    }
}

/** An estimate of selling a selection at one market, shown in the dialog. */
data class MarketChoice(
    val marketId: String,
    val estimatedRevenue: Float,
    val travelCost: Float,
    val days: Float,
    /** The carrier's cut of [estimatedRevenue]. */
    val fee: Float = 0f,
) {
    val estimatedProfit: Float get() = estimatedRevenue - fee - travelCost
}

object DispatchEstimates {
    /** The supplies and fuel a carrier burns flying [days] over [ly], in credits; at least one day of supplies. */
    fun tripCost(days: Float, ly: Float, suppliesPerDay: Float, fuelPerLy: Float, supplyUnitCost: Float, fuelUnitCost: Float): Float =
        suppliesPerDay * maxOf(days, 1f) * supplyUnitCost + fuelPerLy * ly * fuelUnitCost

    /** A courier's freight charge for taking [units] of cargo [ly] light-years to a storage. */
    fun storeFee(units: Float, ly: Float, ratePerUnitLy: Float): Float = units * ly * ratePerUnitLy

    /** Additional storage freight due after offsetting already-paid [storeFreightPaid] (never negative). */
    fun storeFreightDue(units: Float, siteToTargetLy: Float, ratePerUnitLy: Float, storeFreightPaid: Float): Float =
        maxOf(0f, storeFee(maxOf(0f, units), maxOf(0f, siteToTargetLy), maxOf(0f, ratePerUnitLy)) - maxOf(0f, storeFreightPaid))

    /**
     * Non-refundable escort hiring fee for an Extended Mode courier (`max(5000, burnCost * 0.25)`).
     * Always 0 in normal mode or when [escortFP] is 0; never stacks with normal-mode route insurance.
     */
    fun courierEscortCost(extendedMode: Boolean, escortFP: Int, burnCost: Float): Float {
        if (!extendedMode || escortFP <= 0) return 0f
        val safeBurn = if (burnCost.isFinite() && burnCost > 0f) burnCost else 0f
        return maxOf(5_000f, safeBurn * 0.25f)
    }

    /**
     * Additional courier charge when redirecting from [currentMode] to [newMode].
     * Switching to STORE always prices freight from the original site to the destination minus
     * cumulative [storeFreightPaid], so STORE -> SELL -> STORE never double-charges or dodges freight.
     */
    fun redirectCost(
        currentMode: DispatchMode,
        newMode: DispatchMode,
        units: Float,
        currentBurn: Float,
        newBurn: Float,
        paidStoreLy: Float,
        newStoreLy: Float,
        ratePerUnitLy: Float,
        storeFreightPaid: Float = -1f,
    ): Float {
        val burnDiff = maxOf(0f, newBurn - currentBurn)
        val paidFreight = if (storeFreightPaid >= 0f) {
            storeFreightPaid
        } else if (currentMode == DispatchMode.STORE) {
            storeFee(units, maxOf(0f, paidStoreLy), ratePerUnitLy)
        } else {
            0f
        }
        val freightDiff = if (newMode == DispatchMode.STORE) {
            storeFreightDue(units, newStoreLy, ratePerUnitLy, paidFreight)
        } else {
            0f
        }
        return burnDiff + freightDiff
    }

    /**
     * Ranks markets by what the player keeps: revenue minus the carrier's [feeRate] cut and the trip cost.
     * [daysTo] is the whole trip, pickup included.
     */
    fun rank(
        marketIds: Collection<String>,
        revenueAt: (String) -> Float,
        daysTo: (String) -> Float,
        tripCostTo: (String) -> Float,
        feeRate: Float,
    ): List<MarketChoice> = marketIds.map { id ->
        val revenue = revenueAt(id)
        MarketChoice(id, revenue, tripCostTo(id), maxOf(daysTo(id), 1f), revenue * feeRate)
    }.sortedByDescending { it.estimatedProfit }
}

/** Where a carrier takes the cargo when its destination no longer takes it. */
sealed interface Reroute {
    data class Sell(val marketId: String) : Reroute

    data class Store(val marketId: String) : Reroute

    /** Nowhere to go: the cargo is left in a site where the carrier is. */
    data object Drop : Reroute

    companion object {
        /**
         * A sale goes to [bestBuyerId] if there is one, then to [nearestStorageId]; cargo meant for storage
         * goes to [nearestStorageId]. Without either, the cargo is dropped.
         */
        fun choose(mode: DispatchMode, bestBuyerId: String?, nearestStorageId: String?): Reroute = when {
            mode == DispatchMode.SELL && bestBuyerId != null -> Sell(bestBuyerId)
            nearestStorageId != null -> Store(nearestStorageId)
            else -> Drop
        }
    }
}

/** What building a cache uses up. */
data class CacheCost(val machinery: Int, val metals: Int, val supplies: Int) {
    val isEmpty: Boolean get() = machinery <= 0 && metals <= 0 && supplies <= 0

    companion object {
        private const val REFERENCE_SPACE = 1000.0

        /**
         * Fixed machinery and base supplies, plus metals and extra supplies scaling with the square root
         * of cargo [space] (referenced at 1,000 units of space).
         */
        fun of(space: Float, settings: DispatchSettings): CacheCost {
            val scale = if (space > 0f) sqrt(space.toDouble() / REFERENCE_SPACE) else 0.0
            return CacheCost(
                machinery = settings.cacheMachinery,
                metals = ceil(settings.cacheMetalsPer1000 * scale).toInt(),
                supplies = settings.cacheSupplies + ceil(settings.cacheSuppliesPer1000 * scale).toInt(),
            )
        }
    }
}
