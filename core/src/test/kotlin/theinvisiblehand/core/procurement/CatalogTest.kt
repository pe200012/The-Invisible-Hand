package theinvisiblehand.core.procurement

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class CatalogTest {
    private fun entry(id: String, tab: CatalogTab, name: String, words: String, price: Float, days: Float) =
        CatalogEntry(id, tab, name, "$name $words".lowercase(), price, 1, 1, days)

    private val entries = listOf(
        entry("gauss", CatalogTab.WEAPONS, "Gauss Cannon", "large ballistic 大型 实弹", 24_000f, 9f),
        entry("mauler", CatalogTab.WEAPONS, "Heavy Mauler", "medium ballistic 中型 实弹", 6_000f, 2f),
        entry("tachyon", CatalogTab.WEAPONS, "Tachyon Lance", "large energy 大型 能量", 30_000f, 4f),
        entry("eagle", CatalogTab.SHIPS, "Eagle-class", "cruiser 巡洋舰", 140_000f, 4f),
    )

    @Test
    fun `every word of the query must match, in any order and case`() {
        assertEquals(listOf("gauss"), Catalog.select(entries, CatalogTab.WEAPONS, "BALLISTIC  large", CatalogSort.PRICE).map { it.lineId })
        assertEquals(listOf("gauss", "tachyon"), Catalog.select(entries, CatalogTab.WEAPONS, "大型", CatalogSort.PRICE).map { it.lineId })
        assertEquals(3, Catalog.select(entries, CatalogTab.WEAPONS, "", CatalogSort.PRICE).size)
    }

    @Test
    fun `the tab counts show where a search found something`() {
        val counts = Catalog.counts(entries, "a")
        assertEquals(3, counts[CatalogTab.WEAPONS])
        assertEquals(1, counts[CatalogTab.SHIPS])
        assertEquals(0, counts[CatalogTab.COMMODITIES])
        assertEquals(0, Catalog.counts(entries, "cruiser")[CatalogTab.WEAPONS])
    }

    @Test
    fun `results sort by price, distance or name`() {
        val tab = CatalogTab.WEAPONS
        assertEquals(listOf("mauler", "gauss", "tachyon"), Catalog.select(entries, tab, "", CatalogSort.PRICE).map { it.lineId })
        assertEquals(listOf("mauler", "tachyon", "gauss"), Catalog.select(entries, tab, "", CatalogSort.DISTANCE).map { it.lineId })
        assertEquals(listOf("gauss", "mauler", "tachyon"), Catalog.select(entries, tab, "", CatalogSort.NAME).map { it.lineId })
    }

    @Test
    fun `the cart keeps the order things were picked in and caps each line`() {
        val cart = Cart()
        cart.add("gauss", 5, max = 3)
        cart.add("eagle", 1, max = 1)
        cart.add("eagle", 1, max = 1)
        assertEquals(listOf("gauss" to 3, "eagle" to 1), cart.lines())
        cart.add("gauss", -3, max = 3)
        assertEquals(listOf("eagle" to 1), cart.lines())
        val copy = cart.copy()
        copy.remove("eagle")
        assertEquals(1, cart.quantity("eagle"))
    }
}
