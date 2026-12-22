package theinvisiblehand.core.procurement

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import theinvisiblehand.core.dispatch.CargoRoom
import kotlin.math.hypot

class PurchasePlannerTest {
    /** Markets on a plane; the task group starts at the origin; a day and a light-year per unit of distance. */
    private class Plane(private val at: Map<String, Pair<Float, Float>>) : TravelTimes {
        private fun distance(from: String?, to: String): Float {
            val (x0, y0) = from?.let { at.getValue(it) } ?: (0f to 0f)
            val (x1, y1) = at.getValue(to)
            return hypot(x1 - x0, y1 - y0)
        }

        override fun days(from: String?, to: String) = distance(from, to)

        override fun ly(from: String?, to: String) = distance(from, to)
    }

    private val noRoomNeeded = CargoRoom(0f, 0f, 0f)
    private val plenty = CargoRoom(10_000f, 10_000f, 10_000f)

    private fun planner(at: Map<String, Pair<Float, Float>>, costPerDay: Float = 100f) = PurchasePlanner(Plane(at), costPerDay, 0f)

    private fun PlannedRoute.units(market: String, line: String) =
        stops.filter { it.marketId == market }.flatMap { it.purchases }.filter { it.lineId == line }.sumOf { it.quantity }

    @Test
    fun `a cheaper black market next door does not displace a legal supplier`() {
        val at = mapOf("near" to (1f to 0f), "far" to (50f to 0f))
        val offers = listOf(Offer("near", "black", "gun", 2, 100f, blackMarket = true), Offer("far", "open", "gun", 2, 900f))
        val route = planner(at).plan(listOf(Want("gun", 2, noRoomNeeded)), offers, plenty, null)
        assertEquals("far", route.stops.single().marketId)
    }

    @Test
    fun `only the units left after both legal suppliers come from the black market at the same stop`() {
        val offers = listOf(
            Offer("a", "black", "gun", 10, 100f, blackMarket = true),
            Offer("a", "open", "gun", 2, 200f),
            Offer("a", "military", "gun", 1, 300f),
        )
        val route = planner(mapOf("a" to (1f to 0f))).plan(listOf(Want("gun", 5, noRoomNeeded)), offers, plenty, null)
        val purchases = route.stops.single().purchases
        assertEquals(listOf(false, false, true), purchases.map { it.blackMarket })
        assertEquals(listOf(2, 1, 2), purchases.map { it.quantity })
        assertEquals(900f, route.goodsCost)
    }

    @Test
    fun `an exhausted legal offer leaves the black market available`() {
        val offers = listOf(Offer("a", "open", "gun", 0, 10f), Offer("a", "black", "gun", 3, 150f, blackMarket = true))
        val route = planner(mapOf("a" to (1f to 0f))).plan(listOf(Want("gun", 2, noRoomNeeded)), offers, plenty, null)
        assertTrue(route.stops.single().purchases.single().blackMarket)
        assertEquals(2, route.units("a", "gun"))
    }

    @Test
    fun `a sold ship takes a legal replacement even when the picked ship came from a black market`() {
        val at = mapOf("yard" to (1f to 0f), "other" to (8f to 0f))
        val picked = Offer("yard", "black", "ship", 1, 80_000f, blackMarket = true)
        val want = Want("ship", 1, noRoomNeeded, marketId = "yard")
        val listed = planner(at).plan(listOf(want), listOf(picked), plenty, null)
        assertTrue(listed.stops.single().purchases.single().blackMarket)
        val replacements = listOf(picked.copy(replacement = true), Offer("other", "military", "ship", 1, 90_000f, replacement = true))
        val route = planner(at).plan(listOf(want.copy(marketId = null)), replacements, plenty, null)
        assertEquals("other", route.stops.single().marketId)
        assertTrue(route.stops.single().purchases.single().replacement)
    }

    @Test
    fun `a black market replacement stays distinguishable from the original listing on arrival`() {
        val offer = Offer("yard", "black", "ship", 1, 80_000f, blackMarket = true, replacement = true)
        val route = planner(mapOf("yard" to (1f to 0f))).plan(listOf(Want("ship", 1, noRoomNeeded)), listOf(offer), plenty, null)
        val purchase = route.stops.single().purchases.single()
        assertTrue(purchase.blackMarket && purchase.replacement)
    }

    @Test
    fun `a cheaper offer is not worth a detour that costs more than it saves`() {
        val at = mapOf("near" to (1f to 0f), "far" to (50f to 0f))
        val offers = listOf(Offer("near", "open", "gun", 2, 1_000f), Offer("far", "open", "gun", 2, 900f))
        val route = planner(at).plan(listOf(Want("gun", 2, noRoomNeeded)), offers, plenty, endMarketId = null)
        // The far market saves 200 credits but adds 49 days at 100 credits a day.
        assertEquals(listOf("near"), route.stops.map { it.marketId })
    }

