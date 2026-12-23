package theinvisiblehand.game

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import theinvisiblehand.autotrade.AutoTradeManager
import theinvisiblehand.autotrade.NetworkOperatingFeeLine
import theinvisiblehand.autotrade.TradeReport
import theinvisiblehand.autotrade.TradeReportLine

class W3FixesTest {

    @Test
    fun `GameMode resolveCorruptionParam disables fee in normal mode or on invalid values`() {
        assertEquals(0f, GameMode.resolveCorruptionParam(false, 200_000f))
        assertEquals(0f, GameMode.resolveCorruptionParam(true, 0f))
        assertEquals(0f, GameMode.resolveCorruptionParam(true, -2f))
        assertEquals(0f, GameMode.resolveCorruptionParam(true, Float.NaN))
        assertEquals(0f, GameMode.resolveCorruptionParam(true, Float.POSITIVE_INFINITY))
        assertEquals(200_000f, GameMode.resolveCorruptionParam(true, 200_000f))
        assertEquals(2f, GameMode.resolveCorruptionParam(true, 2f))
    }

    @Test
    fun `multiple fleets share single threshold and legacy or offload lines are excluded`() {
        val fleetA = TradeReportLine("fA").apply {
            addPrepaidSale(revenue = 600_000f, cost = 200_000f, profit = 400_000f, absorbedLoss = 0f, blackMarket = 0f)
            // Legacy/offload activity must NOT enter the Extended operating fee base.
            addLegacyAccountSale(revenue = 500_000f, cost = 0f, blackMarket = 0f)
            addOffload(revenue = 300_000f, blackMarket = 0f)
        }
        val fleetB = TradeReportLine("fB").apply {
            addPrepaidSale(revenue = 500_000f, cost = 100_000f, profit = 400_000f, absorbedLoss = 0f, blackMarket = 0f)
        }

        // Combined self-run profit is 800k across both fleets -> single 200k threshold -> 400k fee.
        val calc = TradeReport.computeOperatingFeeState(
            currentLines = listOf(fleetA, fleetB),
            previousLine = null,
            currentPeriodId = "206-5",
            startPeriodId = "206-5",
            threshold = 200_000.0,
            exponent = 2.0,
            extendedMode = true,
        )
        assertNotNull(calc)
        assertEquals(800_000L, calc!!.profitBase)
        assertEquals(400_000L, calc.fee)

        // Normal mode never applies the Extended standalone operating fee.
        val normalCalc = TradeReport.computeOperatingFeeState(
            currentLines = listOf(fleetA, fleetB),
            previousLine = null,
            currentPeriodId = "206-5",
            startPeriodId = "206-5",
            threshold = 200_000.0,
            exponent = 2.0,
            extendedMode = false,
        )
        assertNull(normalCalc)
    }

    @Test
    fun `directFees and confirmed losses overwrite fee down to zero and shadow month charges nothing`() {
        val line = TradeReportLine("f1").apply {
            addPrepaidSale(revenue = 1_000_000f, cost = 200_000f, profit = 800_000f, absorbedLoss = 0f, blackMarket = 0f)
            addDirectFee(100_000f)
        }
        assertEquals(100_000f, line.directFees, 1e-4f)
        assertEquals(100_000f, line.feesPaid, 1e-4f)

        // Profit 800k - 100k directFees = 700k -> fee > 0
        val beforeLoss = TradeReport.computeOperatingFeeState(
            currentLines = listOf(line),
            previousLine = null,
            currentPeriodId = "206-6",
            startPeriodId = "206-5",
            threshold = 200_000.0,
            exponent = 2.0,
            extendedMode = true,
        )!!
        assertEquals(700_000L, beforeLoss.profitBase)
        assertTrue(beforeLoss.fee > 0L)

        // Later confirmed cargo loss of 600k brings P to 100k <= 200k -> fee overwrites back to 0
        line.addCargoLoss(600_000f)
        val afterLoss = TradeReport.computeOperatingFeeState(
            currentLines = listOf(line),
            previousLine = null,
            currentPeriodId = "206-6",
            startPeriodId = "206-5",
            threshold = 200_000.0,
            exponent = 2.0,
            extendedMode = true,
        )!!
        assertEquals(100_000L, afterLoss.profitBase)
        assertEquals(0L, afterLoss.fee)

        // Legacy save migration month stays shadow-only (upkeep = 0)
        val shadow = TradeReport.computeOperatingFeeState(
            currentLines = listOf(TradeReportLine("f1").apply { addPrepaidSale(1_000_000f, 200_000f, 800_000f, 0f, 0f) }),
            previousLine = NetworkOperatingFeeLine("206-4", closingLoss = 50_000L),
            currentPeriodId = "206-5",
            startPeriodId = "206-6",
            threshold = 200_000.0,
            exponent = 2.0,
            extendedMode = true,
        )!!
        assertTrue(shadow.shadowOnly)
        assertEquals(50_000L, shadow.openingLoss)
        assertEquals(0L, shadow.fee)
    }

    @Test
    fun `operatingFeeStartPeriod anchors existing saves to next full month and never defers on reload`() {
        assertEquals("206-5", AutoTradeManager.resolveOperatingFeeStartPeriod(null, "206-5", newGame = true))
        assertEquals("206-6", AutoTradeManager.resolveOperatingFeeStartPeriod(null, "206-5", newGame = false))
        assertEquals("207-1", AutoTradeManager.resolveOperatingFeeStartPeriod(null, "206-12", newGame = false))
        // Repeated loads keep existing anchor unchanged.
        assertEquals("206-6", AutoTradeManager.resolveOperatingFeeStartPeriod("206-6", "206-7", newGame = false))
        assertFalse(AutoTradeManager.resolveOperatingFeeStartPeriod("206-6", "206-6", newGame = false) == "206-7")
    }
}
