package theinvisiblehand.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import theinvisiblehand.core.dispatch.CargoKind
import theinvisiblehand.core.procurement.Delivery
import theinvisiblehand.core.procurement.NearMissReason
import theinvisiblehand.core.procurement.OrderLine
import theinvisiblehand.core.procurement.ProcurementWish
import theinvisiblehand.core.procurement.RareQuote
import theinvisiblehand.core.settings.ModeRule
import theinvisiblehand.core.settings.SettingDefs
import theinvisiblehand.core.settings.SettingsSnapshot
import theinvisiblehand.core.settings.SettingsSource
import theinvisiblehand.core.settings.TIHSettings

class IceFireFeedbackCoreTest {

    @Test
    fun `ChoiceSetting and ModeRule support auto, on, off, booleans, and fallback to auto`() {
        assertFalse(ModeRule.AUTO.isEnabled(extendedMode = false))
        assertTrue(ModeRule.AUTO.isEnabled(extendedMode = true))
        assertTrue(ModeRule.ON.isEnabled(extendedMode = false))
        assertTrue(ModeRule.ON.isEnabled(extendedMode = true))
        assertFalse(ModeRule.OFF.isEnabled(extendedMode = false))
        assertFalse(ModeRule.OFF.isEnabled(extendedMode = true))

        val map = mapOf<String, Any?>(
            "procurement.rareIntelGating" to "ON",
            "balance.unshieldedFleets" to true,
            "balance.networkOperatingFee" to "bogus",
        )
        val snap = SettingsSnapshot.resolve(SettingsSource { map[it] })
        assertEquals("on", snap[SettingDefs.PROCUREMENT_RARE_INTEL_GATING])
        assertEquals("on", snap[SettingDefs.BALANCE_UNSHIELDED_FLEETS])
        assertEquals("auto", snap[SettingDefs.BALANCE_NETWORK_OPERATING_FEE])

        val settings = TIHSettings.from(snap)
        assertEquals(ModeRule.ON, settings.procurement.rareIntelGating)
        assertEquals(ModeRule.ON, settings.balance.unshieldedFleets)
        assertEquals(ModeRule.AUTO, settings.balance.networkOperatingFee)
    }

    @Test
    fun `ProcurementWish enforces minDMods and maxDMods and classifies near misses accurately`() {
        val wish = ProcurementWish(
            id = "w1",
            fleetId = "f1",
            kind = null,
            specIdOrBaseHull = "odyssey",
            data = null,
            displayName = "Odyssey",
            maxDMods = 4,
            quantity = 1,
            maxAllInPrice = 500_000f,
            allowBlackMarkets = false,
            delivery = Delivery.STORAGE,
            storageMarketId = "jangala",
            createdAt = -10_000L,
            expiresAt = 100_000L,
            minDMods = 2,
        )
        fun shipQuote(dMods: Int, price: Float = 400_000f, bm: Boolean = false, hull: String = "odyssey") = RareQuote(
            lineId = "ship:m1",
            kind = null,
            itemId = "m1",
            data = hull,
            name = "Odyssey",
            searchText = "odyssey",
            quantity = 1,
            unitPrice = price,
            dMods = dMods,
            fuelPerLy = 10f,
            blackMarket = bm,
            marketName = "Eochu Bres",
            tabName = "SHIPS",
            cargoSpace = 0f,
            fuelSpace = 0f,
            personnelSpace = 0f,
        )

        // Exact match: 2..4 d-mods, legal, <= 500k.
        assertTrue(wish.matchesQuote(shipQuote(dMods = 2)))
        assertTrue(wish.matchesQuote(shipQuote(dMods = 4)))
        assertNull(wish.classifyNearMiss(shipQuote(dMods = 3)))

        // Unrelated hull is neither match nor near miss.
        assertFalse(wish.matchesQuote(shipQuote(dMods = 3, hull = "paragon")))
        assertNull(wish.classifyNearMiss(shipQuote(dMods = 3, hull = "paragon")))

        // Black market rejection.
        assertFalse(wish.matchesQuote(shipQuote(dMods = 3, bm = true)))
        assertEquals(NearMissReason.BLACK_MARKET to 0, wish.classifyNearMiss(shipQuote(dMods = 3, bm = true)))

        // Too many d-mods.
        assertFalse(wish.matchesQuote(shipQuote(dMods = 5)))
        assertEquals(NearMissReason.TOO_MANY_DMODS to 5, wish.classifyNearMiss(shipQuote(dMods = 5)))

        // Too few d-mods.
        assertFalse(wish.matchesQuote(shipQuote(dMods = 1)))
        assertEquals(NearMissReason.TOO_FEW_DMODS to 1, wish.classifyNearMiss(shipQuote(dMods = 1)))

        // Over price cap.
        assertFalse(wish.matchesQuote(shipQuote(dMods = 3, price = 620_000f)))
        assertEquals(NearMissReason.OVER_PRICE_CAP to 620_000, wish.classifyNearMiss(shipQuote(dMods = 3, price = 620_000f)))

        // Deduplication and cap at 5 entries.
        wish.recordNearMiss("eochu", "Eochu Bres", NearMissReason.BLACK_MARKET, 0, -5_000L)
        wish.recordNearMiss("eochu", "Eochu Bres", NearMissReason.BLACK_MARKET, 0, -4_000L)
        assertEquals(1, wish.nearMisses.size)
        assertEquals(-4_000L, wish.nearMisses.first().seenAt)
        for (i in 1..6) {
            wish.recordNearMiss("m$i", "Market $i", NearMissReason.TOO_MANY_DMODS, 5, -3_000L + i)
        }
        assertEquals(5, wish.nearMisses.size)
        assertEquals("Market 6", wish.nearMisses.first().marketName)
    }

    @Test
    fun `OrderLine allowsShipDMods enforces both minDMods and maxDMods bounds`() {
        val line = OrderLine("ship:1", null, "1", "odyssey", "Odyssey", 1, 400_000f, "jangala", 10f).apply {
            minDMods = 1
            hasMaxDModsLimit = true
            maxDMods = 3
        }
        assertFalse(line.allowsShipDMods(0))
        assertTrue(line.allowsShipDMods(1))
        assertTrue(line.allowsShipDMods(3))
        assertFalse(line.allowsShipDMods(4))

        val goodsWish = ProcurementWish(
            id = "w2",
            fleetId = "f1",
            kind = CargoKind.WEAPON,
            specIdOrBaseHull = "lightmg",
            data = null,
            displayName = "Light Machine Gun",
            maxDMods = -1,
            quantity = 4,
            maxAllInPrice = 1_000f,
            allowBlackMarkets = false,
            delivery = Delivery.STORAGE,
            storageMarketId = "jangala",
            createdAt = 0L,
            expiresAt = 100_000L,
        )
        val overPriceWeapon = RareQuote(
            lineId = "w:lightmg",
            kind = CargoKind.WEAPON,
            itemId = "lightmg",
            data = null,
            name = "Light Machine Gun",
            searchText = "light machine gun",
            quantity = 3,
            unitPrice = 1_500f,
            dMods = 0,
            fuelPerLy = 0f,
            blackMarket = false,
            marketName = "Jangala",
            tabName = "WEAPONS",
            cargoSpace = 2f,
            fuelSpace = 0f,
            personnelSpace = 0f,
        )
        assertEquals(NearMissReason.OVER_PRICE_CAP to 1_500, goodsWish.classifyNearMiss(overPriceWeapon))
    }
}
