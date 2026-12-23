package theinvisiblehand.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import theinvisiblehand.core.dispatch.CargoKind
import theinvisiblehand.core.procurement.CatalogTab
import theinvisiblehand.core.procurement.ChannelSnapshot
import theinvisiblehand.core.procurement.Delivery
import theinvisiblehand.core.procurement.IntelSource
import theinvisiblehand.core.procurement.PortIntelStore
import theinvisiblehand.core.procurement.ProcurementWish
import theinvisiblehand.core.procurement.RareQuote
import theinvisiblehand.core.procurement.WishQueryBudget
import theinvisiblehand.core.procurement.WishState
import theinvisiblehand.core.procurement.WishlistRules
import theinvisiblehand.core.settings.SettingDefs
import theinvisiblehand.core.settings.TIHSettings

class W6CoreTest {

    private fun weaponQuote(
        itemId: String = "tachyonlance",
        price: Float = 25_000f,
        qty: Int = 2,
        blackMarket: Boolean = false,
        marketName: String = "Culann",
    ) = RareQuote(
        lineId = "g:WEAPON:$itemId:",
        kind = CargoKind.WEAPON,
        itemId = itemId,
        data = null,
        name = "Tachyon Lance",
        searchText = "tachyon lance energy large",
        quantity = qty,
        unitPrice = price,
        dMods = 0,
        fuelPerLy = 0f,
        blackMarket = blackMarket,
        marketName = marketName,
        tabName = CatalogTab.WEAPONS.name,
    )

    private fun shipQuote(
        memberId: String,
        baseHull: String = "onslaught",
        price: Float = 400_000f,
        dMods: Int = 1,
        blackMarket: Boolean = false,
        marketName: String = "Chicomoztoc",
    ) = RareQuote(
        lineId = "s:$memberId",
        kind = null,
        itemId = memberId,
        data = baseHull,
        name = "Onslaught",
        searchText = "onslaught capital",
        quantity = 1,
        unitPrice = price,
        dMods = dMods,
        fuelPerLy = 12f,
        blackMarket = blackMarket,
        marketName = marketName,
        tabName = CatalogTab.SHIPS.name,
    )

    private fun day(n: Double): Long = (n * ChannelSnapshot.MS_PER_DAY).toLong()

    // --- Settings ------------------------------------------------------------------------------

    @Test
    fun `W6 procurement settings expose expected defaults and ranges`() {
        assertEquals(7.0, SettingDefs.PROCUREMENT_INTEL_FRESH_DAYS.default)
        assertEquals(3.0, SettingDefs.PROCUREMENT_WISH_INTERVAL_DAYS.default)
        assertEquals(30.0, SettingDefs.PROCUREMENT_WISH_EXPIRY_DAYS.default)

        val settings = TIHSettings.DEFAULTS.procurement
        assertEquals(7f, settings.intelFreshDays, 1e-4f)
        assertEquals(3f, settings.wishIntervalDays, 1e-4f)
        assertEquals(30f, settings.wishExpiryDays, 1e-4f)
    }

    // --- Block A: PortIntelStore & ChannelSnapshot ---------------------------------------------

    @Test
    fun `snapshot freshness distinguishes fresh observations from stale leads`() {
        val snap = ChannelSnapshot(
            marketId = "culann",
            submarketId = "open_market",
            seenAt = day(10.0),
            source = IntelSource.PLAYER_VISIT,
            factionId = "tritachyon",
            requiresCommission = false,
            blackMarket = false,
            quotes = listOf(weaponQuote()),
        )

        assertTrue(snap.isFresh(now = day(10.0), freshDays = 7f))
        assertTrue(snap.isFresh(now = day(17.0), freshDays = 7f))
        assertFalse(snap.isFresh(now = day(17.1), freshDays = 7f))
        assertEquals(7.5f, snap.daysSince(day(17.5)), 1e-4f)
    }

    @Test
    fun `open market dock snapshot does not unlock military or black market channels`() {
        val store = PortIntelStore()
        store.record(
            ChannelSnapshot(
                marketId = "culann",
                submarketId = "open_market",
                seenAt = day(1.0),
                source = IntelSource.FLEET_DOCK,
                factionId = "tritachyon",
                requiresCommission = false,
                blackMarket = false,
                quotes = listOf(weaponQuote()),
            ),
        )

        assertTrue(store.hasSnapshot("culann", "open_market"))
        assertFalse(store.hasSnapshot("culann", "generic_military"))
        assertFalse(store.hasSnapshot("culann", "black_market"))
        assertNull(store.get("culann", "generic_military"))
        assertNull(store.get("culann", "black_market"))
    }

