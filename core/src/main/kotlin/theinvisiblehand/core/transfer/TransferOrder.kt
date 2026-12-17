package theinvisiblehand.core.transfer

import theinvisiblehand.core.dispatch.CargoKey
import theinvisiblehand.core.dispatch.CargoKind
import theinvisiblehand.core.dispatch.CargoRoom
import theinvisiblehand.core.dispatch.ManifestLine
import theinvisiblehand.core.logistics.Haul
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
    val wanted: Float,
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

    companion object {
        private const val serialVersionUID = 1L
    }
}

/** Under this, an amount counts as nothing; cargo quantities are floats. */
private const val EPSILON = 0.01f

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

    /** Pickups made at the source. */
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

    /** True while some goods or ships are still to be fetched from the source. */
    fun hasMoreToMove(): Boolean = lines.any { it.remaining > EPSILON } || ships.any { it.state == TransferShipState.WAITING }

    fun line(key: CargoKey): TransferLine? = lines.firstOrNull { it.key == key }

    fun ship(memberId: String): TransferShip? = ships.firstOrNull { it.memberId == memberId }

    /**
     * Loads the goods of the next trip and returns them: of each line, in order, what is still to move as far
     * as the source still holds it ([stock]) and the load fits into [room]. What the source no longer holds
     * is given up as [TransferShortfall.GONE]. A trip to the player is the only one, so what is left after
     * it is given up as [TransferShortfall.NO_ROOM].
     */
    fun loadTrip(stock: (CargoKey) -> Float, room: CargoRoom, unitRoom: (CargoKey) -> CargoRoom): Map<CargoKey, Float> {
        val loaded = LinkedHashMap<CargoKey, Float>()
        var free = room
        for (line in lines) {
            if (line.remaining <= EPSILON) continue
            val key = line.key
            val held = stock(key).coerceAtLeast(0f)
            if (held < line.remaining - EPSILON) line.drop(line.remaining - held, TransferShortfall.GONE)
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

    fun shipTowed(memberId: String) {
        val ship = ship(memberId) ?: return
        ship.state = TransferShipState.TOWED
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
        for (ship in ships) if (ship.state == TransferShipState.WAITING) ship.state = TransferShipState.CANCELLED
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
        return this
    }

    companion object {
        private const val serialVersionUID = 1L

        /** How much of something taking [unit] per unit fits into [room]. */
        fun fitting(room: CargoRoom, unit: CargoRoom): Float {
            var fits = Float.MAX_VALUE
            if (unit.cargo > 0f) fits = minOf(fits, room.cargo / unit.cargo)
            if (unit.fuel > 0f) fits = minOf(fits, room.fuel / unit.fuel)
            if (unit.personnel > 0f) fits = minOf(fits, room.personnel / unit.personnel)
            return (fits + 1e-4f).coerceAtLeast(0f)
        }
    }
}
