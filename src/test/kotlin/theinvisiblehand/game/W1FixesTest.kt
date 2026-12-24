package theinvisiblehand.game

import com.fs.starfarer.api.campaign.CargoAPI
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import theinvisiblehand.core.autotrade.AgentPhase
import theinvisiblehand.core.dispatch.CargoKey
import theinvisiblehand.core.dispatch.CargoKind
import theinvisiblehand.core.dispatch.CargoRoom
import theinvisiblehand.core.logistics.TowDisposition
import theinvisiblehand.dispatch.LootDispatchManager
import theinvisiblehand.logistics.Hauls
import theinvisiblehand.logistics.Logistics
import theinvisiblehand.procurement.TowedShips
import java.lang.reflect.Proxy

class W1FixesTest {

    // --- Cross-module mutual exclusion (C1 / C3) -----------------------------------------------

    @Test
    fun `Logistics refuses to hijack auto-trading groups carrying cargo for loot dispatch`() {
        assertTrue(Logistics.hasTradeCargo(AgentPhase.TO_DEST, cargoCost = 0f))
        assertTrue(Logistics.hasTradeCargo(AgentPhase.OFFLOADING, cargoCost = 0f))
        assertTrue(Logistics.hasTradeCargo(AgentPhase.TO_SOURCE, cargoCost = 5_000f))
        assertFalse(Logistics.hasTradeCargo(AgentPhase.TO_SOURCE, cargoCost = 0f))
        assertFalse(Logistics.hasTradeCargo(AgentPhase.EVALUATING, cargoCost = 0f))
        assertFalse(Logistics.hasTradeCargo(AgentPhase.IDLE, cargoCost = 0f))

        assertFalse(Logistics.canAcceptDispatch(busy = false, isTaskGroup = true, mayInterrupt = true, carryingTradeCargo = true))
        assertFalse(Logistics.canAcceptDispatch(busy = true, isTaskGroup = true, mayInterrupt = true, carryingTradeCargo = false))
        assertFalse(Logistics.canAcceptDispatch(busy = false, isTaskGroup = true, mayInterrupt = false, carryingTradeCargo = false))
        assertFalse(Logistics.canAcceptDispatch(busy = false, isTaskGroup = false, mayInterrupt = true, carryingTradeCargo = false))
        assertTrue(Logistics.canAcceptDispatch(busy = false, isTaskGroup = true, mayInterrupt = true, carryingTradeCargo = false))
    }

    // --- PlayerTreasury.withdraw validation & float-precision guard (C4 / M3) ------------------

    @Test
    fun `PlayerTreasury withdraw rejects non-finite, negative, overdraft and zero-delta float deductions`() {
        var balance = 1_000f
        fun withdraw(amount: Float) = PlayerTreasury.withdrawFrom(
            amount,
            read = { balance },
            subtract = { balance -= it },
            add = { balance += it },
        )

        assertFalse(withdraw(Float.NaN))
        assertFalse(withdraw(Float.POSITIVE_INFINITY))
        assertFalse(withdraw(Float.NEGATIVE_INFINITY))
        assertFalse(withdraw(-10f))
        assertFalse(withdraw(1_001f))
        assertEquals(1_000f, balance, 1e-4f)

        assertTrue(withdraw(0f))
        assertTrue(withdraw(250f))
        assertEquals(750f, balance, 1e-4f)

        // Exact Float32 precision-loss counterexample from review M3: 33_554_432f - 1f == 33_554_432f
        balance = 33_554_432f
        assertFalse(withdraw(1f))
        assertEquals(33_554_432f, balance, 0f)

        // Simulated ignored subtract
        balance = 500f
        val ignored = PlayerTreasury.withdrawFrom(100f, read = { balance }, subtract = {}, add = { balance += it })
        assertFalse(ignored)
        assertEquals(500f, balance, 0f)
    }

    // --- CargoRules.move verifies actual removal (C4) ------------------------------------------