    @Test
    fun `faction flip, lost commission, hostility, and disabled submarket invalidate snapshots immediately`() {
        val store = PortIntelStore()
        val snap = ChannelSnapshot(
            marketId = "chicomoztoc",
            submarketId = "generic_military",
            seenAt = day(1.0),
            source = IntelSource.PLAYER_VISIT,
            factionId = "hegemony",
            requiresCommission = true,
            blackMarket = false,
            quotes = listOf(shipQuote("mem_1")),
        )

        // Matching access keeps snapshot
        store.record(snap)
        assertNotNull(store.validSnapshot("chicomoztoc", "generic_military", "hegemony", "hegemony", hostile = false, enabled = true))

        // Faction ownership change immediately deletes snapshot
        assertNull(store.validSnapshot("chicomoztoc", "generic_military", "tritachyon", "hegemony", hostile = false, enabled = true))
        assertFalse(store.hasSnapshot("chicomoztoc", "generic_military"))

        // Lost commission immediately deletes snapshot
        store.record(snap)
        assertNull(store.validSnapshot("chicomoztoc", "generic_military", "hegemony", null, hostile = false, enabled = true))
        assertFalse(store.hasSnapshot("chicomoztoc", "generic_military"))

        // Hostile immediately deletes snapshot
        store.record(snap)
        assertNull(store.validSnapshot("chicomoztoc", "generic_military", "hegemony", "hegemony", hostile = true, enabled = true))
        assertFalse(store.hasSnapshot("chicomoztoc", "generic_military"))

        // Disabled submarket immediately deletes snapshot
        store.record(snap)
        assertNull(store.validSnapshot("chicomoztoc", "generic_military", "hegemony", "hegemony", hostile = false, enabled = false))
        assertFalse(store.hasSnapshot("chicomoztoc", "generic_military"))
    }

    // --- Block B: Global rotating WishQueryBudget & ProcurementWish ----------------------------

    @Test
    fun `global WishQueryBudget selects 5 channels per 3 days in rotating order without multiplying`() {
        val budget = WishQueryBudget()
        val channels = (1..12).map { "m$it|open" }

        // First poll at t=0 selects channels 1..5
        val b1 = budget.selectNextBatch(channels, now = day(0.0), intervalDays = 3f, batchSize = 5)
        assertEquals(listOf("m1|open", "m2|open", "m3|open", "m4|open", "m5|open"), b1)
        assertEquals(5, budget.cursorIndex)

        // Calling again before 3 days (e.g., extra wishes, black-market toggle, another fleet) yields empty
        assertTrue(budget.selectNextBatch(channels, now = day(0.1), intervalDays = 3f, batchSize = 5).isEmpty())
        assertTrue(budget.selectNextBatch(channels, now = day(2.9), intervalDays = 3f, batchSize = 5).isEmpty())
        assertEquals(5, budget.cursorIndex)

        // Second poll at t=3 selects channels 6..10
        val b2 = budget.selectNextBatch(channels, now = day(3.0), intervalDays = 3f, batchSize = 5)
        assertEquals(listOf("m6|open", "m7|open", "m8|open", "m9|open", "m10|open"), b2)
        assertEquals(10, budget.cursorIndex)

        // Third poll wraps around cleanly: 11, 12, 1, 2, 3
        val b3 = budget.selectNextBatch(channels, now = day(6.0), intervalDays = 3f, batchSize = 5)
        assertEquals(listOf("m11|open", "m12|open", "m1|open", "m2|open", "m3|open"), b3)
        assertEquals(3, budget.cursorIndex)
    }

