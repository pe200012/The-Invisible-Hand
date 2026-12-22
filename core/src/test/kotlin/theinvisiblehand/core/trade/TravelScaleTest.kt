package theinvisiblehand.core.trade

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class TravelScaleTest {
    @Test
    fun `matches vanilla at burn 7_5 and scales linearly around it`() {
        assertEquals(1.0f, TravelScale.fromSpeedPerDay(1500f), 1e-4f)
        assertEquals(1.25f, TravelScale.fromSpeedPerDay(1200f), 1e-4f)
        assertEquals(0.75f, TravelScale.fromSpeedPerDay(2000f), 1e-4f)
    }

    @Test
    fun `clamps extreme, zero, negative and non-finite inputs`() {
        assertEquals(TravelScale.MIN_BURN, TravelScale.sustainedBurn(1f), 1e-4f)
        assertEquals(TravelScale.MIN_BURN, TravelScale.sustainedBurn(Float.NaN), 1e-4f)
        assertEquals(TravelScale.MAX_SCALE, TravelScale.fromSpeedPerDay(100f), 1e-4f)
        assertEquals(1f, TravelScale.fromSpeedPerDay(0f), 1e-4f)
        assertEquals(1f, TravelScale.fromSpeedPerDay(-500f), 1e-4f)
        assertEquals(1f, TravelScale.fromSpeedPerDay(Float.NaN), 1e-4f)
        assertEquals(TravelScale.MIN_SCALE, TravelScale.fromSpeedPerDay(10_000f), 1e-4f)
        assertEquals(1f, TravelScale.fromSpeedPerDay(Float.POSITIVE_INFINITY), 1e-4f)
    }

    @Test
    fun `does not scale unreachable sentinel distance`() {
        val unreachable = 1e6f
        assertEquals(unreachable, TravelScale.apply(unreachable, 2.5f, unreachable))
        assertEquals(25f, TravelScale.apply(10f, 2.5f, unreachable), 1e-4f)
    }
}
