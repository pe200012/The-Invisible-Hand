package theinvisiblehand.game

import com.fs.starfarer.api.combat.ShipHullSpecAPI.ShipTypeHints
import com.thoughtworks.xstream.XStream
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import theinvisiblehand.core.dispatch.CargoKind
import theinvisiblehand.core.procurement.CatalogEntry
import theinvisiblehand.core.procurement.CatalogTab
import theinvisiblehand.core.procurement.ChannelSnapshot
import theinvisiblehand.core.procurement.Delivery
import theinvisiblehand.core.procurement.IntelSource
import theinvisiblehand.core.procurement.Offer
import theinvisiblehand.core.procurement.OrderLine
import theinvisiblehand.core.procurement.PortIntelStore
import theinvisiblehand.core.procurement.ProcurementOrder
import theinvisiblehand.core.procurement.ProcurementWish
import theinvisiblehand.core.procurement.RareQuote
import theinvisiblehand.core.procurement.WishState
import theinvisiblehand.procurement.PortVisitListener
import theinvisiblehand.procurement.ShipListing
import theinvisiblehand.procurement.Stock
import theinvisiblehand.procurement.StockCatalog
import theinvisiblehand.procurement.StockListing

class FixDFixesTest {

    // --- C03 & M21: XStream compatibility for newly persisted fields ---------------------------

    @Test
    fun `legacy OrderLine, ProcurementOrder, ChannelSnapshot, RareQuote, and ProcurementWish deserialize safely`() {
        val xs = XStream()
        val oldLine = xs.fromXML(
            """
            <theinvisiblehand.core.procurement.OrderLine>
              <id>s:m1</id>
              <itemId>m1</itemId>
              <data>eagle</data>
              <name>Eagle</name>
              <wanted>1</wanted>
              <quotedUnitPrice>100000.0</quotedUnitPrice>
              <marketId>culann</marketId>
              <fuelPerLy>4.0</fuelPerLy>
            </theinvisiblehand.core.procurement.OrderLine>
            """.trimIndent(),
        ) as OrderLine
        assertEquals(0f, oldLine.hardMaxUnitPrice)
        assertFalse(oldLine.hasMaxDModsLimit)
        assertTrue(oldLine.allowsShipDMods(4))
        assertEquals(0, oldLine.maxBuyQty)
        assertEquals(1, oldLine.open)

        val oldOrder = xs.fromXML(
            """
            <theinvisiblehand.core.procurement.ProcurementOrder>
              <id>o_old</id>
              <fleetId>f1</fleetId>
            </theinvisiblehand.core.procurement.ProcurementOrder>
            """.trimIndent(),
        ) as ProcurementOrder
        assertNull(oldOrder.wishId)
        assertEquals(0, oldOrder.wishReservedQty)
        assertFalse(oldOrder.wishSettled)

        val oldSnap = xs.fromXML(
            """
            <theinvisiblehand.core.procurement.ChannelSnapshot>
              <marketId>culann</marketId>
              <submarketId>generic_military</submarketId>
              <seenAt>100</seenAt>
              <source>PLAYER_VISIT</source>
              <factionId>tritachyon</factionId>
              <requiresCommission>true</requiresCommission>
              <blackMarket>false</blackMarket>
            </theinvisiblehand.core.procurement.ChannelSnapshot>
            """.trimIndent(),
        ) as ChannelSnapshot
        assertFalse(oldSnap.hasCapturedRep)
        assertEquals(-1, oldSnap.capturedRepOrdinal)
        assertNull(oldSnap.submarketFactionId)

        val oldWish = xs.fromXML(
            """
            <theinvisiblehand.core.procurement.ProcurementWish>
              <id>w_old</id>
              <fleetId>f1</fleetId>
              <kind>WEAPON</kind>
              <specIdOrBaseHull>lance</specIdOrBaseHull>
              <displayName>Lance</displayName>
              <maxDMods>-1</maxDMods>
              <quantity>10</quantity>
              <maxAllInPrice>110.0</maxAllInPrice>
              <allowBlackMarkets>false</allowBlackMarkets>
              <delivery>STORAGE</delivery>
              <storageMarketId>culann</storageMarketId>
              <createdAt>0</createdAt>
              <expiresAt>10000</expiresAt>
              <boughtOrCommitted>4</boughtOrCommitted>
              <state>ACTIVE</state>
            </theinvisiblehand.core.procurement.ProcurementWish>
            """.trimIndent(),
        ) as ProcurementWish
        assertEquals(4, oldWish.boughtTotal)
        assertEquals(0, oldWish.committedInFlight)
        assertNotNull(oldWish.settledOrderIds)
        assertEquals(6, oldWish.remaining)
    }

