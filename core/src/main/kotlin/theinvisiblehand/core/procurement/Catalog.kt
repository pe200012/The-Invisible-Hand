package theinvisiblehand.core.procurement

/** Tabs of the procurement window; [ITEMS] holds hullmod specs and other special items. */
enum class CatalogTab { SHIPS, WEAPONS, FIGHTERS, ITEMS, COMMODITIES }

enum class CatalogSort { PRICE, DISTANCE, NAME }

/**
 * One row of the procurement window: goods of one kind on sale across the sector, or one ship.
 * [searchText] holds every word a search may match, lower case.
 */
class CatalogEntry(
    val lineId: String,
    val tab: CatalogTab,
    val name: String,
    val searchText: String,
    /** The lowest legal price, or the lowest black-market price if that is the only source. */
    val unitPrice: Float,
    val stock: Int,
    val markets: Int,
    /** Days from the task group to the nearest market selling it. */
    val days: Float,
)

object Catalog {
    fun tokens(query: String): List<String> = query.lowercase().split(WHITESPACE).filter { it.isNotEmpty() }

    /** Every word of the query appears in the entry's search text. */
    fun matches(entry: CatalogEntry, tokens: List<String>): Boolean = tokens.all { it in entry.searchText }

    fun select(entries: Collection<CatalogEntry>, tab: CatalogTab, query: String, sort: CatalogSort): List<CatalogEntry> {
        val words = tokens(query)
        val hits = entries.filter { it.tab == tab && matches(it, words) }
        return when (sort) {
            CatalogSort.PRICE -> hits.sortedWith(compareBy<CatalogEntry> { it.unitPrice }.thenBy { it.name })
            CatalogSort.DISTANCE -> hits.sortedWith(compareBy<CatalogEntry> { it.days }.thenBy { it.unitPrice })
            CatalogSort.NAME -> hits.sortedWith(compareBy<CatalogEntry> { it.name }.thenBy { it.unitPrice })
        }
    }

    /** Matches of the query on each tab, so the tabs can show where a search found something. */
    fun counts(entries: Collection<CatalogEntry>, query: String): Map<CatalogTab, Int> {
        val words = tokens(query)
        val out = CatalogTab.entries.associateWith { 0 }.toMutableMap()
        for (entry in entries) if (matches(entry, words)) out[entry.tab] = out.getValue(entry.tab) + 1
        return out
    }

    private val WHITESPACE = Regex("\\s+")
}
