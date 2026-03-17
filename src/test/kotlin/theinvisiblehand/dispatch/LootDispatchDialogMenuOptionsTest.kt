package theinvisiblehand.dispatch

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class LootDispatchDialogMenuOptionsTest {
    @Test
    fun `dialog menu includes best route option in the expected order`() {
        assertEquals(
            listOf(
                "Target market",
                "Best route",
                "Commodity",
                "Dispatch",
                "Dismiss"
            ),
            LootDispatchDialogMenuOptions.labels()
        )
    }
}
