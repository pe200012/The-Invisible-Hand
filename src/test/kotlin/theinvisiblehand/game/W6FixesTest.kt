package theinvisiblehand.game

import com.thoughtworks.xstream.XStream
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
import theinvisiblehand.core.time.NEVER
import theinvisiblehand.procurement.PortVisitListener
import theinvisiblehand.procurement.ProcurementManager
import theinvisiblehand.procurement.Stock

class W6FixesTest {

    @Test
    fun `Stock pre-read gate allows all live reads in normal mode and blocks unknown ports in Extended Mode`() {
        val store = PortIntelStore()

        // Normal mode: always exposed even with zero snapshots
        assertTrue(
            Stock.shouldExposeRareSubmarket(
                extendedMode = false,
                marketId = "unknown_port",
                submarketId = "open_market",
                currentFactionId = "hegemony",
                currentCommissionFactionId = null,
                hostile = false,
                enabled = true,
                portIntel = store,
            ),
        )

        // Extended Mode: unknown port MUST be blocked BEFORE reading shelves or triggering refreshIfDue
        assertFalse(
            Stock.shouldExposeRareSubmarket(
                extendedMode = true,
                marketId = "unknown_port",
                submarketId = "open_market",
                currentFactionId = "hegemony",
                currentCommissionFactionId = null,
                hostile = false,
                enabled = true,
                portIntel = store,
            ),
        )

        // Record snapshot for open market only -> military and black remain blocked
        store.record(
            ChannelSnapshot(
                marketId = "known_port",
                submarketId = "open_market",
                seenAt = 100L,
                source = IntelSource.FLEET_DOCK,
                factionId = "tritachyon",
                requiresCommission = false,
                blackMarket = false,
                quotes = emptyList(),
            ),
        )
        assertTrue(
            Stock.shouldExposeRareSubmarket(
                extendedMode = true,
                marketId = "known_port",
                submarketId = "open_market",
                currentFactionId = "tritachyon",
                currentCommissionFactionId = null,
                hostile = false,
                enabled = true,
                portIntel = store,
            ),
        )
        assertFalse(
            Stock.shouldExposeRareSubmarket(
                extendedMode = true,
                marketId = "known_port",
                submarketId = "black_market",
                currentFactionId = "tritachyon",
                currentCommissionFactionId = null,
                hostile = false,
                enabled = true,
                portIntel = store,
            ),
        )

        // Ownership change invalidates snapshot immediately at the pre-read gate
        assertFalse(
            Stock.shouldExposeRareSubmarket(
                extendedMode = true,
                marketId = "known_port",
                submarketId = "open_market",
                currentFactionId = "hegemony",
                currentCommissionFactionId = null,
                hostile = false,
                enabled = true,
                portIntel = store,
            ),
        )
        assertFalse(store.hasSnapshot("known_port", "open_market"))
    }

    @Test
    fun `legacy ProcurementManager XML defaults portIntel, wishes, and wishBudget without fabricating visits`() {
        val xml = """
            <theinvisiblehand.procurement.ProcurementManager>
              <orders/>
            </theinvisiblehand.procurement.ProcurementManager>
        """.trimIndent()
        val manager = XStream().fromXML(xml) as ProcurementManager

        assertNotNull(manager.portIntel())
        assertEquals(0, manager.portIntel().size())
        assertTrue(manager.wishes().isEmpty())
        assertEquals(NEVER, manager.wishBudget().lastQueryAt)
        assertEquals(0, manager.wishBudget().cursorIndex)
    }

    @Test
    fun `PortIntelStore, RareQuote, ProcurementWish, WishQueryBudget, and PortVisitListener round-trip cleanly`() {
        val xs = XStream()
        val store = PortIntelStore()
        store.record(
            ChannelSnapshot(
                marketId = "culann",
                submarketId = "generic_military",
                seenAt = 86_400_000L * 5,
                source = IntelSource.WISH_CONTACT,
                factionId = "tritachyon",
                requiresCommission = true,
                blackMarket = false,
                quotes = listOf(
                    RareQuote(
                        lineId = "g:WEAPON:tachyonlance:",
                        kind = CargoKind.WEAPON,
                        itemId = "tachyonlance",
                        data = null,
                        name = "Tachyon Lance",
                        searchText = "tachyon lance",
                        quantity = 1,
                        unitPrice = 28_000f,
                        dMods = 0,
                        fuelPerLy = 0f,
                        blackMarket = false,
                        marketName = "Culann",
                        tabName = CatalogTab.WEAPONS.name,
                    ),
                ),
            ),
        )
        val storeCopy = xs.fromXML(xs.toXML(store)) as PortIntelStore
        val snap = storeCopy.get("culann", "generic_military")
        assertNotNull(snap)
        assertEquals(IntelSource.WISH_CONTACT, snap?.source)
        assertTrue(snap?.requiresCommission == true)
        assertEquals(1, snap?.quotes?.size)
        assertEquals("tachyonlance", snap?.quotes?.single()?.itemId)

        val wish = ProcurementWish(
            id = "w_rt",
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
            createdAt = 100L,
            expiresAt = 200L,
        )
        wish.commit(1, "ord_1")
        val wishCopy = xs.fromXML(xs.toXML(wish)) as ProcurementWish
        assertEquals(WishState.ACTIVE, wishCopy.state)
        assertEquals(1, wishCopy.boughtOrCommitted)
        assertEquals("ord_1", wishCopy.activeOrderId)

        val budget = WishQueryBudget()
        budget.selectNextBatch(listOf("a", "b", "c"), now = 500L, intervalDays = 3f, batchSize = 2)
        val budgetCopy = xs.fromXML(xs.toXML(budget)) as WishQueryBudget
        assertEquals(500L, budgetCopy.lastQueryAt)
        assertEquals(2, budgetCopy.cursorIndex)

        val listenerCopy = xs.fromXML(xs.toXML(PortVisitListener())) as PortVisitListener
        assertNotNull(listenerCopy)
    }
}
