package theinvisiblehand.core.procurement

import theinvisiblehand.core.dispatch.CargoKind
import theinvisiblehand.core.dispatch.CargoRoom
import java.io.Serializable

// Classes in this file are written into saves; PersistenceContractTest guards them.

/** How a rare-item channel snapshot was observed. */
enum class IntelSource {
    /** Player physically opened the market UI while docked. */
    PLAYER_VISIT,

    /** Player's own STG physically docked and traded at that specific submarket. */
    FLEET_DOCK,

    /** Global rotating wishlist contact poll inspected this channel. */
    WISH_CONTACT,
}

/**
 * Pure primitive snapshot of one rare item (weapon, fighter wing, special item/hullmod, or ship)
 * observed at a specific `(marketId, submarketId)` channel. Never stores game objects.
 */
class RareQuote(
    val lineId: String,
    /** Null for ships. */
    val kind: CargoKind?,
    /** Weapon/fighter/special ID, or fleet member ID for ships. */
    val itemId: String,
    /** Special item data (e.g. hullmod id), or base hull ID for ships. */
    val data: String?,
    val name: String,
    val searchText: String,
    val quantity: Int,
    /** All-in unit price (tariff included) observed at capture time. */
    val unitPrice: Float,
    val dMods: Int,
    val fuelPerLy: Float,
    val blackMarket: Boolean,
    val marketName: String,
    /** [CatalogTab.name] stored as primitive string for stable serialization. */
    val tabName: String,
    val cargoSpace: Float = 0f,
    val fuelSpace: Float = 0f,
    val personnelSpace: Float = 0f,
) : Serializable {
    val isShip: Boolean get() = kind == null

    val tab: CatalogTab
        get() = CatalogTab.entries.firstOrNull { it.name == tabName } ?: CatalogTab.ITEMS

    val unitRoom: CargoRoom
        get() = CargoRoom(cargoSpace, fuelSpace, personnelSpace)

    companion object {
        private const val serialVersionUID = 1L
    }
}

/**
 * Snapshot of one `(marketId, submarketId)` channel captured at [seenAt].
 * Invalidated immediately when faction ownership, commission requirement, hostility, or enabled state changes.
 */
class ChannelSnapshot(
    val marketId: String,
    val submarketId: String,
    val seenAt: Long,
    val source: IntelSource,
    val factionId: String,
    val requiresCommission: Boolean,
    val blackMarket: Boolean,
    quotes: List<RareQuote>,
) : Serializable {
    var quotes: ArrayList<RareQuote> = ArrayList(quotes)

    fun daysSince(now: Long): Float = ((now - seenAt).coerceAtLeast(0L).toDouble() / MS_PER_DAY).toFloat()

    /** True when the snapshot is within [freshDays] of [now]. */
    fun isFresh(now: Long, freshDays: Float): Boolean = daysSince(now) <= freshDays

    /**
     * Checks live access rights against the snapshot metadata. When this returns false the caller
     * must invalidate and discard the snapshot immediately.
     */
    fun matchesAccess(
        currentFactionId: String?,
        currentCommissionFactionId: String?,
        hostile: Boolean,
        enabled: Boolean,
    ): Boolean {
        if (!enabled || hostile) return false
        if (currentFactionId == null || currentFactionId != factionId) return false
        if (requiresCommission && currentCommissionFactionId != factionId) return false
        return true
    }

    @Suppress("SENSELESS_COMPARISON")
    private fun readResolve(): Any {
        if (quotes == null) quotes = ArrayList()
        if (source == null) return ChannelSnapshot(marketId, submarketId, seenAt, IntelSource.PLAYER_VISIT, factionId, requiresCommission, blackMarket, quotes)
        return this
    }

    companion object {
        private const val serialVersionUID = 1L
        const val MS_PER_DAY = 86_400_000L
    }
}

/**
 * Lightweight, entity-free store of rare-item channel snapshots keyed by `(marketId, submarketId)`.
 * Mounted on `ProcurementManager` so Extended Mode never reads unknown markets for rare procurement.
 */
class PortIntelStore : Serializable {
    private var snapshots: HashMap<String, ChannelSnapshot> = HashMap()
    var version: Int = 1
        private set

    fun record(snapshot: ChannelSnapshot) {
        snapshots[channelKey(snapshot.marketId, snapshot.submarketId)] = snapshot
        version++
    }

    fun get(marketId: String, submarketId: String): ChannelSnapshot? =
        snapshots[channelKey(marketId, submarketId)]

    fun hasSnapshot(marketId: String, submarketId: String): Boolean =
        snapshots.containsKey(channelKey(marketId, submarketId))

    fun all(): Collection<ChannelSnapshot> = snapshots.values

    fun invalidate(marketId: String, submarketId: String): Boolean {
        val removed = snapshots.remove(channelKey(marketId, submarketId)) != null
        if (removed) version++
        return removed
    }

    fun invalidateMarket(marketId: String): Int {
        val prefix = "$marketId|"
        val iter = snapshots.entries.iterator()
        var count = 0
        while (iter.hasNext()) {
            if (iter.next().key.startsWith(prefix)) {
                iter.remove()
                count++
            }
        }
        if (count > 0) version++
        return count
    }

    /** Removes every snapshot for which [isValid] returns false. Returns how many were removed. */
    fun pruneAccess(isValid: (ChannelSnapshot) -> Boolean): Int {
        val iter = snapshots.entries.iterator()
        var count = 0
        while (iter.hasNext()) {
            if (!isValid(iter.next().value)) {
                iter.remove()
                count++
            }
        }
        if (count > 0) version++
        return count
    }

    /**
     * Returns the snapshot for `(marketId, submarketId)` only if access rights still match;
     * otherwise immediately invalidates and removes it and returns null.
     */
    fun validSnapshot(
        marketId: String,
        submarketId: String,
        currentFactionId: String?,
        currentCommissionFactionId: String?,
        hostile: Boolean,
        enabled: Boolean,
    ): ChannelSnapshot? {
        val key = channelKey(marketId, submarketId)
        val snap = snapshots[key] ?: return null
        if (!snap.matchesAccess(currentFactionId, currentCommissionFactionId, hostile, enabled)) {
            snapshots.remove(key)
            version++
            return null
        }
        return snap
    }

    fun size(): Int = snapshots.size

    fun clear() {
        if (snapshots.isNotEmpty()) {
            snapshots.clear()
            version++
        }
    }

    @Suppress("SENSELESS_COMPARISON")
    private fun readResolve(): Any {
        if (snapshots == null) snapshots = HashMap()
        if (version <= 0) version = 1
        return this
    }

    companion object {
        private const val serialVersionUID = 1L

        fun channelKey(marketId: String, submarketId: String): String = "$marketId|$submarketId"
    }
}
