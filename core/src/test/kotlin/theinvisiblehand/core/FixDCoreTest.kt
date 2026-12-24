package theinvisiblehand.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import theinvisiblehand.core.dispatch.CargoKind
import theinvisiblehand.core.procurement.Catalog
import theinvisiblehand.core.procurement.CatalogTab
import theinvisiblehand.core.procurement.ChannelSnapshot
import theinvisiblehand.core.procurement.Delivery
import theinvisiblehand.core.procurement.IntelSource
import theinvisiblehand.core.procurement.Offer
import theinvisiblehand.core.procurement.OrderLine
import theinvisiblehand.core.procurement.OrderStage
import theinvisiblehand.core.procurement.PlannedPurchase
import theinvisiblehand.core.procurement.PortIntelStore
import theinvisiblehand.core.procurement.ProcurementOrder
import theinvisiblehand.core.procurement.ProcurementWish
import theinvisiblehand.core.procurement.RareQuote
import theinvisiblehand.core.procurement.Shortfall
import theinvisiblehand.core.procurement.Stop
import theinvisiblehand.core.procurement.WishState
import theinvisiblehand.core.procurement.WishlistRules
import theinvisiblehand.core.trade.BudgetSnapshot

class FixDCoreTest {

    private fun day(n: Double): Long = (n * ChannelSnapshot.MS_PER_DAY).toLong()

    private fun weaponWish(quantity: Int = 10, maxPrice: Float = 110f) = ProcurementWish(
        id = "wish_10",
        fleetId = "f1",
        kind = CargoKind.WEAPON,
        specIdOrBaseHull = "tachyonlance",
        data = null,
        displayName = "Tachyon Lance",
        maxDMods = -1,
        quantity = quantity,
        maxAllInPrice = maxPrice,
        allowBlackMarkets = false,
        delivery = Delivery.STORAGE,
        storageMarketId = "culann",
        createdAt = day(0.0),
        expiresAt = day(30.0),
    )

    // --- C03: partial wish fulfillment & idempotent settlement ---------------------------------

    @Test
    fun `C03 10-unit wish fulfilled in 4 + 4 + 2 batches never regresses or overbuys`() {
        val wish = weaponWish(quantity = 10)

        // Batch 1: reserve 4, buy 4, settle -> progress stays 4, remaining 6
        assertEquals(4, wish.commit(4, "ord_1"))
        assertEquals(4, wish.committedInFlight)
        assertEquals(0, wish.boughtTotal)
        assertEquals(6, wish.remaining)
        assertTrue(wish.settleSubOrder("ord_1", bought = 4, reserved = 4, now = day(1.0)))
        assertEquals(4, wish.boughtTotal)
        assertEquals(0, wish.committedInFlight)
        assertEquals(4, wish.boughtOrCommitted)
        assertEquals(6, wish.remaining)
        assertEquals(WishState.ACTIVE, wish.state)

        // Re-settling ord_1 is strictly idempotent
        assertFalse(wish.settleSubOrder("ord_1", bought = 4, reserved = 4, now = day(2.0)))
        assertEquals(4, wish.boughtTotal)
        assertEquals(6, wish.remaining)

        // Batch 2: reserve 4, buy 4, settle -> progress 8, remaining 2
        assertEquals(4, wish.commit(4, "ord_2"))
        assertTrue(wish.settleSubOrder("ord_2", bought = 4, reserved = 4, now = day(3.0)))
        assertEquals(8, wish.boughtTotal)
        assertEquals(2, wish.remaining)

        // Batch 3: reserve 2 -> closes COMPLETED; settling 2 keeps boughtTotal = 10
        assertEquals(2, wish.commit(2, "ord_3"))
        assertEquals(WishState.COMPLETED, wish.state)
        assertEquals(0, wish.remaining)
        assertTrue(wish.settleSubOrder("ord_3", bought = 2, reserved = 2, now = day(4.0)))
        assertEquals(10, wish.boughtTotal)
        assertEquals(0, wish.committedInFlight)
        assertEquals(WishState.COMPLETED, wish.state)
        assertEquals(0, wish.commit(2, "ord_4"))
    }

    @Test
    fun `C03 OrderLine maxBuyQty clamps open units even if wanted is larger, and shortfall only releases own reserve`() {
        val line = OrderLine("g:WEAPON:tachyonlance:", CargoKind.WEAPON, "tachyonlance", null, "Tachyon Lance", wanted = 10, quotedUnitPrice = 100f, marketId = null, fuelPerLy = 0f).apply {
            maxBuyQty = 4
        }
        assertEquals(4, line.open)
        line.bought = 4
        assertEquals(0, line.open)

        // Short batch after prior completion: 4 bought previously, batch 2 reserves 4 and buys 1 (cancelled after 1)
        val wish = weaponWish(quantity = 10)
        wish.commit(4, "ord_a")
        wish.settleSubOrder("ord_a", bought = 4, reserved = 4, now = day(1.0))
        wish.commit(4, "ord_b")
        // Even if caller wrongly passed reserved = 10 instead of 4, only the in-flight 4 may be released
        wish.settleSubOrder("ord_b", bought = 1, reserved = 10, now = day(2.0))
        assertEquals(5, wish.boughtTotal)
        assertEquals(0, wish.committedInFlight)
        assertEquals(5, wish.remaining)
        assertEquals(WishState.ACTIVE, wish.state)
    }

