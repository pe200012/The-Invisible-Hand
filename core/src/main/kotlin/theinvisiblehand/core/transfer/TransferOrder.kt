package theinvisiblehand.core.transfer

import theinvisiblehand.core.dispatch.CargoKey
import theinvisiblehand.core.dispatch.CargoKind
import theinvisiblehand.core.dispatch.CargoRoom
import theinvisiblehand.core.dispatch.ManifestLine
import theinvisiblehand.core.logistics.Haul
import theinvisiblehand.core.logistics.PendingOrderIntent
import theinvisiblehand.core.time.NEVER
import java.io.Serializable
import kotlin.math.floor

// Classes in this file are written into saves; PersistenceContractTest guards them.

enum class TransferStage {
    /** The task group is auto-trading with cargo aboard; it takes the order once that cargo is sold. */
    WAITING_FOR_GROUP,

    /** Flying to the source storage to load the next trip. */
    PICKING_UP,

    /** Taking what it carries to the destination. */
    DELIVERING,

    /** Next to the player and following them until they take everything or send the rest to a storage. */
    WITH_PLAYER,

    /** Bringing what it carries back to the source storage: the order was called off, or goods found no buyer. */
    RETURNING,
}

enum class TransferDestination {
    /** Into the player's storage at [TransferOrder.destinationMarketId]; repeated trips until everything is moved. */
    STORAGE,

    /** To the player's fleet, wherever it is; one trip. */
    PLAYER,

    /** Sold at [TransferOrder.destinationMarketId]; goods only, repeated trips like [STORAGE]. */
    SELL,

    /**
     * Into the local resources stockpile of the player's colony at [TransferOrder.destinationMarketId], where the
     * colony uses them against shortages at no charge; commodities only, repeated trips like [STORAGE].
     */
    STOCKPILE,
}

/** Why part of a line was not moved. */
enum class TransferShortfall {
    /** No longer in the source storage when the group came for it. */
    GONE,

    /** Did not fit on the one trip to the player. */
    NO_ROOM,

    /** The market did not buy it; it goes back into the source storage. */
    UNSOLD,

    CANCELLED,
}

enum class TransferShipState {
    WAITING,
    TOWED,
    DELIVERED,

    /** No longer in the source storage when the group came for it. */
    GONE,

    /** Not fetched: the order was called off first. */
    CANCELLED,

    /** Towed, then brought back into the source storage. */
    RETURNED,
}

/** Goods of one kind to move. */
class TransferLine(
    val kind: CargoKind,
    val id: String,
    val data: String?,
    val name: String,
    var wanted: Float,
) : Serializable {
    /** Loaded aboard so far; goods that come back unsold are taken off again. */
    var taken: Float = 0f

    /** Given up on, for the reason in [shortfall]. */
    var dropped: Float = 0f

    /** Why [dropped] was given up on; the latest reason when there were several. */
    var shortfall: TransferShortfall? = null

    val key: CargoKey get() = CargoKey(kind, id, data)

    val remaining: Float get() = (wanted - taken - dropped).coerceAtLeast(0f)

    fun drop(amount: Float, why: TransferShortfall) {
        val n = minOf(amount, remaining)
        if (n <= EPSILON) return
        dropped += n
        shortfall = why
    }

    companion object {
        private const val serialVersionUID = 1L
    }
}

/** One ship to move, picked by its fleet member ID; never replaced by another. */
class TransferShip(
    val memberId: String,
    val name: String,
    /** Fuel per light-year it uses while towed. */
    val fuelPerLy: Float,
) : Serializable {
    var state: TransferShipState = TransferShipState.WAITING

    /** Market ID of the storage this ship was towed from; null falls back to [TransferOrder.sourceMarketId]. */
    var sourceMarketId: String? = null

    companion object {
        private const val serialVersionUID = 1L
    }
}

/** Under this, an amount counts as nothing; cargo quantities are floats. */
private const val EPSILON = 0.01f

/** Action after finishing pickup at the current stop of a transfer order. */
enum class PickupAction {
    /** Move on to the next queued source without delivering yet. */
    NEXT_SOURCE,

