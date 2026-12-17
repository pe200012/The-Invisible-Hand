package theinvisiblehand.core.transfer

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import theinvisiblehand.core.dispatch.CargoKey
import theinvisiblehand.core.dispatch.CargoKind

class StorageIndexTest {
    private fun goods(id: String, name: String, quantity: Float = 10f) =
        StoredGoods(CargoKey(CargoKind.COMMODITY, id), name, quantity, name.lowercase())

    private fun ship(id: String, name: String, hull: String) = StoredShip(id, name, "${name.lowercase()} ${hull.lowercase()}")

    private val culann = StorageEntry("culann", "Culann", 4f, listOf(goods("metals", "Metals", 3000f)), listOf(ship("s1", "ISS Ajax", "Eagle-class")))
    private val jangala = StorageEntry("jangala", "Jangala", 1f, listOf(goods("hand_weapons", "Heavy Armaments"), goods("metals", "Metals")), emptyList())
    private val empty = StorageEntry("asher", "Asher", 0.5f, emptyList(), emptyList())

    @Test
    fun `without a search every stocked storage shows, nearest first, and empty ones only when asked for`() {
        val hits = StorageIndex.select(listOf(culann, empty, jangala), "  ")
        assertEquals(listOf("jangala", "culann"), hits.map { it.entry.marketId })
        assertTrue(hits.all { it.matches == 0 })
        assertEquals(listOf("asher", "jangala", "culann"), StorageIndex.select(listOf(culann, empty, jangala), "", withEmpty = true).map { it.entry.marketId })
    }

    @Test
    fun `a search keeps the storages holding a match and names what matched`() {
        val hits = StorageIndex.select(listOf(culann, jangala), "metal")
        assertEquals(listOf("jangala", "culann"), hits.map { it.entry.marketId })
        assertEquals(listOf("metals"), hits[1].goods.map { it.key.id })
        assertEquals(0, hits[1].ships.size)
    }

    @Test
    fun `ships match by name or hull, and every word must match the same thing`() {
        assertEquals(listOf("s1"), StorageIndex.select(listOf(culann, jangala), "EAGLE").single().ships.map { it.memberId })
        assertEquals(listOf("s1"), StorageIndex.select(listOf(culann), "ajax eagle").single().ships.map { it.memberId })
        assertEquals(emptyList<StorageHit>(), StorageIndex.select(listOf(culann, jangala), "ajax metals"))
    }
}
