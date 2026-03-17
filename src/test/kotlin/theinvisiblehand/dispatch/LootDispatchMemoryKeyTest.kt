package theinvisiblehand.dispatch

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LootDispatchMemoryKeyTest {
    @Test
    fun `memory keys used with fleet memory start with dollar prefix`() {
        assertTrue(
            LootDispatchManager.MEM_KEY_DISPATCH_ID.startsWith("$"),
            "Dispatch id memory key must start with $ for Starsector MemoryAPI"
        )
        assertTrue(
            LootDispatchManager.MEM_KEY_SCRIPT_INSTANCE.startsWith("$"),
            "Script instance memory key must start with $ for Starsector MemoryAPI"
        )
    }
}
