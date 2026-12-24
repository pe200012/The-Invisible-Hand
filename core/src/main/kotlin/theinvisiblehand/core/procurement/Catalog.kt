package theinvisiblehand.core.procurement

import theinvisiblehand.core.time.NEVER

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
    /** The lowest visible price across all currently enabled channels. */
    val unitPrice: Float,
    val stock: Int,
    val markets: Int,
    /** Days from the task group to the nearest market selling it. */
    val days: Float,
    /** Units observed fresh (or live) across currently enabled channels (m05). */
    val freshStock: Int = stock,
    /** Units observed solely in stale intel snapshots (m05). */
    val staleStock: Int = 0,
    /** Observation timestamp of the cheapest offer contributing [unitPrice]; [NEVER] for live reads (m05). */
    val priceSeenAt: Long = NEVER,
    /** True when [unitPrice] comes from a stale intel snapshot (m05). */
    val priceStale: Boolean = false,
    /** True when [unitPrice] comes from a black-market offer (m05). */
    val priceBlackMarket: Boolean = false,
    val priceMarketId: String? = null,
    val priceMarketName: String? = null,
)

data class OfferSummary(
    val totalStock: Int,
    val freshStock: Int,
    val staleStock: Int,
    val markets: Int,
    val minDays: Float,
    val bestOffer: Offer,
)

object Catalog {
    /** Recomputes aggregate stock (fresh vs stale) and lowest-price offer metadata across [offers] (m05). */
    fun summarizeOffers(offers: List<Offer>, daysTo: Map<String, Float>): OfferSummary? {
        if (offers.isEmpty()) return null
        val freshStock = offers.filter { !it.stale }.sumOf { it.available }
        val staleStock = offers.filter { it.stale }.sumOf { it.available }
        val best = offers.minWith(compareBy<Offer>({ it.unitPrice }, { it.stale }, { it.blackMarket }))
        return OfferSummary(
            totalStock = freshStock + staleStock,
            freshStock = freshStock,
            staleStock = staleStock,
            markets = offers.map { it.marketId }.distinct().size,
            minDays = offers.minOf { daysTo[it.marketId] ?: Float.MAX_VALUE },
            bestOffer = best,
        )
    }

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