    @Test
    fun `C03 cancel leaves already bought count intact and never resets committed batches`() {
        val wish = weaponWish(quantity = 10)
        wish.commit(4, "ord_1")
        wish.settleSubOrder("ord_1", bought = 4, reserved = 4, now = day(1.0))
        wish.commit(4, "ord_2")
        assertTrue(wish.cancel())
        assertEquals(WishState.CANCELLED, wish.state)
        assertTrue(wish.settleSubOrder("ord_2", bought = 0, reserved = 4, now = day(2.0)))
        assertEquals(4, wish.boughtTotal)
        assertEquals(0, wish.committedInFlight)
        assertEquals(WishState.CANCELLED, wish.state)
    }

    // --- M19: fine-grained military snapshot access & quote filtering --------------------------

    @Test
    fun `M19 military snapshot invalidates on submarket faction shift, lost commission, or rep downgrade`() {
        val store = PortIntelStore()
        val snap = ChannelSnapshot(
            marketId = "chico",
            submarketId = "generic_military",
            seenAt = day(1.0),
            source = IntelSource.PLAYER_VISIT,
            factionId = "hegemony",
            requiresCommission = false,
            blackMarket = false,
            quotes = listOf(
                RareQuote(
                    lineId = "s:m1",
                    kind = null,
                    itemId = "m1",
                    data = "onslaught",
                    name = "Onslaught",
                    searchText = "onslaught",
                    quantity = 1,
                    unitPrice = 400_000f,
                    dMods = 0,
                    fuelPerLy = 12f,
                    blackMarket = false,
                    marketName = "Chicomoztoc",
                    tabName = CatalogTab.SHIPS.name,
                    hullId = "onslaught",
                    hasRequiredRep = true,
                    requiredRepOrdinal = 7,
                    requiresCommission = true,
                ),
            ),
            submarketFactionId = "hegemony",
            hadCommission = true,
            hasCapturedRep = true,
            capturedRepOrdinal = 7,
        )

        // Matching submarket faction, rep 7, commission held -> valid
        store.record(snap)
        assertNotNull(store.validSnapshot("chico", "generic_military", "hegemony", "hegemony", false, true, "hegemony", 7, true))

        // Different submarket faction invalidates even if market faction matches
        assertNull(store.validSnapshot("chico", "generic_military", "hegemony", "hegemony", false, true, "tritachyon", 7, true))
        assertFalse(store.hasSnapshot("chico", "generic_military"))

        // Lost commission invalidates even when requiresCommission on ChannelSnapshot was false and isEnabled is true
        store.record(snap)
        assertNull(store.validSnapshot("chico", "generic_military", "hegemony", null, false, true, "hegemony", 7, true))
        assertFalse(store.hasSnapshot("chico", "generic_military"))

        // Rep downgrade from 7 to 6 invalidates even when commission is still held and isEnabled is true
        store.record(snap)
        assertNull(store.validSnapshot("chico", "generic_military", "hegemony", "hegemony", false, true, "hegemony", 6, true))
        assertFalse(store.hasSnapshot("chico", "generic_military"))

        // retainQuotes bumps store version so caches invalidate immediately
        store.record(snap)
        val verBefore = store.version
        assertEquals(1, store.retainQuotes("chico", "generic_military") { !it.requiresCommission })
        assertTrue(store.version > verBefore)
        assertTrue(store.get("chico", "generic_military")!!.quotes.isEmpty())
    }

    // --- M21: hard price cap, d-mod cap & hard commitments -------------------------------------

    @Test
    fun `M21 hardMaxUnitPrice never stacks priceTolerance and maxDMods restricts replacements`() {
        val wishLine = OrderLine("g:WEAPON:lance:", CargoKind.WEAPON, "lance", null, "Lance", 2, quotedUnitPrice = 110f, marketId = null, fuelPerLy = 0f).apply {
            hardMaxUnitPrice = 110f
        }
        // Must stay strictly 110f, NOT 110 * 1.1 = 121f
        assertEquals(110f, wishLine.effectiveUnitPriceLimit(0.10f), 1e-4f)

        val manualLine = OrderLine("g:WEAPON:lance:", CargoKind.WEAPON, "lance", null, "Lance", 2, quotedUnitPrice = 100f, marketId = null, fuelPerLy = 0f)
        assertEquals(110f, manualLine.effectiveUnitPriceLimit(0.10f), 1e-4f)

        val shipWishLine = OrderLine("s:m1", null, "m1", "eagle", "Eagle", 1, quotedUnitPrice = 100_000f, marketId = "culann", fuelPerLy = 4f).apply {
            hasMaxDModsLimit = true
            maxDMods = 1
        }
        assertTrue(shipWishLine.allowsShipDMods(0))
        assertTrue(shipWishLine.allowsShipDMods(1))
        assertFalse(shipWishLine.allowsShipDMods(2))

        val manualShipLine = OrderLine("s:m2", null, "m2", "eagle", "Eagle", 1, quotedUnitPrice = 100_000f, marketId = "culann", fuelPerLy = 4f)
        assertTrue(manualShipLine.allowsShipDMods(5))
    }