    @Test
    fun `C03 ProcurementWish reload keeps idempotent settledOrderIds`() {
        val xs = XStream()
        val wish = ProcurementWish(
            id = "w_idem",
            fleetId = "f1",
            kind = CargoKind.WEAPON,
            specIdOrBaseHull = "lance",
            data = null,
            displayName = "Lance",
            maxDMods = -1,
            quantity = 10,
            maxAllInPrice = 110f,
            allowBlackMarkets = false,
            delivery = Delivery.STORAGE,
            storageMarketId = "culann",
            createdAt = 0L,
            expiresAt = 86_400_000L * 30,
        )
        wish.commit(4, "ord_1")
        wish.settleSubOrder("ord_1", bought = 4, reserved = 4, now = 86_400_000L)

        val reloaded = xs.fromXML(xs.toXML(wish)) as ProcurementWish
        assertEquals(4, reloaded.boughtTotal)
        assertEquals(0, reloaded.committedInFlight)
        // Settling ord_1 again after reload MUST be a no-op
        assertFalse(reloaded.settleSubOrder("ord_1", bought = 4, reserved = 4, now = 86_400_000L * 2))
        assertEquals(4, reloaded.boughtTotal)
        assertEquals(6, reloaded.remaining)
    }

    // --- M18: pure snapshot ship DTO & docking-gated live lookup -------------------------------

    @Test
    fun `M18 snapshot ShipListing requires no live FleetMemberAPI and keeps DTO metadata immutable`() {
        val dto = ShipListing(
            member = null,
            marketId = "culann",
            marketName = "Culann",
            submarketId = "open_market",
            price = 250_000f,
            dMods = 1,
            blackMarket = false,
            memberId = "mem_42",
            baseHullId = "eagle",
            name = "Eagle-class Cruiser",
            fuelPerLy = 4f,
            seenAt = 86_400_000L,
            stale = false,
            intelSource = IntelSource.PLAYER_VISIT,
            hullId = "eagle",
            spriteName = "graphics/ships/eagle/eagle_base.png",
            hullSizeName = "CRUISER",
            searchTextOverride = "eagle cruiser midline",
        )
        assertNull(dto.member)
        assertEquals("eagle", dto.hullId)
        assertEquals("graphics/ships/eagle/eagle_base.png", dto.spriteName)
        assertEquals("eagle cruiser midline", dto.searchTextOverride)
    }

    // --- M19: StockListing invalidates stale caches on intelVersion or accessDigest drift ------

    @Test
    fun `M19 StockListing rebuilds legal and black-market merged catalogs whenever version or digest changes`() {
        var ver = 1
        var digest = "ext|bm1|hegemony"
        var scans = 0

        fun buildListing(): StockListing {
            val capturedVer = ver
            val capturedDigest = digest
            scans++
            val price = if (capturedDigest.contains("hegemony")) 100f else 200f
            val legal = StockCatalog(
                entries = listOf(CatalogEntry("g:WEAPON:lance:", CatalogTab.WEAPONS, "Lance", "lance", price, 2, 1, 1f)),
                goods = emptyMap(),
                ships = emptyMap(),
                daysTo = mapOf("m1" to 1f),
            )
            return StockListing(
                legal = legal,
                withBlackMarkets = {
                    StockCatalog(
                        entries = listOf(CatalogEntry("g:WEAPON:lance:", CatalogTab.WEAPONS, "Lance", "lance", price - 20f, 3, 2, 1f)),
                        goods = emptyMap(),
                        ships = emptyMap(),
                        daysTo = mapOf("m1" to 1f),
                    )
                },
                intelVersion = capturedVer,
                accessDigest = capturedDigest,
                freshnessCheck = { ver to digest },
                rebuild = { buildListing() },
            )
        }

        val listing = buildListing()
        assertEquals(100f, listing.catalog(false).entries.single().unitPrice, 1e-4f)
        assertEquals(80f, listing.catalog(true).entries.single().unitPrice, 1e-4f)
        assertEquals(1, scans)

        // Flip faction / lose commission -> digest changes -> both legal and black-market caches rebuild immediately
        digest = "ext|bm1|none"
        ver++
        assertEquals(200f, listing.catalog(false).entries.single().unitPrice, 1e-4f)
        assertEquals(180f, listing.catalog(true).entries.single().unitPrice, 1e-4f)
        assertEquals(2, scans)
    }

