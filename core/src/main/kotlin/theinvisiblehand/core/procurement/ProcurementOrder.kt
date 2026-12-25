package theinvisiblehand.core.procurement

import theinvisiblehand.core.dispatch.CargoKey
import theinvisiblehand.core.dispatch.CargoKind
import theinvisiblehand.core.dispatch.ManifestLine
import theinvisiblehand.core.logistics.Haul
import theinvisiblehand.core.logistics.PendingOrderIntent
import theinvisiblehand.core.time.NEVER
import java.io.Serializable

// Classes in this file are written into saves; PersistenceContractTest guards them.

enum class OrderStage {
    /** The task group is auto-trading with cargo aboard; it takes the order once that cargo is sold. */
    WAITING_FOR_GROUP,

    /** Flying to the first of [ProcurementOrder.stops] to buy there. */
    BUYING,

    /** Taking what was bought to the storage at [ProcurementOrder.storageMarketId], or to the player. */
    DELIVERING,

    /** Next to the player and following them until they take everything or let the group go. */
    WITH_PLAYER,

    /** Returning cargo/ships to an authorized storage after cancellation or reassignment while flyable. */
    RETURNING,
}

enum class Delivery {
    /** Into the player's storage at [ProcurementOrder.storageMarketId]. */
    STORAGE,

    /** To the player's fleet, wherever it is. */
    PLAYER,
}

/** Why part of a line was not bought. */
enum class Shortfall {
    SOLD_OUT,
    TOO_EXPENSIVE,
    UNAFFORDABLE,
    NO_ROOM,
    CANCELLED,

    /** The player's standing or commission no longer allows buying it there. */
    NOT_ALLOWED,
}

/**
 * Goods of one kind the player ordered, bought at whichever markets sell them, or one ship ([kind] null):
 * the one the player picked, or, once that one is sold, a ship of the same base hull.
 */
class OrderLine(
    /** Unique within the order; see [goodsLineId] and [shipLineId]. */
    val id: String,
    /** Null for a ship. */
    val kind: CargoKind?,
    /** Commodity, weapon, wing or special item ID; for a ship, the fleet member ID of the ship to buy. */
    itemId: String,
    /** Special item data, e.g. the hullmod of a modspec; for a ship, its base hull ID. */
    val data: String?,
    /** The name shown when the order was placed. */
    val name: String,
    val wanted: Int,
    /** The highest planned price per unit, tariff included, when the order was placed. */
    val quotedUnitPrice: Float,
    /** Where the ship to buy is listed; null for goods. */
    marketId: String?,
    /** Fuel per light-year the ship to buy uses while towed; 0 for goods. */
    fuelPerLy: Float,
) : Serializable {
    var itemId: String = itemId
        private set
    var marketId: String? = marketId
        private set
    var fuelPerLy: Float = fuelPerLy
        private set

    /** The name of the ship bought in place of the one picked, which had been sold; null otherwise. */
    var replacementName: String? = null
        private set

    var bought: Int = 0
    var spent: Float = 0f

    /** Units given up on, for the reason in [shortfall]. */
    var dropped: Int = 0

    /** Why [dropped] units were given up on; the latest reason when there were several. */
    var shortfall: Shortfall? = null

    /** Hard all-in unit price cap from a wish; when > 0, priceTolerance MUST NOT be added (M21). */
    var hardMaxUnitPrice: Float = 0f

    /** True when [maxDMods] enforces a hard upper bound on replacement ships (M21; avoids XStream 0 default). */
    var hasMaxDModsLimit: Boolean = false

    /** Maximum allowed d-mods for ship lines when [hasMaxDModsLimit] is true. */
    var maxDMods: Int = -1

    /** Minimum required d-mods for ship lines (0 = no minimum). */
    var minDMods: Int = 0

    /** Hard cap on total bought units for a wish sub-order; when > 0, overrides [wanted] during replanning (C03). */
    var maxBuyQty: Int = 0

    val isShip: Boolean get() = kind == null

    val key: CargoKey? get() = kind?.let { CargoKey(it, itemId, data) }

    /** Units still to buy, clamped to [maxBuyQty] when set by a wish reservation (C03). */
    val open: Int
        get() {
            val cap = if (maxBuyQty > 0) minOf(wanted, maxBuyQty) else wanted
            return (cap - bought - dropped).coerceAtLeast(0)
        }

    /** Effective maximum all-in unit price; never applies [tolerance] on top of [hardMaxUnitPrice] (M21). */
    fun effectiveUnitPriceLimit(tolerance: Float): Float = when {
        hardMaxUnitPrice > 0f -> hardMaxUnitPrice
        quotedUnitPrice > 0f -> quotedUnitPrice * (1f + tolerance)
        else -> Float.MAX_VALUE
    }

    /** Returns true when a ship with [dMods] satisfies this line's hard d-mod bounds (M21). */
    fun allowsShipDMods(dMods: Int): Boolean =
        dMods >= minDMods && (!hasMaxDModsLimit || maxDMods < 0 || dMods <= maxDMods)

    /** The ship picked was sold: [memberId] at [marketId], a ship of the same base hull, is bought instead. */
    fun replaceShip(memberId: String, marketId: String, fuelPerLy: Float, name: String) {
        itemId = memberId
        this.marketId = marketId
        this.fuelPerLy = fuelPerLy
        replacementName = name
    }

    companion object {
        private const val serialVersionUID = 1L

        fun goodsLineId(key: CargoKey): String = "g:${key.kind}:${key.id}:${key.data.orEmpty()}"

        fun shipLineId(memberId: String): String = "s:$memberId"
    }
}

