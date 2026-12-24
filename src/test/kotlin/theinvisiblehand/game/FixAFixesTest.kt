package theinvisiblehand.game

import com.fs.starfarer.api.campaign.CargoAPI
import exerelin.campaign.submarkets.Nex_BlackMarketPlugin
import exerelin.campaign.submarkets.Nex_MilitarySubmarketPlugin
import exerelin.campaign.submarkets.Nex_OpenMarketPlugin
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import theinvisiblehand.autotrade.AutoTradeManager
import theinvisiblehand.autotrade.NetworkOperatingFeeLine
import theinvisiblehand.autotrade.TradeReport
import theinvisiblehand.autotrade.TradeReportLine
import theinvisiblehand.core.autotrade.AgentPhase
import theinvisiblehand.core.autotrade.FundingKind
import theinvisiblehand.core.autotrade.LotBasis
import theinvisiblehand.core.autotrade.LotLedger
import theinvisiblehand.core.combat.CombatIncidentLedger
import theinvisiblehand.core.dispatch.CargoKey
import theinvisiblehand.core.dispatch.CargoKind
import theinvisiblehand.logistics.Logistics
import java.lang.reflect.Proxy

class FixAFixesTest {
    private class CustomMarket : Nex_OpenMarketPlugin()

    @Test
    fun `isolate only audited Nex classes that inherit the vanilla transaction handler`() {
        for (type in listOf(Nex_OpenMarketPlugin::class.java, Nex_BlackMarketPlugin::class.java, Nex_MilitarySubmarketPlugin::class.java)) {
            assertTrue(TradeBooks.usesVanillaXpHandler(type))
            val handler = type.methods.single { it.name == "reportPlayerMarketTransaction" }
            assertEquals(type.superclass.getMethod(handler.name, *handler.parameterTypes), handler)
        }
        assertFalse(TradeBooks.usesVanillaXpHandler(CustomMarket::class.java))
    }


    // --- C01: Atomic commit rollback, CargoRules destination verification & TradeBooks LinkageError ---

    @Test
    fun `C01 executeAtomicCommit refunds prepay and reverses moved lines on short write or onCommitted throw`() {
        val log = ArrayList<String>()
        var wallet = 10_000L
        var movedFail = StarsectorTradeMarkets.executeAtomicCommit<String>(
            prepayCredits = 4_000L,
            withdraw = { amt -> wallet -= amt; true },
            refund = { amt -> wallet += amt; log += "refund:$amt" },
            moveCargo = { recordToFleet, _ ->
                recordToFleet("shelf", "ore", 10f)
                log += "move1"
                false
            },
            rollbackToFleet = { _, id, qty -> log += "undo_fleet:$id:$qty" },
            rollbackToShelf = { _, id, qty -> log += "undo_shelf:$id:$qty" },
            onCommitted = { error("must not commit") },
        )
        assertFalse(movedFail)
        assertEquals(10_000L, wallet)
        assertEquals(listOf("move1", "undo_fleet:ore:10.0", "refund:4000"), log)

        log.clear()
        movedFail = StarsectorTradeMarkets.executeAtomicCommit<String>(
            prepayCredits = 3_000L,
            withdraw = { amt -> wallet -= amt; true },
            refund = { amt -> wallet += amt; log += "refund:$amt" },
            moveCargo = { recordToFleet, recordToShelf ->
                recordToFleet("shelf", "ore", 5f)
                recordToShelf("shelf", "food", 8f)
                true
            },
            rollbackToFleet = { _, id, qty -> log += "undo_fleet:$id:$qty" },
            rollbackToShelf = { _, id, qty -> log += "undo_shelf:$id:$qty" },
            onCommitted = { throw RuntimeException("fee write failed") },
        )
        assertFalse(movedFail)
        assertEquals(10_000L, wallet)
        assertEquals(listOf("undo_fleet:ore:5.0", "undo_shelf:food:8.0", "refund:3000"), log)
    }

    @Test
    fun `C01 CargoRules move restores unadded shortfall and rolls back fully on addItems exception`() {
        var sourceQty = 10f
        var destQty = 0f
        val food = CargoKey(CargoKind.COMMODITY, "food")
        val from = stub<CargoAPI> { method, args ->
            when (method) {
                "getQuantity" -> sourceQty
                "removeItems" -> { sourceQty = (sourceQty - (args!![2] as Float)).coerceAtLeast(0f); true }
                "addItems" -> { sourceQty += args!![2] as Float; null }
                else -> error(method)
            }
        }
        val shortTo = stub<CargoAPI> { method, _ ->
            when (method) {
                "getQuantity" -> destQty
                "addItems" -> { destQty += 4f; null }
                else -> error(method)
            }
        }
        val moved = CargoRules.move(from, shortTo, food, 10f)
        assertEquals(4f, moved, 1e-4f)
        assertEquals(6f, sourceQty, 1e-4f)
        assertEquals(4f, destQty, 1e-4f)

        sourceQty = 10f
        val throwingTo = stub<CargoAPI> { method, _ ->
            when (method) {
                "getQuantity" -> 0f
                "addItems" -> throw RuntimeException("dest exploded")
                else -> error(method)
            }
        }
        var threw = false
        try {
            CargoRules.move(from, throwingTo, food, 10f)
        } catch (_: RuntimeException) {
            threw = true
        }
        assertTrue(threw)
        assertEquals(10f, sourceQty, 1e-4f)
    }