    @Test
    fun `CargoRules move transfers only the quantity actually removed from source`() {
        var sourceQty = 10f
        var destQty = 0f
        val food = CargoKey(CargoKind.COMMODITY, "food")
        val from = stub<CargoAPI> { method, args ->
            when (method) {
                "getQuantity" -> sourceQty
                "removeItems" -> {
                    // Simulate partial removal failure returning false (only removes 4 even though 10 were requested)
                    sourceQty = (sourceQty - 4f).coerceAtLeast(0f)
                    false
                }
                "addItems" -> {
                    sourceQty += args!![2] as Float
                    null
                }
                else -> error(method)
            }
        }
        val to = stub<CargoAPI> { method, args ->
            when (method) {
                "getQuantity" -> destQty
                "addItems" -> {
                    destQty += args!![2] as Float
                    null
                }
                else -> error(method)
            }
        }

        val moved = CargoRules.move(from, to, food, 10f)
        assertEquals(4f, moved, 1e-4f)
        assertEquals(6f, sourceQty, 1e-4f)
        assertEquals(4f, destQty, 1e-4f)

        // Rejects non-finite and non-positive amounts
        assertEquals(0f, CargoRules.move(from, to, food, Float.NaN), 1e-4f)
        assertEquals(0f, CargoRules.move(from, to, food, -5f), 1e-4f)
        assertEquals(4f, destQty, 1e-4f)
    }

    // --- TradeBooks plugin failure stops missing/sector side effects (C4) ----------------------

    @Test
    fun `TradeBooks reportWith aborts without adding missing impact or notifying sector when plugin throws`() {
        var sectorCalled = false
        var shelfUpdated = false
        var missingApplied = false
        var errorSeen: Throwable? = null

        val result = TradeBooks.reportWith(
            hasTracker = true,
            transponderOn = false,
            computeMissing = { 12_000f },
            reportPlugin = { throw RuntimeException("plugin write failed") },
            reportSector = { sectorCalled = true },
            updateShelf = { shelfUpdated = true },
            applyMissing = { missingApplied = true },
            onPluginError = { errorSeen = it },
            onSectorError = { error("should not run") },
        )

        assertEquals(TradeBooks.ReportResult.PLUGIN_FAILED, result)
        assertFalse(sectorCalled)
        assertFalse(shelfUpdated)
        assertFalse(missingApplied)
        assertTrue(errorSeen is RuntimeException)
    }

    @Test
    fun `TradeBooks reportWith succeeds and applies missing impact after plugin succeeds`() {
        val order = ArrayList<String>()
        var applied = 0f

        val result = TradeBooks.reportWith(
            hasTracker = true,
            transponderOn = false,
            computeMissing = { 5_000f },
            reportPlugin = { order += "plugin" },
            reportSector = { order += "sector" },
            updateShelf = { order += "shelf" },
            applyMissing = { applied = it; order += "missing" },
            onPluginError = { error("unexpected") },
            onSectorError = { error("unexpected") },
        )

        assertEquals(TradeBooks.ReportResult.REPORTED, result)
        assertEquals(listOf("plugin", "sector", "shelf", "missing"), order)
        assertEquals(5_000f, applied, 1e-4f)
    }

    // --- LTV write exception isolation (C4) ----------------------------------------------------

    @Test
    fun `Economy reportDepositWith returns UNKNOWN instead of falling back silently on LTV failure`() {
        var logged = false
        val runtimeFailure = Economy.reportDepositWith(
            activeLtv = true,
            write = { throw RuntimeException("LTV stockpile boom") },
            onLinkageError = { error("wrong handler") },
            onRuntimeError = { logged = true },
        )
        assertEquals(DepositResult.UNKNOWN, runtimeFailure)
        assertTrue(logged)

        var disabled = false
        val linkageFailure = Economy.reportDepositWith(
            activeLtv = true,
            write = { throw NoSuchMethodError("LTV ABI mismatch") },
            onLinkageError = { disabled = true },
            onRuntimeError = { error("wrong handler") },
        )
        assertEquals(DepositResult.UNKNOWN, linkageFailure)
        assertTrue(disabled)

        assertEquals(
            DepositResult.UNAVAILABLE,
            Economy.reportDepositWith(
                activeLtv = false,
                write = { error("should not invoke") },
                onLinkageError = {},
                onRuntimeError = {},
            ),
        )
    }

