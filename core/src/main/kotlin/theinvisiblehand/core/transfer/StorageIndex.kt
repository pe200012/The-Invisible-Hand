package theinvisiblehand.core.transfer

import theinvisiblehand.core.dispatch.CargoKey
import theinvisiblehand.core.procurement.Catalog

/** Goods of one kind in a storage. [searchText] holds every word a search may match, lower case. */
class StoredGoods(val key: CargoKey, val name: String, val quantity: Float, val searchText: String)

/** A ship in a storage. */
class StoredShip(val memberId: String, val name: String, val searchText: String)

/** One of the player's storages, as the storage overview lists it. */
class StorageEntry(
    val marketId: String,
    val name: String,
    /** Days from the task group the overview was opened for. */
    val days: Float,
    val goods: List<StoredGoods>,
    val ships: List<StoredShip>,
) {
    val units: Int get() = goods.sumOf { it.quantity.toDouble() }.toInt()
}

/** A storage a search turned up, with what in it matched; both lists are empty when there was no search. */
class StorageHit(val entry: StorageEntry, val goods: List<StoredGoods>, val ships: List<StoredShip>) {
    val matches: Int get() = goods.size + ships.size
}

object StorageIndex {
    /**
     * The storages holding something that matches every word of [query], nearest first; all of them when
     * [query] is blank, empty storages only [withEmpty].
     */
    fun select(entries: Collection<StorageEntry>, query: String, withEmpty: Boolean = false): List<StorageHit> {
        val words = Catalog.tokens(query)
        val stocked = entries.filter { withEmpty || it.goods.isNotEmpty() || it.ships.isNotEmpty() }
            .sortedWith(compareBy<StorageEntry> { it.days }.thenBy { it.name })
        if (words.isEmpty()) return stocked.map { StorageHit(it, emptyList(), emptyList()) }
        return stocked.mapNotNull { entry ->
            val goods = entry.goods.filter { g -> words.all { it in g.searchText } }
            val ships = entry.ships.filter { s -> words.all { it in s.searchText } }
            if (goods.isEmpty() && ships.isEmpty()) null else StorageHit(entry, goods, ships)
        }
    }
}