    @Test
    fun `C01 TradeBooks reportWith isolates LinkageError in sector listener without escaping`() {
        var captured: Throwable? = null
        val result = TradeBooks.reportWith(
            hasTracker = false,
            transponderOn = true,
            computeMissing = { 0f },
            reportPlugin = {},
            reportSector = { throw NoSuchMethodError("listener ABI changed") },
            updateShelf = {},
            applyMissing = {},
            onPluginError = { error("not plugin") },
            onSectorError = { captured = it },
        )
        assertEquals(TradeBooks.ReportResult.LISTENER_FAILED, result)
        assertTrue(captured is LinkageError)
    }

    // --- M01 & M02: Ownership transfer exclusion & open-lot dispatch block ---------------------

    @Test
    fun `M01 Logistics canResumeAutoTrade excludes only releasing order and rejects third-party holders`() {
        assertTrue(Logistics.canResumeAutoTrade(emptyList(), listOf("proc1"), emptyList(), releasingOrderId = "proc1"))
        assertTrue(Logistics.canResumeAutoTrade(emptyList(), emptyList(), listOf("xfer1"), releasingOrderId = "xfer1"))
        assertTrue(Logistics.canResumeAutoTrade(listOf("disp1"), emptyList(), emptyList(), releasingOrderId = "disp1"))

        assertFalse(Logistics.canResumeAutoTrade(listOf("disp2"), listOf("proc1"), emptyList(), releasingOrderId = "proc1"))
        assertFalse(Logistics.canResumeAutoTrade(emptyList(), listOf("proc1", "proc2"), emptyList(), releasingOrderId = "proc1"))
        assertFalse(Logistics.canResumeAutoTrade(emptyList(), emptyList(), listOf("xfer1"), releasingOrderId = "proc1"))
    }

    @Test
    fun `M02 Logistics blocks dispatch when LotLedger still holds open lots even in EVALUATING phase`() {
        assertTrue(Logistics.hasTradeCargo(AgentPhase.EVALUATING, cargoCost = 0f, hasOpenLots = true))
        assertTrue(Logistics.hasTradeCargo(AgentPhase.IDLE, cargoCost = 0f, hasOpenLots = true))
        assertFalse(Logistics.hasTradeCargo(AgentPhase.EVALUATING, cargoCost = 0f, hasOpenLots = false))
    }

    // --- M04: Whole-credit float wallet rounding remainder -------------------------------------

    @Test
    fun `M04 PlayerTreasury remainder stays exact at 100M, near 2^24, with small refunds and negative balances`() {
        var rawWallet = 100_000_000f
        var rem = 0L
        fun apply(delta: Long, allowOverdraft: Boolean): Boolean = PlayerTreasury.applyWithRemainder(
            signedDelta = delta,
            allowOverdraft = allowOverdraft,
            read = { rawWallet },
            subtract = { rawWallet -= it },
            add = { rawWallet += it },
            getRemainder = { rem },
            setRemainder = { rem = it },
        )
        fun logical() = rawWallet.toLong() + rem

        assertTrue(apply(-10_001L, allowOverdraft = false))
        assertEquals(99_989_999L, logical())
        assertTrue(apply(-10_003L, allowOverdraft = false))
        assertEquals(99_979_996L, logical())
        assertTrue(apply(3L, allowOverdraft = true))
        assertEquals(99_979_999L, logical())
        assertTrue(apply(3L, allowOverdraft = true))
        assertEquals(99_980_002L, logical())
        assertTrue(apply(3L, allowOverdraft = true))
        assertEquals(99_980_005L, logical())

        // Near 2^24 (16,777,216) where ulp = 2f
        rawWallet = 16_777_216f
        rem = 0L
        repeat(5) { assertTrue(apply(-1L, allowOverdraft = false)) }
        assertEquals(16_777_211L, logical())
        repeat(5) { assertTrue(apply(1L, allowOverdraft = true)) }
        assertEquals(16_777_216L, logical())

        // Forced debt allows going negative, blocks optional spending, yet permits refunds.
        rawWallet = 100f
        rem = 0L
        assertTrue(apply(-250L, allowOverdraft = true))
        assertEquals(-150L, logical())
        assertFalse(apply(-10L, allowOverdraft = false))
        assertEquals(-150L, logical())
        assertTrue(apply(50L, allowOverdraft = true))
        assertEquals(-100L, logical())

        // Broken wallet ignoring subtract still fails beyond ULP tolerance.
        rawWallet = 500f
        rem = 0L
        val broken = PlayerTreasury.applyWithRemainder(
            signedDelta = -100L,
            allowOverdraft = false,
            read = { rawWallet },
            subtract = {},
            add = { rawWallet += it },
            getRemainder = { rem },
            setRemainder = { rem = it },
        )
        assertFalse(broken)
        assertEquals(500L, logical())
    }

