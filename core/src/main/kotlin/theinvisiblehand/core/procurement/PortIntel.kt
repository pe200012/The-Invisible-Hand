package theinvisiblehand.core.procurement

import theinvisiblehand.core.dispatch.CargoKind
import theinvisiblehand.core.dispatch.CargoRoom
import theinvisiblehand.core.time.isRecordedTime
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
    /** Specific hull ID for static ship icon lookup without reading live mothballed ships (M18). */
    var hullId: String? = null,
    /** Static hull sprite path captured at observation time (M18). */
    var spriteName: String? = null,
    /** Static hull size enum name captured at observation time (M18). */
    var hullSizeName: String? = null,
    /** True when [requiredRepOrdinal] was captured (avoids XStream 0 default mapping to VENGEFUL) (M19). */
    var hasRequiredRep: Boolean = false,
    /** Player standing ordinal recorded as required for this quote on military channels (M19). */
    var requiredRepOrdinal: Int = -1,
    /** True when this specific quote required a commission with the submarket faction (M19). */
    var requiresCommission: Boolean = false,
) : Serializable {
    val isShip: Boolean get() = kind == null

    val tab: CatalogTab
        get() = CatalogTab.entries.firstOrNull { it.name == tabName } ?: CatalogTab.ITEMS

    val unitRoom: CargoRoom
        get() = CargoRoom(cargoSpace, fuelSpace, personnelSpace)

    @Suppress("SENSELESS_COMPARISON")
    private fun readResolve(): Any {
        if (!hasRequiredRep) requiredRepOrdinal = -1
        return this
    }

    companion object {
        private const val serialVersionUID = 1L
    }
}

/**
 * Snapshot of one `(marketId, submarketId)` channel captured at [seenAt].
 * Invalidated immediately when faction ownership, submarket faction, standing, commission, hostility, or enabled state changes.
 */
class ChannelSnapshot(
    val marketId: String,
    val submarketId: String,
    val seenAt: Long,
    source: IntelSource,
    val factionId: String,
    val requiresCommission: Boolean,
    val blackMarket: Boolean,
    quotes: List<RareQuote>,
    /** Actual submarket owning faction ID (may differ from market [factionId] on military markets) (M19). */
    var submarketFactionId: String? = null,
    /** True when the player held a commission with [submarketFactionId] at capture time (M19). */
    var hadCommission: Boolean = false,
    /** True when [capturedRepOrdinal] was recorded (avoids XStream 0 default mapping to VENGEFUL) (M19). */
    var hasCapturedRep: Boolean = false,
    /** Standing ordinal toward [submarketFactionId] when this snapshot was captured (M19). */
    var capturedRepOrdinal: Int = -1,
) : Serializable {
    var source: IntelSource = source
    var quotes: ArrayList<RareQuote> = ArrayList(quotes)

    fun daysSince(now: Long): Float =
        if (isRecordedTime(seenAt)) (now - seenAt).coerceAtLeast(0L).toFloat() / MS_PER_DAY else Float.POSITIVE_INFINITY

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
    ): Boolean = matchesAccess(
        currentFactionId = currentFactionId,
        currentCommissionFactionId = currentCommissionFactionId,
        hostile = hostile,
        enabled = enabled,
        currentSubmarketFactionId = currentFactionId,
        currentRepOrdinal = -1,
        isMilitary = false,
    )

    /** Fine-grained access check honoring submarket faction ownership, commissions and standing downgrades (M19). */
    fun matchesAccess(
        currentFactionId: String?,
        currentCommissionFactionId: String?,
        hostile: Boolean,
        enabled: Boolean,
        currentSubmarketFactionId: String?,
        currentRepOrdinal: Int,
        isMilitary: Boolean,
    ): Boolean {
        if (!enabled || hostile) return false
        if (currentFactionId == null || currentFactionId != factionId) return false
        val expectedSubFaction = submarketFactionId ?: factionId
        if (currentSubmarketFactionId != null && currentSubmarketFactionId != expectedSubFaction) return false
        if (requiresCommission && currentCommissionFactionId != expectedSubFaction) return false
        if (isMilitary) {
            if (hadCommission && currentCommissionFactionId != expectedSubFaction) return false
            if (hasCapturedRep && capturedRepOrdinal >= 0 && currentRepOrdinal >= 0 && currentRepOrdinal < capturedRepOrdinal) {
                return false
            }
        }
        return true
    }

    @Suppress("SENSELESS_COMPARISON")
    private fun readResolve(): Any {
        if (quotes == null) quotes = ArrayList()
        if (!hasCapturedRep) capturedRepOrdinal = -1
        if (source == null) source = IntelSource.PLAYER_VISIT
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

    /** Filters quotes inside an existing snapshot and bumps [version] if any were dropped (M19). */
    fun retainQuotes(marketId: String, submarketId: String, keep: (RareQuote) -> Boolean): Int {
        val snap = snapshots[channelKey(marketId, submarketId)] ?: return 0
        val before = snap.quotes.size
        snap.quotes.removeAll { !keep(it) }
        val removed = before - snap.quotes.size
        if (removed > 0) version++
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
    ): ChannelSnapshot? = validSnapshot(
        marketId = marketId,
        submarketId = submarketId,
        currentFactionId = currentFactionId,
        currentCommissionFactionId = currentCommissionFactionId,
        hostile = hostile,
        enabled = enabled,
        currentSubmarketFactionId = currentFactionId,
        currentRepOrdinal = -1,
        isMilitary = false,
    )

    fun validSnapshot(
        marketId: String,
        submarketId: String,
        currentFactionId: String?,
        currentCommissionFactionId: String?,
        hostile: Boolean,
        enabled: Boolean,
        currentSubmarketFactionId: String?,
        currentRepOrdinal: Int,
        isMilitary: Boolean,
    ): ChannelSnapshot? {
        val key = channelKey(marketId, submarketId)
        val snap = snapshots[key] ?: return null
        if (!isRecordedTime(snap.seenAt) || !snap.matchesAccess(
                currentFactionId = currentFactionId,
                currentCommissionFactionId = currentCommissionFactionId,
                hostile = hostile,
                enabled = enabled,
                currentSubmarketFactionId = currentSubmarketFactionId,
                currentRepOrdinal = currentRepOrdinal,
                isMilitary = isMilitary,
            )
        ) {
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