    @Test
    fun `a cheaper offer wins once its savings outweigh the detour`() {
        val at = mapOf("near" to (1f to 0f), "far" to (3f to 0f))
        val offers = listOf(Offer("near", "open", "gun", 2, 10_000f), Offer("far", "open", "gun", 2, 5_000f))
        val route = planner(at).plan(listOf(Want("gun", 2, noRoomNeeded)), offers, plenty, endMarketId = null)
        assertEquals(listOf("far"), route.stops.map { it.marketId })
        assertEquals(10_000f, route.goodsCost)
    }

    @Test
    fun `a line short at its cheapest market is filled from the next`() {
        val at = mapOf("a" to (1f to 0f), "b" to (2f to 0f))
        val offers = listOf(Offer("a", "open", "gun", 3, 1_000f), Offer("b", "open", "gun", 10, 1_100f))
        val route = planner(at).plan(listOf(Want("gun", 5, noRoomNeeded)), offers, plenty, endMarketId = null)
        assertEquals(3, route.units("a", "gun"))
        assertEquals(2, route.units("b", "gun"))
        assertTrue(route.unsold.isEmpty())
    }

    @Test
    fun `a line split across markets is quoted at its dearest stop`() {
        val at = mapOf("a" to (1f to 0f), "b" to (2f to 0f))
        val offers = listOf(Offer("a", "open", "metals", 600, 100f), Offer("b", "open", "metals", 1_000, 130f))
        val route = planner(at).plan(listOf(Want("metals", 1_000, noRoomNeeded)), offers, plenty, endMarketId = null)
        // An average quote (112) would put market b outside a 10 percent tolerance although the player agreed to it.
        assertEquals(mapOf("metals" to 130f), route.quotes())
    }

    @Test
    fun `a line tied to one market reports what that market no longer has`() {
        val at = mapOf("yard" to (1f to 0f), "other" to (2f to 0f))
        val offers = listOf(Offer("yard", "military", "lances", 1, 30_000f), Offer("other", "military", "lances", 5, 25_000f))
        val route = planner(at).plan(listOf(Want("lances", 3, noRoomNeeded, marketId = "yard")), offers, plenty, endMarketId = null)
        assertEquals(1, route.units("yard", "lances"))
        assertEquals(0, route.units("other", "lances"))
        assertEquals(mapOf("lances" to 2), route.unsold)
    }

    @Test
    fun `goods ride along to a market a ship already requires`() {
        val at = mapOf("shipyard" to (5f to 0f), "elsewhere" to (1f to 4f))
        val offers = listOf(
            Offer("shipyard", "military", "ship", 1, 80_000f),
            Offer("shipyard", "open", "gun", 4, 1_050f),
            Offer("elsewhere", "open", "gun", 4, 1_000f),
        )
        val wants = listOf(Want("ship", 1, noRoomNeeded, marketId = "shipyard"), Want("gun", 4, noRoomNeeded))
        val route = planner(at).plan(wants, offers, plenty, endMarketId = null)
        assertEquals(listOf("shipyard"), route.stops.map { it.marketId })
        assertEquals(4, route.units("shipyard", "gun"))
    }

    @Test
    fun `what is not for sale or does not fit aboard is reported, the rest still planned`() {
        val at = mapOf("a" to (1f to 0f))
        val offers = listOf(Offer("a", "open", "metals", 1_000, 30f))
        val room = CargoRoom(cargo = 300f, fuel = 0f, personnel = 0f)
        val wants = listOf(Want("metals", 500, CargoRoom(1f, 0f, 0f)), Want("gun", 2, noRoomNeeded))
        val route = planner(at).plan(wants, offers, room, endMarketId = null)
        assertEquals(300, route.units("a", "metals"))
        assertEquals(mapOf("metals" to 200), route.noRoom)
        assertEquals(mapOf("gun" to 2), route.unsold)
    }

    @Test
    fun `room taken by one line is no longer free for the next`() {
        val at = mapOf("a" to (1f to 0f))
        val offers = listOf(Offer("a", "open", "metals", 1_000, 30f), Offer("a", "open", "fuel", 1_000, 25f), Offer("a", "open", "supplies", 1_000, 100f))
        val room = CargoRoom(cargo = 300f, fuel = 100f, personnel = 0f)
        val wants = listOf(
            Want("metals", 200, CargoRoom(1f, 0f, 0f)),
            Want("fuel", 150, CargoRoom(0f, 1f, 0f)),
            Want("supplies", 200, CargoRoom(1f, 0f, 0f)),
        )
        val route = planner(at).plan(wants, offers, room, endMarketId = null)
        assertEquals(200, route.units("a", "metals"))
        assertEquals(100, route.units("a", "fuel"))
        assertEquals(100, route.units("a", "supplies"))
        assertEquals(mapOf("fuel" to 50, "supplies" to 100), route.noRoom)
    }

