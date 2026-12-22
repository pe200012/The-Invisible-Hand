package theinvisiblehand.core.transfer

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import theinvisiblehand.core.dispatch.CargoKey
import theinvisiblehand.core.dispatch.CargoKind
import kotlin.math.hypot

class MilkRunTest {
    private val metals = CargoKey(CargoKind.COMMODITY, "metals")
    private val food = CargoKey(CargoKind.COMMODITY, "food")

    private fun routeLength(start: String, stops: List<String>, end: String, dist: (String, String) -> Float): Float {
        if (stops.isEmpty()) return dist(start, end)
        var total = dist(start, stops.first())
        for (i in 0 until stops.lastIndex) total += dist(stops[i], stops[i + 1])
        total += dist(stops.last(), end)
        return total
    }

    @Test
    fun `four stops are ordered shorter than the scrambled input list`() {
        val coords = mapOf(
            "start" to (0f to 0f),
            "s1" to (2f to 0f),
            "s2" to (6f to 1f),
            "s3" to (12f to 0f),
            "s4" to (18f to 1f),
            "end" to (20f to 0f),
        )
        val dist: (String, String) -> Float = { a, b ->
            val (ax, ay) = coords.getValue(a)
            val (bx, by) = coords.getValue(b)
            hypot(ax - bx, ay - by)
        }
        val scrambled = listOf("s4", "s1", "s3", "s2")
        val ordered = MilkRun.orderStops("start", scrambled, "end", dist)

        assertEquals(scrambled.toSet(), ordered.toSet())
        val rawCost = routeLength("start", scrambled, "end", dist)
        val optCost = routeLength("start", ordered, "end", dist)
        assertTrue(optCost < rawCost * 0.5f, "expected much shorter milk run: $optCost vs $rawCost")
        assertEquals(listOf("s1", "s2", "s3", "s4"), ordered)
    }

    @Test
    fun `top-up prefers closer sources to destination and drops redundant far sources`() {
        val coords = mapOf(
            "start" to (0f to 0f),
            "near" to (9f to 0f),
            "mid" to (5f to 0f),
            "far" to (-30f to 0f),
            "dest" to (10f to 0f),
        )
        val dist: (String, String) -> Float = { a, b ->
            val (ax, ay) = coords.getValue(a)
            val (bx, by) = coords.getValue(b)
            hypot(ax - bx, ay - by)
        }
        val stocks = mapOf(
            "near" to mapOf(metals to 150f),
            "mid" to mapOf(metals to 200f, food to 50f),
            "far" to mapOf(metals to 1000f, food to 1000f),
        )
        // Only metals needed (100): nearest source covers it completely.
        val single = MilkRun.planTopUpStops("start", listOf("far", "mid", "near"), "dest", mapOf(metals to 100f), { stocks.getValue(it) }, dist)
        assertEquals(listOf("near"), single)

        // Both metals (250) and food (40): near + mid cover everything; far is truncated.
        val two = MilkRun.planTopUpStops("start", listOf("far", "mid", "near"), "dest", mapOf(metals to 250f, food to 40f), { stocks.getValue(it) }, dist)
        assertEquals(listOf("mid", "near"), two)
    }
}