    // --- M23: Multi-commodity & split-lot legacy account expiration ----------------------------

    @Test
    fun `M23 settleLegacyAccountExpired books every commodity and split lot and keeps failed lots for retry`() {
        val lotBook = LotLedger().apply {
            add(
                listOf(
                    LotBasis("ord1", 1L, "mig1", "ore", 100, 30_000L, fundingKind = FundingKind.LEGACY_ACCOUNT, fleetId = "f1"),
                    LotBasis("ord1", 1L, "mig1", "organics", 100, 20_000L, fundingKind = FundingKind.LEGACY_ACCOUNT, fleetId = "f1"),
                    LotBasis("ord1", 1L, "mig1", "ore", 50, 10_000L, fundingKind = FundingKind.LEGACY_ACCOUNT, fleetId = "f1"),
                ),
            )
        }
        val combatLedger = CombatIncidentLedger()
        val booked = ArrayList<Long>()
        var failOnSecond = true

        var failed = false
        try {
            AutoTradeManager.settleLegacyAccountExpired("f1", "inc1", lotBook, combatLedger) { owed ->
                if (failOnSecond && booked.size == 1) throw RuntimeException("transient booking error")
                booked += owed
            }
        } catch (_: RuntimeException) {
            failed = true
        }
        assertTrue(failed)
        assertEquals(1, booked.size)
        assertEquals(2, lotBook.openFor("f1").size)

        // Retry completes remaining 2 lots without double-charging the first one.
        failOnSecond = false
        AutoTradeManager.settleLegacyAccountExpired("f1", "inc1", lotBook, combatLedger) { owed ->
            booked += owed
        }
        assertEquals(60_000L, booked.sum())
        assertTrue(lotBook.openFor("f1").isEmpty())
    }

    // --- m01: Nested transaction inside XP-isolated plugin call preserves inner XP -------------

    @Test
    fun `m01 nested transaction prevents outer XP isolation from overwriting inner legitimate XP`() {
        TradeBooks.resetWarnings()
        var xp = 100L
        var qty = 10f
        var total = 500f
        val pool = object : TradeBooks.XpPoolAccess {
            val tok = Any()
            override fun token() = tok
            override fun readAccruedXp() = xp
            override fun writeAccruedXp(value: Long) { xp = value }
            override fun readCommodity(id: String) = qty to total
            override fun writeCommodity(id: String, quantity: Float, totalPrice: Float) {
                qty = quantity
                total = totalPrice
            }
        }
        val skips = ArrayList<String>()

        TradeBooks.reportWith(
            hasTracker = false,
            transponderOn = true,
            computeMissing = { 0f },
            reportPlugin = {
                // Outer auto-trade adds 25 XP, then triggers nested legitimate player trade adding 50 XP.
                xp += 25L
                TradeBooks.reportWith(
                    hasTracker = false,
                    transponderOn = true,
                    computeMissing = { 0f },
                    reportPlugin = {
                        xp += 50L
                        qty = 15f
                        total = 800f
                    },
                    reportSector = {},
                    updateShelf = {},
                    applyMissing = {},
                    onPluginError = { error("unexpected") },
                    onSectorError = { error("unexpected") },
                    isolateXp = false,
                )
            },
            reportSector = {},
            updateShelf = {},
            applyMissing = {},
            onPluginError = { error("unexpected") },
            onSectorError = { error("unexpected") },
            isolateXp = true,
            resourceCommodityIds = listOf("ore"),
            xpPool = pool,
            onIsolationSkipped = { skips += it },
        )

        assertEquals(175L, xp)
        assertEquals(15f, qty, 1e-4f)
        assertEquals(800f, total, 1e-4f)
        assertEquals(listOf("nested_transaction_detected"), skips)
    }

    // --- Q02: Shadow month marker never feeds carry-over loss into first charging month --------

    @Test
    fun `Q02 TradeReport ignores closingLoss carried on a shadow-only previous month marker`() {
        val currentLine = TradeReportLine("f1").apply {
            addPrepaidSale(revenue = 140_000f, cost = 100_000f, profit = 40_000f, absorbedLoss = 0f, blackMarket = 0f)
        }
        val dirtyShadowPrev = NetworkOperatingFeeLine(
            periodId = "206-1",
            openingLoss = 0L,
            profitBase = -50_000L,
            taxableProfit = 0L,
            feeApplied = 0L,
            closingLoss = 50_000L,
            shadowOnly = true,
        )
        val calc = TradeReport.computeOperatingFeeState(
            currentLines = listOf(currentLine),
            previousLine = dirtyShadowPrev,
            currentPeriodId = "206-2",
            startPeriodId = "206-2",
            threshold = 10_000.0,
            exponent = 2.0,
            extendedMode = true,
        )!!
        assertEquals(0L, calc.openingLoss)
        assertEquals(40_000L, calc.taxableProfit)
        assertEquals(20_000L, calc.fee)
    }

    private inline fun <reified T> stub(crossinline answer: (String, Array<out Any?>?) -> Any?): T =
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(T::class.java)) { _, method, args -> answer(method.name, args) } as T
}