    @Test
    fun `stops are visited in an order without backtracking, and the trip ends at the storage`() {
        val at = mapOf("m3" to (3f to 0f), "m1" to (1f to 0f), "m2" to (2f to 0f), "home" to (4f to 0f))
        val offers = listOf(
            Offer("m3", "military", "s3", 1, 1f),
            Offer("m1", "military", "s1", 1, 1f),
            Offer("m2", "military", "s2", 1, 1f),
        )
        val wants = listOf("s3" to "m3", "s1" to "m1", "s2" to "m2").map { (line, market) -> Want(line, 1, noRoomNeeded, marketId = market) }
        val route = planner(at).plan(wants, offers, plenty, endMarketId = "home")
        assertEquals(listOf("m1", "m2", "m3"), route.stops.map { it.marketId })
        assertEquals(4f, route.days, 1e-3f)
    }

    @Test
    fun `units fitting counts only the kinds of room a unit takes`() {
        val room = CargoRoom(cargo = 10.5f, fuel = 0f, personnel = 3f)
        assertEquals(5, PurchasePlanner.unitsFitting(room, CargoRoom(2f, 0f, 0f)))
        assertEquals(3, PurchasePlanner.unitsFitting(room, CargoRoom(0f, 0f, 1f)))
        assertEquals(0, PurchasePlanner.unitsFitting(room, CargoRoom(0f, 1f, 0f)))
        assertEquals(Int.MAX_VALUE, PurchasePlanner.unitsFitting(room, CargoRoom(0f, 0f, 0f)))
    }

    @Test
    fun `a hub market consolidates two separate stops when cheaper overall`() {
        // Greedy for A picks m1 (2000 + 100 = 2100) over m3 (1800 + 350 = 2150).
        // With m1 in the route, greedy for B picks m2 (2000 + 100 = 2100) over m3 (1800 + 364 = 2164).
        // Total for [m1, m2] is 4200; consolidating into hub m3 costs only 3950.
        val at = mapOf("m1" to (1f to 0f), "m2" to (2f to 0f), "m3" to (0f to 3.5f))
        val offers = listOf(
            Offer("m1", "open", "a", 2, 1_000f),
            Offer("m2", "open", "b", 2, 1_000f),
            Offer("m3", "open", "a", 2, 900f),
            Offer("m3", "open", "b", 2, 900f),
        )
        val wants = listOf(Want("a", 2, noRoomNeeded), Want("b", 2, noRoomNeeded))
        val route = planner(at, costPerDay = 100f).plan(wants, offers, plenty, endMarketId = null)
        assertEquals(listOf("m3"), route.stops.map { it.marketId })
        assertEquals(2, route.units("m3", "a"))
        assertEquals(2, route.units("m3", "b"))
        assertEquals(3_600f, route.goodsCost)
    }

    @Test
    fun `a later stop that sells an earlier line cheaper takes over and drops the dearer stop`() {
        // Line A picks m1 first (1000 + 100 = 1100 vs m2 950 + 300 = 1250).
        // Line B is only at m2, which brings m2 into the route; A should reassign to m2 and drop m1.
        val at = mapOf("m1" to (1f to 0f), "m2" to (3f to 0f))
        val offers = listOf(
            Offer("m1", "open", "a", 1, 1_000f),
            Offer("m2", "open", "a", 1, 950f),
            Offer("m2", "open", "b", 1, 500f),
        )
        val wants = listOf(Want("a", 1, noRoomNeeded), Want("b", 1, noRoomNeeded))
        val route = planner(at, costPerDay = 100f).plan(wants, offers, plenty, endMarketId = null)
        assertEquals(listOf("m2"), route.stops.map { it.marketId })
        assertEquals(1, route.units("m2", "a"))
        assertEquals(1, route.units("m2", "b"))
        assertEquals(1_450f, route.goodsCost)
    }

    @Test
    fun `a scarce stop moves ahead of a common stop within the cost tolerance`() {
        // Origin -> common -> scarce is 1.0 + 1.487 = 2.487 days (cheaper total cost 11,248.7; scarce reached at 2.487).
        // Origin -> scarce -> common is 1.1 + 1.487 = 2.587 days (delta 10 < 3% of 11,248.7; scarce reached at 1.1).
        val at = mapOf(
            "common" to (0f to 1.0f),
            "scarce" to (1.1f to 0f),
            "alt1" to (20f to 0f),
            "alt2" to (21f to 0f),
        )
        val offers = listOf(
            Offer("common", "open", "supplies", 1, 1_000f),
            Offer("alt1", "open", "supplies", 1, 2_000f),
            Offer("alt2", "open", "supplies", 1, 2_000f),
            Offer("scarce", "military", "rare_gun", 1, 10_000f),
        )
        val wants = listOf(Want("supplies", 1, noRoomNeeded), Want("rare_gun", 1, noRoomNeeded))
        val route = planner(at, costPerDay = 100f).plan(wants, offers, plenty, endMarketId = null)
        assertEquals(listOf("scarce", "common"), route.stops.map { it.marketId })
    }

