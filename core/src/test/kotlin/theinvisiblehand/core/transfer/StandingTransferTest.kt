package theinvisiblehand.core.transfer

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import theinvisiblehand.core.time.GameClock
import theinvisiblehand.core.dispatch.CargoKey
import theinvisiblehand.core.dispatch.CargoKind
import theinvisiblehand.core.dispatch.CargoRoom

class StandingTransferTest {
    private val metals = CargoKey(CargoKind.COMMODITY, "metals")
    private val fuel = CargoKey(CargoKind.COMMODITY, "fuel")
    private val core = CargoKey(CargoKind.COMMODITY, "alpha_core")
    private val modspec = CargoKey(CargoKind.SPECIAL, "modspec", "hardenedshieldemitter")

    private class Clock(var day: Float) : GameClock {
        override fun now(): Long = (day * MS_PER_DAY).toLong()
        override fun daysSince(timestamp: Long): Float = day - timestamp / MS_PER_DAY

        companion object {
            const val MS_PER_DAY = 1000f
        }
    }

    private fun line(key: CargoKey, amount: Float) = StandingLine(key.kind, key.id, key.data, key.id, amount)

    private fun standing(kind: StandingKind, vararg lines: StandingLine) =
        StandingTransfer("s", "fleet", kind, 0L, listOf("a", "b"), if (kind == StandingKind.CLEAR) null else "hub", lines.toList())

    private val sellable: (CargoKey) -> Boolean = { it.kind != CargoKind.SPECIAL && it != core }

    @Test
    fun `gathering takes the picked kinds, or every kind, in whole units`() {
        val stock = mapOf(metals to 120.6f, fuel to 40f, modspec to 1f)
        val picked = standing(StandingKind.GATHER, line(metals, 0f))
        assertEquals(mapOf(metals to 120f), picked.plan(stock, emptyMap(), sellable))

        picked.everything = true
        assertEquals(mapOf(metals to 120f, fuel to 40f, modspec to 1f), picked.plan(stock, emptyMap(), sellable))
    }

    @Test
    fun `clearing sells what lies beyond the amounts kept, and only what a market may buy`() {
        val clear = standing(StandingKind.CLEAR, line(metals, 100f), line(fuel, 500f))
        val stock = mapOf(metals to 350f, fuel to 200f, core to 2f, modspec to 1f, CargoKey(CargoKind.COMMODITY, "food") to 30f)
        assertEquals(mapOf(metals to 250f, CargoKey(CargoKind.COMMODITY, "food") to 30f), clear.plan(stock, emptyMap(), sellable))
    }

    @Test
    fun `topping up brings what the destination lacks, as far as the source holds it`() {
        val topUp = standing(StandingKind.TOP_UP, line(metals, 500f), line(fuel, 300f))
        val destination = mapOf(metals to 200f, fuel to 300f)
        assertEquals(mapOf(metals to 120f), topUp.plan(mapOf(metals to 120f, fuel to 999f), destination, sellable))
        assertEquals(mapOf(metals to 300f), topUp.plan(mapOf(metals to 1000f), destination, sellable))
    }

    @Test
    fun `an interval schedule is due once its days have passed since the last cycle`() {
        val clock = Clock(10f)
        val s = standing(StandingKind.GATHER).apply { schedule = StandingSchedule.EVERY_14_DAYS }
        assertTrue(s.isDue(clock, 0, 1), "never run yet")
        s.startCycle(clock.now(), 0, listOf("a"))
        clock.day = 23f
        assertFalse(s.isDue(clock, 0, 14))
        clock.day = 24f
        assertTrue(s.isDue(clock, 0, 15))
    }

    @Test
    fun `after production a cycle is due once a month, from its second day`() {
        val clock = Clock(0f)
        val s = standing(StandingKind.GATHER).apply { schedule = StandingSchedule.AFTER_PRODUCTION }
        assertFalse(s.isDue(clock, 5, 1))
        assertTrue(s.isDue(clock, 5, 2))
        s.startCycle(clock.now(), 5, listOf("a"))
        assertFalse(s.isDue(clock, 5, 20))
        assertTrue(s.isDue(clock, 6, 2))
    }

    @Test
    fun `run now starts a cycle whatever the schedule, once`() {
        val clock = Clock(1f)
        val s = standing(StandingKind.GATHER).apply { schedule = StandingSchedule.EVERY_90_DAYS }
        s.startCycle(clock.now(), 0, emptyList())
        assertFalse(s.isDue(clock, 0, 2))
        s.runNow = true
        assertTrue(s.isDue(clock, 0, 2))
        s.startCycle(clock.now(), 0, listOf("a"))
        assertFalse(s.runNow)
    }

    @Test
    fun `a cycle visits its sources in turn`() {
        val s = standing(StandingKind.GATHER)
        s.startCycle(0L, 0, listOf("a", "b"))
        assertTrue(s.inCycle())
        assertEquals("a", s.nextSource())
        assertEquals("b", s.nextSource())
        assertNull(s.nextSource())
        assertFalse(s.inCycle())
    }

    @Test
    fun `a run that moved and sold nothing is not counted`() {
        val s = standing(StandingKind.GATHER)
        s.record(1L, 0, 0, 0, 0f, 0f)
        s.record(2L, 300, 1, 0, 0f, 5f)
        assertEquals(1, s.runs)
        assertEquals(5f, s.towFees)
    }

    @Test
    fun `fill is measured by the fullest of hold, tanks and berths`() {
        val room = CargoRoom(1000f, 500f, 0f)
        assertEquals(0.5f, StandingTransfer.fill(CargoRoom(100f, 250f, 0f), room))
        assertTrue(StandingTransfer.fill(CargoRoom(0f, 0f, 10f), room) > 1f, "crew with no berths never fits")
    }

    @Test
    fun `top-up reorder threshold skips restocking above s and tops up to S at or below s`() {
        val topUp = standing(StandingKind.TOP_UP, line(metals, 500f)).apply { reorderRatio = 0.5f }
        // Above trigger (250): do not launch.
        assertTrue(topUp.plan(mapOf(metals to 999f), mapOf(metals to 251f), sellable).isEmpty())
        assertTrue(topUp.topUpNeed(mapOf(metals to 251f)).isEmpty())
        // At trigger (250): top up all the way to 500 (need 250).
        assertEquals(mapOf(metals to 250f), topUp.plan(mapOf(metals to 999f), mapOf(metals to 250f), sellable))
        // Below trigger (100): top up to 500 (need 400).
        assertEquals(mapOf(metals to 400f), topUp.plan(mapOf(metals to 999f), mapOf(metals to 100f), sellable))
        // Continuation ignores threshold so multi-source loads still reach S.
        assertEquals(mapOf(metals to 150f), topUp.plan(mapOf(metals to 999f), mapOf(metals to 350f), ignoreThreshold = true, sellable = sellable))
    }

    @Test
    fun `top-up reorder ratio of zero normalizes to any shortage`() {
        val topUp = standing(StandingKind.TOP_UP, line(metals, 500f)).apply { reorderRatio = 0f }
        assertEquals(mapOf(metals to 1f), topUp.plan(mapOf(metals to 10f), mapOf(metals to 499f), sellable))
    }
}
