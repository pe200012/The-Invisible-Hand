package theinvisiblehand.dispatch

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class LootDispatchCargoSelectionSpecTest {
    @Test
    fun `selected quantity is limited by explicit selection`() {
        val spec = LootDispatchCargoSelectionSpec(
            mapOf(LootDispatchCargoKey.Commodity("ore") to 50f)
        )

        assertEquals(50f, spec.selectedQuantityFor(LootDispatchCargoKey.Commodity("ore"), 200f))
    }

    @Test
    fun `selected quantity never exceeds available amount`() {
        val spec = LootDispatchCargoSelectionSpec(
            mapOf(LootDispatchCargoKey.Commodity("ore") to 500f)
        )

        assertEquals(200f, spec.selectedQuantityFor(LootDispatchCargoKey.Commodity("ore"), 200f))
    }

    @Test
    fun `unselected entries resolve to zero quantity when explicit selection exists`() {
        val spec = LootDispatchCargoSelectionSpec(
            mapOf(LootDispatchCargoKey.Commodity("ore") to 50f)
        )

        assertEquals(0f, spec.selectedQuantityFor(LootDispatchCargoKey.Weapon("lightmg"), 5f))
    }
}