    @Test
    fun `wish matches respect category, d-mods, black-market consent, all-in price cap, and member locks`() {
        val shipWish = ProcurementWish(
            id = "w1",
            fleetId = "f1",
            kind = null,
            specIdOrBaseHull = "onslaught",
            data = null,
            displayName = "Onslaught",
            maxDMods = 1,
            quantity = 1,
            maxAllInPrice = 420_000f,
            allowBlackMarkets = false,
            delivery = Delivery.PLAYER,
            storageMarketId = null,
            createdAt = day(0.0),
            expiresAt = day(30.0),
        )
        val tooManyDMods = shipQuote("m_dmod", dMods = 2, price = 300_000f)
        val blackOnly = shipQuote("m_black", dMods = 0, price = 350_000f, blackMarket = true)
        val tooDear = shipQuote("m_dear", dMods = 0, price = 500_000f)
        val legalMatch = shipQuote("m_ok", dMods = 1, price = 400_000f)

        assertFalse(shipWish.matchesQuote(tooManyDMods))
        assertFalse(shipWish.matchesQuote(blackOnly))
        assertFalse(shipWish.matchesQuote(tooDear))
        assertTrue(shipWish.matchesQuote(legalMatch))

        val locked = mutableSetOf("m_ok")
        // Already locked memberId must be excluded so two wishes/orders never double-lock one ship
        assertNull(WishlistRules.pickBestMatch(shipWish, listOf(legalMatch), locked))
        val secondMatch = shipQuote("m_ok2", dMods = 0, price = 410_000f)
        assertEquals("m_ok2", WishlistRules.pickBestMatch(shipWish, listOf(legalMatch, secondMatch), locked)?.itemId)
        assertTrue(WishlistRules.claimMemberId("m_ok2", locked))
        assertFalse(WishlistRules.claimMemberId("m_ok2", locked))
    }

    @Test
    fun `finite wish closes COMPLETED once satisfied and cancel never voids in-flight orders`() {
        val wish = ProcurementWish(
            id = "w2",
            fleetId = "f1",
            kind = CargoKind.WEAPON,
            specIdOrBaseHull = "tachyonlance",
            data = null,
            displayName = "Tachyon Lance",
            maxDMods = -1,
            quantity = 2,
            maxAllInPrice = 30_000f,
            allowBlackMarkets = false,
            delivery = Delivery.STORAGE,
            storageMarketId = "culann",
            createdAt = day(0.0),
            expiresAt = day(30.0),
        )

        // Commit 1 -> still ACTIVE with 1 remaining
        assertEquals(1, wish.commit(1, "ord_1"))
        assertEquals(WishState.ACTIVE, wish.state)
        assertEquals(1, wish.remaining)

        // Commit 1 more -> immediately COMPLETED (cannot loop into unbounded auto-arbitrage)
        assertEquals(1, wish.commit(5, "ord_2"))
        assertEquals(WishState.COMPLETED, wish.state)
        assertEquals(0, wish.remaining)
        assertEquals(0, wish.commit(1, "ord_3"))

        // If ord_2 ended short (bought 0 of 1 reserved), only unbought unit is released
        wish.settleSubOrder("ord_2", bought = 0, reserved = 1, now = day(5.0))
        assertEquals(WishState.ACTIVE, wish.state)
        assertEquals(1, wish.boughtOrCommitted)
        assertEquals(1, wish.remaining)

        // Cancelling the remaining wish marks CANCELLED while leaving already-bought count untouched
        assertTrue(wish.cancel())
        assertEquals(WishState.CANCELLED, wish.state)
        assertEquals(1, wish.boughtOrCommitted)
        assertFalse(wish.cancel())
    }

    @Test
    fun `expired wish transitions to EXPIRED and cannot spawn orders`() {
        val wish = ProcurementWish(
            id = "w3",
            fleetId = "f1",
            kind = CargoKind.WEAPON,
            specIdOrBaseHull = "plasma",
            data = null,
            displayName = "Plasma Cannon",
            maxDMods = -1,
            quantity = 1,
            maxAllInPrice = 20_000f,
            allowBlackMarkets = false,
            delivery = Delivery.PLAYER,
            storageMarketId = null,
            createdAt = day(0.0),
            expiresAt = day(30.0),
        )
        assertFalse(wish.markExpiredIfDue(day(29.9)))
        assertTrue(WishlistRules.canSpawnOrder(wish, day(29.9), fleetFree = true))
        assertFalse(WishlistRules.canSpawnOrder(wish, day(30.0), fleetFree = true))
        assertTrue(wish.markExpiredIfDue(day(30.0)))
        assertEquals(WishState.EXPIRED, wish.state)
    }
}