/** Units of a line to buy at one submarket, at the price per unit expected when planning. */
class PlannedPurchase(
    val lineId: String,
    val submarketId: String,
    val quantity: Int,
    val unitPrice: Float,
    val blackMarket: Boolean = false,
    /** A black-market substitute needs a sector-wide search before the group can buy it. */
    val replacement: Boolean = false,
) : Serializable {
    companion object {
        private const val serialVersionUID = 1L
    }
}

class Stop(
    val marketId: String,
    val purchases: List<PlannedPurchase>,
) : Serializable {
    companion object {
        private const val serialVersionUID = 1L
    }
}

/** What was bought of one line at one market. */
class Purchase(
    val timestamp: Long,
    val marketName: String,
    val lineId: String,
    val quantity: Int,
    val cost: Float,
    val blackMarket: Boolean = false,
) : Serializable {
    companion object {
        private const val serialVersionUID = 1L
    }
}

/** One procurement order of one task group. */
class ProcurementOrder(
    override val id: String,
    override val fleetId: String,
    val placedAt: Long,
    lines: List<OrderLine>,
    val allowBlackMarkets: Boolean = false,
) : Haul, Serializable {
    var stage: OrderStage = OrderStage.WAITING_FOR_GROUP
    var delivery: Delivery = Delivery.PLAYER
    var storageMarketId: String? = null

    var lines: MutableList<OrderLine> = ArrayList(lines)

    /** Markets still to visit, in order. */
    var stops: MutableList<Stop> = ArrayList()

    /** Goods bought and still aboard the task group. */
    override var manifest: MutableList<ManifestLine> = ArrayList()

    /** Fleet member IDs of the ships bought and still towed. */
    override var towedShipIds: MutableList<String> = ArrayList()

    var purchases: MutableList<Purchase> = ArrayList()

    /** Credits paid for goods and ships, tariffs included. */
    var spent: Float = 0f

    override var towFuel: Float = 0f
    override var towFeePaid: Float = 0f
    override var lastHyperX: Float = 0f
    override var lastHyperY: Float = 0f
    override var trackingHyper: Boolean = false
    override var handedUnits: Int = 0
    override var handedShips: Int = 0
    override var storedUnits: Int = 0
    override var storedShips: Int = 0
    override var storedAtName: String? = null

    /** The group hailed the player with the handover on arriving; it does not again. */
    var hailed: Boolean = false

    /** Monotonic assignment epoch paired with [id] on Nexerelin's ProcurementTask. */
    var assignmentEpoch: Int = 0

    /** Entity generation token (`groupId|fleetId|epoch`) distinguishing rebuilt task groups. */
    var carrierEpoch: String? = null

    /** Non-null when an external plugin failure paused automatic advancement. */
    var pausedReason: String? = null

    /** True once a reassigned flyable fleet was redirected to return cargo before final hand-back. */
    var returnReassigned: Boolean = false

    /** Highest normal-mode route insurance already paid for this order's loaded legs. */
    var insurancePaid: Long = 0L

    /** True when this contract runs unshielded under Extended Mode (legacy/insured orders stay shielded). */
    var unshieldedContract: Boolean = false

    /** Safe friendly market chosen for post-battle retreat/repair when paused. */
    var retreatMarketId: String? = null

    /** Remote player-handover dispatch fee already paid for this order (charged once on confirmation; delta on system change). */
    var handoverFeePaid: Long = 0L

    /** Confirmed rendezvous star system id (null when in hyperspace or unspecified). */
    var rendezvousSystemId: String? = null

    /** Confirmed rendezvous hyperspace coordinates. */
    var rendezvousHyperX: Float = 0f
    var rendezvousHyperY: Float = 0f

    /** True once a confirmed rendezvous has been explicitly recorded (handles hyperspace origin 0,0) (M15). */
    var hasRendezvous: Boolean = false

    /** Pursuit deadline timestamp (ms) locked when departing toward the player. */
    var pursuitDeadlineAt: Long = NEVER

    /** First physical rendezvous timestamp (ms); never reset by partial handovers or reloads. */
    var followStartedAt: Long = NEVER

    /** Follow deadline timestamp (ms) locked on first rendezvous; triggers physical return to storage. */
    var followDeadlineAt: Long = NEVER

    /** Monotonic version for remote intent queue and local revocation. */
    var intentVersion: Int = 0

    /** Latest queued remote command while outside comm relay range. */
    var pendingIntent: PendingOrderIntent? = null

    /** Remote player-handover fee deferred because the fleet was fleeing, in battle or frozen when placed (M07). */
    var pendingHandoverFee: Long = 0L

    /** Owning wishlist entry ID when this order was spawned by a wish (C03). */
    var wishId: String? = null

    /** Exact quantity reserved on [wishId] for this sub-order; bounds execution and settlement (C03). */
    var wishReservedQty: Int = 0

    /** True once this sub-order has been settled against its owning wish (C03). */
    var wishSettled: Boolean = false

    fun line(id: String): OrderLine? = lines.firstOrNull { it.id == id }

    fun hasOpenLines(): Boolean = lines.any { it.open > 0 }

    /** Unspent goods credits still committed by this order (plus any deferred handover fee) for unified budget checks (M21). */
    fun unspentGoodsCommitment(): Long {
        if (stage != OrderStage.WAITING_FOR_GROUP && stage != OrderStage.BUYING) return 0L
        val plannedByLine = stops.flatMap { it.purchases }.groupBy { it.lineId }
        var total = 0.0
        for (line in lines) {
            val left = line.open
            if (left <= 0) continue
            val planned = plannedByLine[line.id]
            if (!planned.isNullOrEmpty()) {
                var remaining = left
                for (p in planned) {
                    if (remaining <= 0) break
                    val take = minOf(remaining, p.quantity.coerceAtLeast(0))
                    val unitCap = if (line.hardMaxUnitPrice > 0f) minOf(p.unitPrice, line.hardMaxUnitPrice) else p.unitPrice
                    total += take * unitCap.coerceAtLeast(0f).toDouble()
                    remaining -= take
                }
                if (remaining > 0) {
                    val estUnit = if (line.hardMaxUnitPrice > 0f) line.hardMaxUnitPrice else line.quotedUnitPrice
                    total += remaining * estUnit.coerceAtLeast(0f).toDouble()
                }
            } else {
                val estUnit = if (line.hardMaxUnitPrice > 0f) line.hardMaxUnitPrice else line.quotedUnitPrice
                total += left * estUnit.coerceAtLeast(0f).toDouble()
            }
        }
        return Math.round(total).coerceAtLeast(0L) + pendingHandoverFee.coerceAtLeast(0L)
    }

    /** Adds a purchase of [quantity] units of [line] and the goods to the manifest. */
    fun recordPurchase(line: OrderLine, quantity: Int, cost: Float, marketName: String, now: Long, blackMarket: Boolean = false) {
        if (quantity <= 0) return
        line.bought += quantity
        line.spent += cost
        spent += cost
        purchases += Purchase(now, marketName, line.id, quantity, cost, blackMarket)
        val key = line.key
        if (key == null) towedShipIds += line.itemId else loadGoods(key, quantity.toFloat())
    }

    /** Gives up on up to [units] of what is still to buy of [line], for [why]. */
    fun drop(line: OrderLine, units: Int, why: Shortfall) {
        val n = minOf(units, line.open)
        if (n <= 0) return
        line.dropped += n
        line.shortfall = why
    }

    /** Gives up on everything still to buy, e.g. when the player calls the purchases off. */
    fun closeAll(why: Shortfall) {
        for (line in lines) drop(line, line.open, why)
        stops.clear()
    }

    override fun towedFuelPerLy(): Float = lines.filter { it.isShip && it.itemId in towedShipIds }.sumOf { it.fuelPerLy.toDouble() }.toFloat()

    @Suppress("SENSELESS_COMPARISON")
    private fun readResolve(): Any {
        if (stage == null) stage = OrderStage.DELIVERING
        if (delivery == null) delivery = Delivery.PLAYER
        if (lines == null) lines = ArrayList()
        if (stops == null) stops = ArrayList()
        if (manifest == null) manifest = ArrayList()
        if (towedShipIds == null) towedShipIds = ArrayList()
        if (purchases == null) purchases = ArrayList()
        if (insurancePaid < 0L) insurancePaid = 0L
        if (handoverFeePaid < 0L) handoverFeePaid = 0L
        if (pendingHandoverFee < 0L) pendingHandoverFee = 0L
        if (intentVersion < 0) intentVersion = 0
        if (wishReservedQty < 0) wishReservedQty = 0
        if (pursuitDeadlineAt == 0L) pursuitDeadlineAt = NEVER
        if (followStartedAt == 0L) followStartedAt = NEVER
        if (followDeadlineAt == 0L) followDeadlineAt = NEVER
        if (!hasRendezvous && (rendezvousSystemId != null || rendezvousHyperX != 0f || rendezvousHyperY != 0f)) {
            hasRendezvous = true
        }
        return this
    }

    companion object {
        private const val serialVersionUID = 1L
    }
}