    /** Deliver what is aboard (keeping or advancing the current source depending on whether more stays here). */
    DELIVER,

    /** Nothing is aboard and no more stops remain; end the transfer. */
    FINISH,
}

/** One storage transfer of one task group: goods and ships from [sourceMarketId]'s storage to [destination]. */
class TransferOrder(
    override val id: String,
    override val fleetId: String,
    val placedAt: Long,
    val sourceMarketId: String,
    lines: List<TransferLine>,
    ships: List<TransferShip>,
) : Haul, Serializable {
    var stage: TransferStage = TransferStage.WAITING_FOR_GROUP
    var destination: TransferDestination = TransferDestination.PLAYER
    var destinationMarketId: String? = null

    var lines: MutableList<TransferLine> = ArrayList(lines)
    var ships: MutableList<TransferShip> = ArrayList(ships)

    /** Completed deliveries or sales. */
    var trips: Int = 0

    /** Credits the sales paid the player, and the units sold. */
    var revenue: Float = 0f
    var unitsSold: Int = 0

    /** Units put back into the source storage. */
    var returnedUnits: Int = 0

    override var manifest: MutableList<ManifestLine> = ArrayList()
    override var towedShipIds: MutableList<String> = ArrayList()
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

    /** The standing transfer this order is a run of; null for a one-off transfer. */
    var standingId: String? = null

    /** Remaining pickup stops after [currentSourceId] for a multi-stop milk-run transfer. */
    var extraSources: MutableList<String> = ArrayList()

    /** The pickup stop currently being visited; falls back to [sourceMarketId] for older saves. */
    var currentSourceId: String? = sourceMarketId

    /**
     * For multi-stop TOP_UP orders: target level S for each line triggered this cycle.
     * Null for non-TOP_UP orders and older saves.
     */
    var topUpTargets: MutableMap<CargoKey, Float>? = null

    /** Set when the standing rule is edited mid-run so the order finishes its current delivery and stops. */
    var stopAfterDelivery: Boolean = false

    /**
     * Cargo currently aboard grouped by the storage market ID it was loaded from.
     * Null for older saves, where any cargo aboard falls back to [sourceMarketId].
     */
    var cargoBySource: MutableMap<String, MutableList<ManifestLine>>? = null

    /** Names of storage markets where returned cargo/ships were actually put back. */
    var returnedToNames: MutableList<String>? = null

    /** Monotonic assignment epoch paired with [id] on Nexerelin's TransferTask. */
    var assignmentEpoch: Int = 0

    /** Entity generation token (`groupId|fleetId|epoch`) distinguishing rebuilt task groups. */
    var carrierEpoch: String? = null

    /** Non-null when an external plugin or LTV stockpile write failure paused automatic advancement. */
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

    /** The market ID of the pickup stop currently targeted. */
    fun activeSourceId(): String = currentSourceId ?: sourceMarketId

    /** All pickup source market IDs involved in this order (initial, active, queued, and actual loaded origins). */
    fun allSourceIds(): Set<String> {
        val ids = LinkedHashSet<String>()
        ids += sourceMarketId
        currentSourceId?.let { ids += it }
        ids.addAll(extraSources)
        cargoBySource?.keys?.let { ids.addAll(it) }
        for (ship in ships) ship.sourceMarketId?.let { ids += it }
        return ids
    }

    /** Ordered unique original source market IDs that still have cargo or towed ships aboard to return. */
    fun pendingReturnSources(): List<String> {
        val result = LinkedHashSet<String>()
        val bySource = cargoBySource
        if (bySource != null) {
            for ((src, list) in bySource) {
                if (list.any { it.quantity > EPSILON }) result += src
            }
        } else if (manifest.any { it.quantity > EPSILON }) {
            result += sourceMarketId
        }
        for (ship in ships) {
            if (ship.state == TransferShipState.TOWED && ship.memberId in towedShipIds) {
                result += (ship.sourceMarketId ?: sourceMarketId)
            }
        }
        return result.toList()
    }

    /** The market ID used when returning cargo aboard: first pending original origin, else active pickup stop. */
    fun returnSourceId(): String = pendingReturnSources().firstOrNull() ?: activeSourceId()

    /** Number of additional pickup stops queued after the current one. */
    fun remainingStops(): Int = extraSources.size

    fun hasNextSource(): Boolean = extraSources.isNotEmpty()

    /** True when this order represents a multi-stop milk run. */
    fun isMultiSource(): Boolean = extraSources.isNotEmpty() || (currentSourceId != null && currentSourceId != sourceMarketId)

    /** Advances [currentSourceId] to the next queued pickup stop, or returns null when none remain. */
    fun advanceSource(): String? {
        if (extraSources.isEmpty()) return null
        val next = extraSources.removeAt(0)
        currentSourceId = next
        return next
    }

    /**
     * Re-checks live destination stock for triggered TOP_UP lines and tightens [TransferLine.wanted] so
     * remaining pickup never overshoots S once [destinationHeld] and cargo currently aboard are counted.
     * Returns true when any line was tightened.
     */
    fun trimTopUpExcess(destinationHeld: Map<CargoKey, Float>): Boolean {
        val targets = topUpTargets ?: return false
        var trimmed = false
        for (line in lines) {
            val target = targets[line.key] ?: continue
            val destHeld = (destinationHeld[line.key] ?: 0f).coerceAtLeast(0f)
            val aboard = manifest.filter { it.key == line.key }.sumOf { it.quantity.toDouble() }.toFloat()
            val neededNow = (target - destHeld - aboard).coerceAtLeast(0f)
            if (line.remaining > neededNow + EPSILON) {
                line.wanted = line.taken + line.dropped + neededNow
                trimmed = true
            }
        }
        return trimmed
    }

    /** Stops after delivering what is already aboard: clears queued stops, unpicked cargo, and WAITING ships. */
    fun stopAfterCurrentDelivery() {
        stopAfterDelivery = true
        extraSources.clear()
        closeAll(TransferShortfall.CANCELLED)
    }

    /** Records [quantity] of [key] actually loaded from [marketId]. */
    fun recordLoadedFrom(marketId: String, key: CargoKey, quantity: Float) {
        if (quantity <= EPSILON) return
        val map = cargoBySource ?: LinkedHashMap<String, MutableList<ManifestLine>>().also { cargoBySource = it }
        val list = map.getOrPut(marketId) { ArrayList() }
        val existing = list.firstOrNull { it.key == key }
        if (existing != null) existing.quantity += quantity else list += ManifestLine(key.kind, key.id, key.data, quantity)
    }

    /** Removes [quantity] of [key] from [cargoBySource], preferring batches loaded from [marketId] when given. */
    fun consumeCargo(key: CargoKey, quantity: Float, preferredMarketId: String? = null) {
        var left = quantity
        if (left <= EPSILON) return
        val map = cargoBySource ?: return
        fun drain(src: String) {
            if (left <= EPSILON) return
            val list = map[src] ?: return
            for (entry in list) {
                if (left <= EPSILON) break
                if (entry.key != key || entry.quantity <= EPSILON) continue
                val take = minOf(entry.quantity, left)
                entry.quantity -= take
                left -= take
            }
            list.removeAll { it.quantity <= EPSILON }
            if (list.isEmpty()) map.remove(src)
        }
        if (preferredMarketId != null) drain(preferredMarketId)
        for (src in map.keys.toList()) drain(src)
        if (map.isEmpty()) cargoBySource = null
    }

    /** Drops any tracked origin entries that exceed what remains in [manifest]. */
    fun syncCargoBySourceWithManifest() {
        if (manifest.none { it.quantity > EPSILON }) {
            cargoBySource = null
            return
        }
        val map = cargoBySource ?: return
        val manifestTotals = HashMap<CargoKey, Float>()
        for (line in manifest) {
            if (line.quantity > EPSILON) manifestTotals[line.key] = (manifestTotals[line.key] ?: 0f) + line.quantity
        }
        val trackedTotals = HashMap<CargoKey, Float>()
        for (list in map.values) {
            for (entry in list) {
                if (entry.quantity > EPSILON) trackedTotals[entry.key] = (trackedTotals[entry.key] ?: 0f) + entry.quantity
            }
        }
        for ((key, total) in trackedTotals) {
            val excess = total - (manifestTotals[key] ?: 0f)
            if (excess > EPSILON) consumeCargo(key, excess)
        }
        if (map.isEmpty()) cargoBySource = null
    }

    /** Clears origin cargo tracking once all cargo has been unloaded or put away. */
    fun clearCargoBySource() {
        cargoBySource = null
    }

    /** Records that returned goods or ships were placed back at [marketName]. */
    fun recordReturnedTo(marketName: String) {
        val names = returnedToNames ?: ArrayList<String>().also { returnedToNames = it }
        if (marketName !in names) names += marketName
    }

    /**
     * Cargo lines to return at [marketId]: always those loaded at [marketId], plus lines whose original
     * source is inaccessible when [includeOrphaned] is true.
     */
    fun cargoToReturnAt(
        marketId: String,
        includeOrphaned: Boolean,
        isAccessible: (String) -> Boolean,
    ): List<ManifestLine> {
        val out = ArrayList<ManifestLine>()
        val bySource = cargoBySource
        if (bySource == null) {
            if (marketId == sourceMarketId || (includeOrphaned && !isAccessible(sourceMarketId))) {
                for (line in manifest) {
                    if (line.quantity > EPSILON) out += ManifestLine(line.kind, line.id, line.data, line.quantity)
                }
            }
            return out
        }
        for ((src, list) in bySource) {
            if (src != marketId && !(includeOrphaned && !isAccessible(src))) continue
            for (line in list) {
                if (line.quantity <= EPSILON) continue
                val existing = out.firstOrNull { it.key == line.key }
                if (existing != null) existing.quantity += line.quantity
                else out += ManifestLine(line.kind, line.id, line.data, line.quantity)
            }
        }
        return out
    }

    /** Removes returned batches belonging to [marketId] (and inaccessible sources when [includeOrphaned]). */
    fun clearReturnedCargoAt(
        marketId: String,
        includeOrphaned: Boolean,
        isAccessible: (String) -> Boolean,
    ) {
        val map = cargoBySource ?: return
        for (src in map.keys.toList()) {
            if (src == marketId || (includeOrphaned && !isAccessible(src))) map.remove(src)
        }
        if (map.isEmpty()) cargoBySource = null
    }

    /** Towed ship IDs to return at [marketId], matching the same rule as [cargoToReturnAt]. */
    fun shipsToReturnAt(
        marketId: String,
        includeOrphaned: Boolean,
        isAccessible: (String) -> Boolean,
    ): Set<String> {
        val out = LinkedHashSet<String>()
        for (ship in ships) {
            if (ship.state != TransferShipState.TOWED || ship.memberId !in towedShipIds) continue
            val src = ship.sourceMarketId ?: sourceMarketId
            if (src == marketId || (includeOrphaned && !isAccessible(src))) out += ship.memberId
        }
        return out
    }

    /**
     * Decides whether to keep picking up at the next stop, head to deliver, or finish after loading at the
     * current stop. [leftAtStop] is true when room ran out while this stop still held requested cargo.
     */
    fun nextActionAfterPickup(leftAtStop: Boolean, fill: Float): PickupAction {
        val aboard = hasGoodsAboard()
        if (leftAtStop && aboard) return PickupAction.DELIVER
        if (!hasNextSource()) return if (aboard) PickupAction.DELIVER else PickupAction.FINISH
        if (aboard && fill >= MILK_RUN_DELIVER_FILL) {
            advanceSource()
            return PickupAction.DELIVER
        }
        advanceSource()
        return PickupAction.NEXT_SOURCE
    }

    /** True while some goods or ships are still to be fetched from the source. */
    fun hasMoreToMove(): Boolean = lines.any { it.remaining > EPSILON } || ships.any { it.state == TransferShipState.WAITING }

    fun line(key: CargoKey): TransferLine? = lines.firstOrNull { it.key == key }

    fun ship(memberId: String): TransferShip? = ships.firstOrNull { it.memberId == memberId }

    /**
     * Loads the goods of the next trip and returns them: of each line, in order, what is still to move as far
     * as the source still holds it ([stock]) and the load fits into [room]. What the source no longer holds
     * is given up as [TransferShortfall.GONE] when [dropMissing] is true (single source or final milk-run stop).
     * A trip to the player is the only one, so what is left after it is given up as [TransferShortfall.NO_ROOM].
     */
    fun loadTrip(
        stock: (CargoKey) -> Float,
        room: CargoRoom,
        unitRoom: (CargoKey) -> CargoRoom,
    ): Map<CargoKey, Float> = loadTrip(stock, room, dropMissing = extraSources.isEmpty(), unitRoom = unitRoom)

    fun loadTrip(
        stock: (CargoKey) -> Float,
        room: CargoRoom,
        dropMissing: Boolean,
        unitRoom: (CargoKey) -> CargoRoom,
    ): Map<CargoKey, Float> {
        val loaded = LinkedHashMap<CargoKey, Float>()
        var free = room
        for (line in lines) {
            if (line.remaining <= EPSILON) continue
            val key = line.key
            val held = stock(key).coerceAtLeast(0f)
            if (dropMissing && held < line.remaining - EPSILON) line.drop(line.remaining - held, TransferShortfall.GONE)
            val unit = unitRoom(key)
            val wanted = minOf(line.remaining, held)
            val fits = fitting(free, unit)
            val take = if (fits >= wanted - EPSILON) wanted else floor(fits)
            if (take <= EPSILON) continue
            line.taken += take
            loadGoods(key, take)
            loaded[key] = take
            free = CargoRoom(free.cargo - take * unit.cargo, free.fuel - take * unit.fuel, free.personnel - take * unit.personnel)
        }
        if (destination == TransferDestination.PLAYER) for (line in lines) line.drop(line.remaining, TransferShortfall.NO_ROOM)
        return loaded
    }

    fun shipTowed(memberId: String, sourceId: String? = null) {
        val ship = ship(memberId) ?: return
        ship.state = TransferShipState.TOWED
        if (sourceId != null) ship.sourceMarketId = sourceId
        if (memberId !in towedShipIds) towedShipIds += memberId
    }

    fun shipGone(memberId: String) {
        ship(memberId)?.state = TransferShipState.GONE
    }

    /** The towed ship [memberId] reached its storage or the player. */
    fun shipDelivered(memberId: String) {
        ship(memberId)?.state = TransferShipState.DELIVERED
        towedShipIds.remove(memberId)
    }

    /** The towed ship [memberId] went back into the source storage. */
    fun shipReturned(memberId: String) {
        ship(memberId)?.state = TransferShipState.RETURNED
        towedShipIds.remove(memberId)
    }

    /** After a sale, the goods still aboard found no buyer; see [returnAboard]. */
    fun markUnsold() = returnAboard(TransferShortfall.UNSOLD)

    /**
     * The goods aboard go back to the source storage, for [why]: they are no longer taken and are given up,
     * though they stay aboard until they are back.
     */
    fun returnAboard(why: TransferShortfall) {
        for (aboard in manifest) {
            if (aboard.quantity <= EPSILON) continue
            val line = line(aboard.key) ?: continue
            val back = minOf(aboard.quantity, line.taken)
            line.taken -= back
            line.drop(back, why)
        }
    }

    /**
     * After a pickup that loaded nothing: what the source still holds ([held]) is given up for want of room,
     * the rest as gone.
     */
    fun giveUpRest(held: (CargoKey) -> Float) {
        for (line in lines) line.drop(line.remaining, if (held(line.key) > EPSILON) TransferShortfall.NO_ROOM else TransferShortfall.GONE)
        for (ship in ships) if (ship.state == TransferShipState.WAITING) ship.state = TransferShipState.CANCELLED
    }

    /** Gives up on everything not fetched yet. */
    fun closeAll(why: TransferShortfall) {
        for (line in lines) line.drop(line.remaining, why)
        val shipState = if (why == TransferShortfall.GONE) TransferShipState.GONE else TransferShipState.CANCELLED
        for (ship in ships) if (ship.state == TransferShipState.WAITING) ship.state = shipState
    }

    override fun towedFuelPerLy(): Float =
        ships.filter { it.state == TransferShipState.TOWED && it.memberId in towedShipIds }.sumOf { it.fuelPerLy.toDouble() }.toFloat()

    @Suppress("SENSELESS_COMPARISON")
    private fun readResolve(): Any {
        if (stage == null) stage = TransferStage.RETURNING
        if (destination == null) destination = TransferDestination.PLAYER
        if (lines == null) lines = ArrayList()
        if (ships == null) ships = ArrayList()
        if (manifest == null) manifest = ArrayList()
        if (towedShipIds == null) towedShipIds = ArrayList()
        if (extraSources == null) extraSources = ArrayList()
        if (currentSourceId == null) currentSourceId = sourceMarketId
        if (insurancePaid < 0L) insurancePaid = 0L
        if (handoverFeePaid < 0L) handoverFeePaid = 0L
        if (pendingHandoverFee < 0L) pendingHandoverFee = 0L
        if (intentVersion < 0) intentVersion = 0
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

        /** Fill threshold at which a multi-stop milk run heads to deliver before visiting the remaining stops. */
        const val MILK_RUN_DELIVER_FILL = 0.90f

        /** How much of something taking [unit] per unit fits into [room]. */
        fun fitting(room: CargoRoom, unit: CargoRoom): Float {
            var fits = Float.MAX_VALUE
            if (unit.cargo > 0f) fits = minOf(fits, room.cargo / unit.cargo)
            if (unit.fuel > 0f) fits = minOf(fits, room.fuel / unit.fuel)
            if (unit.personnel > 0f) fits = minOf(fits, room.personnel / unit.personnel)
            return (fits + 1e-4f).coerceAtLeast(0f)
        }

        /**
         * Sums quantities already promised to ([destinationMarketId], [intoStockpile]) by other active
         * transfer orders: both cargo already aboard ([TransferOrder.manifest]) and unpicked [TransferLine.remaining].
         */
        fun inTransitQuantities(
            orders: Collection<TransferOrder>,
            destinationMarketId: String,
            intoStockpile: Boolean,
            excludeOrderId: String? = null,
        ): Map<CargoKey, Float> {
            val wantedDest = if (intoStockpile) TransferDestination.STOCKPILE else TransferDestination.STORAGE
            val out = LinkedHashMap<CargoKey, Float>()
            for (order in orders) {
                if (order.id == excludeOrderId) continue
                if (order.destination != wantedDest || order.destinationMarketId != destinationMarketId) continue
                if (order.stage == TransferStage.RETURNING) continue
                // Loaded cargo still bound for destination remains in transit even while paused (e.g. retreat/repair, m03).
                for (aboard in order.manifest) {
                    if (aboard.quantity > EPSILON) out.merge(aboard.key, aboard.quantity) { a, b -> a + b }
                }
                if (order.pausedReason == null && !order.stopAfterDelivery && order.stage != TransferStage.WITH_PLAYER) {
                    for (line in order.lines) {
                        val rem = line.remaining
                        if (rem > EPSILON) out.merge(line.key, rem) { a, b -> a + b }
                    }
                }
            }
            return out
        }

        /** Adds [inTransit] onto [held] so TOP_UP planning never double-orders cargo already inbound. */
        fun withInTransit(held: Map<CargoKey, Float>, inTransit: Map<CargoKey, Float>): Map<CargoKey, Float> {
            if (inTransit.isEmpty()) return held
            val merged = LinkedHashMap<CargoKey, Float>(held)
            for ((key, qty) in inTransit) {
                if (qty > EPSILON) merged.merge(key, qty) { a, b -> a + b }
            }
            return merged
        }
    }
}