    @Test
    fun `a cheaper black market hub does not displace legal suppliers during local search`() {
        val at = mapOf("m1" to (0f to 6f), "m2" to (0f to -6f), "hub" to (1f to 0f))
        val offers = listOf(
            Offer("m1", "open", "a", 1, 1_000f),
            Offer("m2", "open", "b", 1, 1_000f),
            Offer("hub", "black", "a", 1, 100f, blackMarket = true),
            Offer("hub", "black", "b", 1, 100f, blackMarket = true),
        )
        val wants = listOf(Want("a", 1, noRoomNeeded), Want("b", 1, noRoomNeeded))
        val route = planner(at, costPerDay = 100f).plan(wants, offers, plenty, endMarketId = null)
        assertTrue(route.stops.flatMap { it.purchases }.none { it.blackMarket })
        assertEquals(setOf("m1", "m2"), route.stops.map { it.marketId }.toSet())
    }

    @Test
    fun `dropping an earlier stop cannot sacrifice an already filled line for another line's room`() {
        val at = mapOf("a" to (1f to 0f), "b" to (2f to 0f))
        val offers = listOf(
            Offer("a", "open", "x", 5, 100f),
            Offer("b", "open", "y", 10, 1f),
        )
        val wants = listOf(
            Want("x", 5, CargoRoom(1f, 0f, 0f)),
            Want("y", 10, CargoRoom(1f, 0f, 0f)),
        )
        val room = CargoRoom(cargo = 10f, fuel = 0f, personnel = 0f)
        val route = planner(at, costPerDay = 10f).plan(wants, offers, room, endMarketId = null)
        assertEquals(5, route.units("a", "x"))
        assertEquals(5, route.units("b", "y"))
        assertTrue(route.unsold.isEmpty())
        assertEquals(mapOf("y" to 5), route.noRoom)
    }

    @Test
    fun `dropping a legal stop cannot downgrade an earlier line to the black market even for more total units`() {
        val at = mapOf("a" to (1f to 0f), "b" to (2f to 0f))
        val offers = listOf(
            Offer("a", "open", "x", 1, 100f),
            Offer("a", "open", "z", 1, 50f),
            Offer("b", "black", "x", 1, 10f, blackMarket = true),
            Offer("b", "black", "y", 10, 1f, blackMarket = true),
        )
        val wants = listOf(
            Want("x", 1, CargoRoom(1f, 0f, 0f)),
            Want("z", 1, CargoRoom(1f, 0f, 0f)),
            Want("y", 10, CargoRoom(0.1f, 0f, 0f)),
        )
        val room = CargoRoom(cargo = 2.5f, fuel = 0f, personnel = 0f)
        val route = planner(at, costPerDay = 10f).plan(wants, offers, room, endMarketId = null)
        assertEquals(1, route.units("a", "x"))
        assertEquals(1, route.units("a", "z"))
        assertEquals(5, route.units("b", "y"))
        assertTrue(route.stops.flatMap { it.purchases }.filter { it.lineId == "x" }.none { it.blackMarket })
        assertTrue(route.unsold.isEmpty())
        assertEquals(mapOf("y" to 5), route.noRoom)
    }

    @Test
    fun `two replacement ship lines sharing a hull cannot allocate the same ship entity twice`() {
        val at = mapOf("a" to (1f to 0f), "b" to (5f to 0f))
        val offers = listOf(
            Offer("a", "military", "s1", 1, 10_000f, replacement = true, exclusiveId = "ship_a"),
            Offer("b", "military", "s1", 1, 12_000f, replacement = true, exclusiveId = "ship_b"),
            Offer("a", "military", "s2", 1, 10_000f, replacement = true, exclusiveId = "ship_a"),
            Offer("b", "military", "s2", 1, 12_000f, replacement = true, exclusiveId = "ship_b"),
        )
        val wants = listOf(
            Want("s1", 1, noRoomNeeded),
            Want("s2", 1, noRoomNeeded),
        )
        val route = planner(at, costPerDay = 100f).plan(wants, offers, plenty, endMarketId = null)
        assertEquals(setOf("a", "b"), route.stops.map { it.marketId }.toSet())
        assertEquals(1, route.stops.flatMap { it.purchases }.count { it.lineId == "s1" })
        assertEquals(1, route.stops.flatMap { it.purchases }.count { it.lineId == "s2" })
        assertTrue(route.unsold.isEmpty())
    }
}