    @Test
    fun `M21 unspentGoodsCommitment feeds unified BudgetSnapshot and drops on purchase or cancel`() {
        val line = OrderLine("g:WEAPON:lance:", CargoKind.WEAPON, "lance", null, "Lance", 2, quotedUnitPrice = 40_000f, marketId = null, fuelPerLy = 0f).apply {
            hardMaxUnitPrice = 40_000f
        }
        val order = ProcurementOrder("ord_1", "f1", day(0.0), listOf(line)).apply {
            stage = OrderStage.BUYING
            stops += Stop("culann", listOf(PlannedPurchase(line.id, "open_market", 2, 40_000f)))
            pendingHandoverFee = 5_000L
        }
        assertEquals(85_000L, order.unspentGoodsCommitment())

        // Wallet 100k minus 85k hard commitment leaves only 15k free -> second 80k wish order cannot fit
        val snap = BudgetSnapshot(wallet = 100_000f, debt = 0f, reserveFloor = 0f, legacyAccountOwed = 0f, hardCommitments = order.unspentGoodsCommitment().toFloat(), investedCapital = 0f)
        assertEquals(15_000f, snap.freeCash, 1e-3f)

        // Buying 1 unit and cancelling the rest releases commitment cleanly
        order.recordPurchase(line, 1, 40_000f, "Culann", day(1.0))
        order.pendingHandoverFee = 0L
        assertEquals(40_000L, order.unspentGoodsCommitment())
        order.closeAll(Shortfall.CANCELLED)
        assertEquals(0L, order.unspentGoodsCommitment())
    }

    // --- M22: reject bulk COMMODITY wishes -----------------------------------------------------

    @Test
    fun `M22 wishlist rejects bulk COMMODITY kind and allows rare items and ships`() {
        assertFalse(WishlistRules.isWishKindAllowed(CargoKind.COMMODITY))
        assertTrue(WishlistRules.isWishKindAllowed(CargoKind.WEAPON))
        assertTrue(WishlistRules.isWishKindAllowed(CargoKind.FIGHTER))
        assertTrue(WishlistRules.isWishKindAllowed(CargoKind.SPECIAL))
        assertTrue(WishlistRules.isWishKindAllowed(null))
    }

    // --- m05: per-offer timestamps, fresh vs stale split, lowest price recomputation -----------

    @Test
    fun `m05 summarizeOffers splits fresh vs stale quantities and recomputes lowest price across merged channels`() {
        val stalePortA = Offer(
            marketId = "a",
            submarketId = "open_market",
            lineId = "g:WEAPON:lance:",
            available = 100,
            unitPrice = 10_000f,
            blackMarket = false,
            seenAt = day(1.0),
            stale = true,
            intelSource = IntelSource.PLAYER_VISIT,
            marketName = "Port A",
        )
        val freshPortB = Offer(
            marketId = "b",
            submarketId = "open_market",
            lineId = "g:WEAPON:lance:",
            available = 1,
            unitPrice = 25_000f,
            blackMarket = false,
            seenAt = day(11.0),
            stale = false,
            intelSource = IntelSource.FLEET_DOCK,
            marketName = "Port B",
        )
        val legalSummary = Catalog.summarizeOffers(listOf(stalePortA, freshPortB), mapOf("a" to 2f, "b" to 5f))!!
        assertEquals(101, legalSummary.totalStock)
        assertEquals(1, legalSummary.freshStock)
        assertEquals(100, legalSummary.staleStock)
        assertEquals(10_000f, legalSummary.bestOffer.unitPrice, 1e-4f)
        assertTrue(legalSummary.bestOffer.stale)
        assertEquals(day(1.0), legalSummary.bestOffer.seenAt)
        assertEquals("a", legalSummary.bestOffer.marketId)

        // Merging a cheaper black-market offer MUST update the lowest price and attribute it to the black market
        val cheaperBlack = Offer(
            marketId = "c",
            submarketId = "black_market",
            lineId = "g:WEAPON:lance:",
            available = 3,
            unitPrice = 8_000f,
            blackMarket = true,
            seenAt = day(11.0),
            stale = false,
            intelSource = IntelSource.PLAYER_VISIT,
            marketName = "Port C",
        )
        val mergedSummary = Catalog.summarizeOffers(listOf(stalePortA, freshPortB, cheaperBlack), mapOf("a" to 2f, "b" to 5f, "c" to 4f))!!
        assertEquals(104, mergedSummary.totalStock)
        assertEquals(4, mergedSummary.freshStock)
        assertEquals(100, mergedSummary.staleStock)
        assertEquals(8_000f, mergedSummary.bestOffer.unitPrice, 1e-4f)
        assertTrue(mergedSummary.bestOffer.blackMarket)
        assertFalse(mergedSummary.bestOffer.stale)
        assertEquals("c", mergedSummary.bestOffer.marketId)
    }
}
