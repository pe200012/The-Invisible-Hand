package theinvisiblehand.game

import com.fs.starfarer.api.campaign.PlayerMarketTransaction
import com.fs.starfarer.api.campaign.SubmarketPlugin
import com.fs.starfarer.api.impl.campaign.submarkets.BaseSubmarketPlugin
import com.fs.starfarer.api.impl.campaign.submarkets.BlackMarketPlugin
import com.fs.starfarer.api.impl.campaign.submarkets.MilitarySubmarketPlugin
import com.fs.starfarer.api.impl.campaign.submarkets.OpenMarketPlugin
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import theinvisiblehand.autotrade.AutoTradeManager
import theinvisiblehand.autotrade.TradeReport
import theinvisiblehand.autotrade.TradeReportLine
import theinvisiblehand.core.autotrade.AgentPhase
import theinvisiblehand.core.autotrade.FundingKind

class W2FixesTest {

    // --- Exact concrete-class allowlist for XP isolation (M4 / M5) -----------------------------

    private class CustomOpenSubclass : OpenMarketPlugin()
    private class CustomBlackSubclass : BlackMarketPlugin()
    private class CustomMilitarySubclass : MilitarySubmarketPlugin()
    private class UnknownSubmarket : BaseSubmarketPlugin() {
        override fun reportPlayerMarketTransaction(transaction: PlayerMarketTransaction?) {}
    }

    @Test
    fun `XP isolation allowlist matches only exact concrete plugin classes and auto origins`() {
        assertTrue(TradeBooks.isWhitelistedXpPlugin(OpenMarketPlugin()))
        assertTrue(TradeBooks.isWhitelistedXpPlugin(BlackMarketPlugin()))
        assertTrue(TradeBooks.isWhitelistedXpPlugin(MilitarySubmarketPlugin()))

        // Arbitrary subclasses must NOT match the allowlist.
        assertFalse(TradeBooks.isWhitelistedXpPlugin(CustomOpenSubclass()))
        assertFalse(TradeBooks.isWhitelistedXpPlugin(CustomBlackSubclass()))
        assertFalse(TradeBooks.isWhitelistedXpPlugin(CustomMilitarySubclass()))
        assertFalse(TradeBooks.isWhitelistedXpPlugin(UnknownSubmarket()))

        // Origin gating
        assertTrue(TradeBooks.shouldIsolateXp(true, TradeOrigin.AUTO_BUY, true, true))
        assertTrue(TradeBooks.shouldIsolateXp(true, TradeOrigin.AUTO_SELL, true, true))
        assertTrue(TradeBooks.shouldIsolateXp(true, TradeOrigin.AUTO_OFFLOAD, true, true))
        assertFalse(TradeBooks.shouldIsolateXp(true, TradeOrigin.PROCUREMENT, true, true))
        assertFalse(TradeBooks.shouldIsolateXp(true, TradeOrigin.DISPATCH, true, true))
        assertFalse(TradeBooks.shouldIsolateXp(true, TradeOrigin.TRANSFER, true, true))
        assertFalse(TradeBooks.shouldIsolateXp(false, TradeOrigin.AUTO_BUY, true, true))
        assertFalse(TradeBooks.shouldIsolateXp(true, TradeOrigin.AUTO_BUY, false, true))
        assertFalse(TradeBooks.shouldIsolateXp(true, TradeOrigin.AUTO_BUY, true, false))
    }

    // --- Zero-reflection XP isolation restores accrued XP and cost pool without touching rep ---

    private class FakeXpPool(
        var poolToken: Any = Any(),
        var accruedXp: Long = 100L,
        val bought: MutableMap<String, Pair<Float, Float>> = mutableMapOf("food" to (50f to 500f)),
    ) : TradeBooks.XpPoolAccess {
        override fun token(): Any = poolToken
        override fun readAccruedXp(): Long = accruedXp
        override fun writeAccruedXp(value: Long) { accruedXp = value }
        override fun readCommodity(id: String): Pair<Float, Float> = bought[id] ?: (0f to 0f)
        override fun writeCommodity(id: String, quantity: Float, totalPrice: Float) {
            bought[id] = quantity to totalPrice
        }
    }

    @Test
    fun `reportWith restores XP and manual commodity cost pool before sector listeners and keeps reputation`() {
        val pool = FakeXpPool(accruedXp = 250L, bought = mutableMapOf("food" to (100f to 1_000f)))
        var xpSeenBySector = -1L
        var missingRepApplied = 0f

        val result = TradeBooks.reportWith(
            hasTracker = true,
            transponderOn = false,
            computeMissing = { 4_200f },
            reportPlugin = {
                // Auto-trade sale earns XP and consumes manual cost pool inside plugin.
                pool.accruedXp += 750L
                pool.bought["food"] = 0f to 0f
                pool.bought["metals"] = 200f to 4_000f
            },
            reportSector = { xpSeenBySector = pool.accruedXp },
            updateShelf = {},
            applyMissing = { missingRepApplied = it },
            onPluginError = { error("unexpected") },
            onSectorError = { error("unexpected") },
            isolateXp = true,
            resourceCommodityIds = listOf("food", "metals"),
            xpPool = pool,
        )

        assertEquals(TradeBooks.ReportResult.REPORTED, result)
        assertEquals(250L, xpSeenBySector) // restored BEFORE sector listener ran
        assertEquals(250L, pool.accruedXp)
        assertEquals(100f to 1_000f, pool.bought["food"]) // manual cost pool preserved
        assertEquals(0f to 0f, pool.bought["metals"]) // auto buy did not pollute cost pool
        assertEquals(4_200f, missingRepApplied, 1e-4f) // full reputation preserved
    }