    @Test
    fun `M19 Stock pre-read gate respects submarket faction, commission, and standing downgrade`() {
        val store = PortIntelStore()
        store.record(
            ChannelSnapshot(
                marketId = "chico",
                submarketId = "generic_military",
                seenAt = 100L,
                source = IntelSource.PLAYER_VISIT,
                factionId = "hegemony",
                requiresCommission = false,
                blackMarket = false,
                quotes = emptyList(),
                submarketFactionId = "hegemony",
                hadCommission = true,
                hasCapturedRep = true,
                capturedRepOrdinal = 7,
            ),
        )
        assertTrue(
            Stock.shouldExposeRareSubmarket(
                extendedMode = true,
                marketId = "chico",
                submarketId = "generic_military",
                currentFactionId = "hegemony",
                currentCommissionFactionId = "hegemony",
                hostile = false,
                enabled = true,
                portIntel = store,
                currentSubmarketFactionId = "hegemony",
                currentRepOrdinal = 7,
                isMilitary = true,
            ),
        )
        assertFalse(
            Stock.shouldExposeRareSubmarket(
                extendedMode = true,
                marketId = "chico",
                submarketId = "generic_military",
                currentFactionId = "hegemony",
                currentCommissionFactionId = "hegemony",
                hostile = false,
                enabled = true,
                portIntel = store,
                currentSubmarketFactionId = "hegemony",
                currentRepOrdinal = 6,
                isMilitary = true,
            ),
        )
        assertFalse(store.hasSnapshot("chico", "generic_military"))
    }

    // --- M22: static hull filter excludes unboardable, stations, modules, hidden, d-hulls ------

    @Test
    fun `M22 static hull filter keeps standard purchasable hulls and excludes hidden, d-hulls, and stations`() {
        assertTrue(Stock.isStaticHullAllowed("eagle", "eagle", 120_000f, setOf(ShipTypeHints.COMBAT), isDHull = false, isDefaultDHull = false))
        assertFalse(Stock.isStaticHullAllowed("eagle_d", "eagle", 90_000f, setOf(ShipTypeHints.COMBAT), isDHull = true, isDefaultDHull = false))
        assertFalse(Stock.isStaticHullAllowed("station1", "station1", 500_000f, setOf(ShipTypeHints.STATION), isDHull = false, isDefaultDHull = false))
        assertFalse(Stock.isStaticHullAllowed("secret", "secret", 500_000f, setOf(ShipTypeHints.HIDE_IN_CODEX), isDHull = false, isDefaultDHull = false))
        assertFalse(Stock.isStaticHullAllowed("drone", "drone", 10_000f, setOf(ShipTypeHints.UNBOARDABLE), isDHull = false, isDefaultDHull = false))
        assertFalse(Stock.isStaticHullAllowed("free", "free", 0f, setOf(ShipTypeHints.COMBAT), isDHull = false, isDefaultDHull = false))
    }

    // --- Q03: PortVisitListener physical dock check rejects remote/cross-system callbacks ------

    @Test
    fun `Q03 PortVisitListener physical dock check blocks cross-system and out-of-range remote callbacks`() {
        assertTrue(PortVisitListener.isPhysicallyDocked(hasPlayerAndEntity = true, sameLocation = true, distance = 150f, entityRadius = 100f))
        assertTrue(PortVisitListener.isPhysicallyDocked(hasPlayerAndEntity = true, sameLocation = true, distance = 700f, entityRadius = 100f))
        assertFalse(PortVisitListener.isPhysicallyDocked(hasPlayerAndEntity = true, sameLocation = true, distance = 701f, entityRadius = 100f))
        assertFalse(PortVisitListener.isPhysicallyDocked(hasPlayerAndEntity = true, sameLocation = false, distance = 10f, entityRadius = 100f))
        assertFalse(PortVisitListener.isPhysicallyDocked(hasPlayerAndEntity = false, sameLocation = true, distance = 10f, entityRadius = 100f))
        assertFalse(PortVisitListener.isPhysicallyDocked(hasPlayerAndEntity = true, sameLocation = true, distance = Float.NaN, entityRadius = 100f))
    }
}