    // --- Dispatch capacity & reach guards (C7) -------------------------------------------------

    @Test
    fun `LootDispatchManager checks whole-manifest hold capacity and same-container reach`() {
        val room = CargoRoom(cargo = 500f, fuel = 200f, personnel = 50f)
        assertTrue(LootDispatchManager.canLoadWholeManifest(room, CargoRoom(500f, 200f, 50f)))
        assertFalse(LootDispatchManager.canLoadWholeManifest(room, CargoRoom(501f, 0f, 0f)))
        assertFalse(LootDispatchManager.canLoadWholeManifest(room, CargoRoom(0f, 201f, 0f)))
        assertFalse(LootDispatchManager.canLoadWholeManifest(room, CargoRoom(0f, 0f, 51f)))

        val locA = Any()
        val locB = Any()
        assertTrue(LootDispatchManager.isWithinReach(locA, locA, playerAlive = true, targetExpired = false, distance = 300f, maxDistance = 300f))
        assertFalse(LootDispatchManager.isWithinReach(locA, locB, playerAlive = true, targetExpired = false, distance = 0f, maxDistance = 300f))
        assertFalse(LootDispatchManager.isWithinReach(null, locA, playerAlive = true, targetExpired = false, distance = 0f, maxDistance = 300f))
        assertFalse(LootDispatchManager.isWithinReach(locA, locA, playerAlive = false, targetExpired = false, distance = 0f, maxDistance = 300f))
        assertFalse(LootDispatchManager.isWithinReach(locA, locA, playerAlive = true, targetExpired = true, distance = 0f, maxDistance = 300f))
        assertFalse(LootDispatchManager.isWithinReach(locA, locA, playerAlive = true, targetExpired = false, distance = 301f, maxDistance = 300f))
    }

    // --- Towed ship unique ownership & fleet cap guards (C7) -----------------------------------

    @Test
    fun `TowedShips and Hauls enforce unique ownership, duplicate id rejection and maxShipsInFleet`() {
        assertTrue(TowedShips.canClaim(existingOrderId = null, existingDisposition = null, targetOrderId = "o1"))
        assertTrue(TowedShips.canClaim(existingOrderId = "o1", existingDisposition = TowDisposition.TOWED, targetOrderId = "o1"))
        assertFalse(TowedShips.canClaim(existingOrderId = "o1", existingDisposition = TowDisposition.TOWED, targetOrderId = "o2"))
        assertTrue(TowedShips.canClaim(existingOrderId = "o1", existingDisposition = TowDisposition.STORED, targetOrderId = "o2"))
        assertTrue(TowedShips.canClaim(existingOrderId = "o1", existingDisposition = TowDisposition.HANDED_OVER, targetOrderId = "o2"))

        assertTrue(Hauls.canAddShipToFleet(currentCount = 29, maxShips = 30, existingIds = setOf("m1"), memberId = "m2"))
        assertFalse(Hauls.canAddShipToFleet(currentCount = 30, maxShips = 30, existingIds = setOf("m1"), memberId = "m2"))
        assertFalse(Hauls.canAddShipToFleet(currentCount = 10, maxShips = 30, existingIds = setOf("m1"), memberId = "m1"))

        assertTrue(Hauls.canAddShipToStorage(existingIds = setOf("m1"), memberId = "m2"))
        assertFalse(Hauls.canAddShipToStorage(existingIds = setOf("m1"), memberId = "m1"))
    }

    private inline fun <reified T> stub(crossinline answer: (String, Array<out Any?>?) -> Any?): T =
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(T::class.java)) { _, method, args -> answer(method.name, args) } as T
}