    @Test
    fun `reportWith restores XP even when plugin throws and skips overwrite if tracker replaced`() {
        val pool = FakeXpPool(accruedXp = 120L, bought = mutableMapOf("food" to (40f to 400f)))
        val failed = TradeBooks.reportWith(
            hasTracker = true,
            transponderOn = true,
            computeMissing = { 0f },
            reportPlugin = {
                pool.accruedXp = 999L
                pool.bought["food"] = 0f to 0f
                throw RuntimeException("boom")
            },
            reportSector = { error("must not run") },
            updateShelf = {},
            applyMissing = {},
            onPluginError = {},
            onSectorError = {},
            isolateXp = true,
            resourceCommodityIds = listOf("food"),
            xpPool = pool,
        )
        assertEquals(TradeBooks.ReportResult.PLUGIN_FAILED, failed)
        assertEquals(120L, pool.accruedXp)
        assertEquals(40f to 400f, pool.bought["food"])

        // Tracker replaced mid-call -> skip overwrite and emit warning reason
        var skipReason: String? = null
        val pool2 = FakeXpPool(accruedXp = 50L)
        TradeBooks.reportWith(
            hasTracker = false,
            transponderOn = true,
            computeMissing = { 0f },
            reportPlugin = {
                pool2.poolToken = Any()
                pool2.accruedXp = 777L
            },
            reportSector = {},
            updateShelf = {},
            applyMissing = {},
            onPluginError = {},
            onSectorError = {},
            isolateXp = true,
            resourceCommodityIds = listOf("food"),
            xpPool = pool2,
            onIsolationSkipped = { skipReason = it },
        )
        assertEquals("tracker_replaced_during_plugin", skipReason)
        assertEquals(777L, pool2.accruedXp) // left untouched rather than clobbering new tracker
    }

    // --- TradeReport node key separation prevents overwriting rebuilt entity generations (C6) --

    @Test
    fun `TradeReport nodeKey separates rebuilt fleet generations under same group`() {
        val gen1 = TradeReport.nodeKey("grp_1", "fleet_old", "grp_1|fleet_old|1")
        val gen2 = TradeReport.nodeKey("grp_1", "fleet_new", "grp_1|fleet_new|2")
        val gen1Epoch2 = TradeReport.nodeKey("grp_1", "fleet_old", "grp_1|fleet_old|3")
        assertNotEquals(gen1, gen2)
        assertNotEquals(gen1, gen1Epoch2)
        assertTrue(gen1.contains("grp_1") && gen2.contains("grp_1"))
    }

    @Test
    fun `TradeReportLine tracks prepaid profit, absorbed loss, cargo loss, fees and legacy net separately`() {
        val line = TradeReportLine("f1", groupId = "g1", carrierEpoch = "g1|f1|1")
        line.addPrepaidSale(revenue = 120f, cost = 100f, profit = 20f, absorbedLoss = 0f, blackMarket = 0f)
        line.addPrepaidSale(revenue = 70f, cost = 100f, profit = 0f, absorbedLoss = 30f, blackMarket = 70f)
        line.addCargoLoss(40f)
        line.addFeePaid(15f)
        line.addLegacyAccountSale(revenue = 60f, cost = 100f, blackMarket = 0f)
        line.addLegacyAccountLoss(25f)

        assertEquals(20f, line.prepaidProfit, 1e-4f)
        assertEquals(30f, line.absorbedLoss, 1e-4f)
        assertEquals(40f, line.cargoLoss, 1e-4f)
        assertEquals(15f, line.feesPaid, 1e-4f)
        assertEquals(-65f, line.legacyAccountNet, 1e-4f)
        assertEquals(70f, line.blackMarketSales, 1e-4f)
    }

    // --- Three-state legacy cargo migration classification (C6) -------------------------------

    @Test
    fun `classifyLegacyCargo maps in-transit cargo to LEGACY_ACCOUNT or LEGACY_CASH and skips empty states`() {
        assertEquals(
            FundingKind.LEGACY_ACCOUNT,
            AutoTradeManager.classifyLegacyCargo(AgentPhase.TO_DEST, hasLeg = true, cargoCost = 5_000f, lotsEmpty = false, costOnAccount = true),
        )
        assertEquals(
            FundingKind.LEGACY_CASH,
            AutoTradeManager.classifyLegacyCargo(AgentPhase.TO_DEST, hasLeg = true, cargoCost = 5_000f, lotsEmpty = false, costOnAccount = false),
        )
        assertNull(AutoTradeManager.classifyLegacyCargo(AgentPhase.TO_SOURCE, hasLeg = true, cargoCost = 5_000f, lotsEmpty = false, costOnAccount = false))
        assertNull(AutoTradeManager.classifyLegacyCargo(AgentPhase.TO_SOURCE, hasLeg = true, cargoCost = 0f, lotsEmpty = false, costOnAccount = true))
        assertNull(AutoTradeManager.classifyLegacyCargo(AgentPhase.EVALUATING, hasLeg = false, cargoCost = 0f, lotsEmpty = true, costOnAccount = false))
        assertNull(AutoTradeManager.classifyLegacyCargo(AgentPhase.TO_DEST, hasLeg = true, cargoCost = 0f, lotsEmpty = false, costOnAccount = true))
        assertNull(AutoTradeManager.classifyLegacyCargo(AgentPhase.TO_DEST, hasLeg = true, cargoCost = 5_000f, lotsEmpty = true, costOnAccount = true))
    }
}
