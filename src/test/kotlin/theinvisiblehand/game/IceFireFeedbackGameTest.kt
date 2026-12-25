package theinvisiblehand.game

import com.thoughtworks.xstream.XStream
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import theinvisiblehand.core.procurement.NearMissReason
import theinvisiblehand.core.procurement.OrderLine
import theinvisiblehand.core.procurement.ProcurementWish
import theinvisiblehand.core.procurement.WishNearMiss
import theinvisiblehand.dispatch.LootDispatchManager
import theinvisiblehand.procurement.CodexVisibility

class IceFireFeedbackGameTest {

    @Test
    fun `uninitialized Codex hides gated items but keeps ordinary catalog entries`() {
        assertFalse(CodexVisibility.lockedOrPending(null, emptySet()))
        assertTrue(CodexVisibility.lockedOrPending(null, setOf("codex_unlockable")))
        assertTrue(CodexVisibility.lockedOrPending(null, setOf("codex_require_related")))
        assertFalse(CodexVisibility.lockedOrPending(false, setOf("codex_unlockable")))
        assertTrue(CodexVisibility.lockedOrPending(true, emptySet()))
    }

    @Test
    fun `direct handover requires full premium before touching cargo and refunds only failed handoffs`() {
        var wallet = 108L
        var attempts = 0
        fun book(cost: Long, success: Boolean) = LootDispatchManager.withDirectPremium(
            cost,
            withdraw = { if (it > wallet) false else { wallet -= it; true } },
            refund = { wallet += it },
            handoff = {
                attempts++
                assertEquals(108L - cost, wallet)
                success
            },
        )
        assertFalse(book(109, true))
        assertEquals(0, attempts)
        assertFalse(book(108, false))
        assertEquals(108L, wallet)
        assertTrue(book(0, true))
        assertEquals(108L, wallet)
        assertTrue(book(108, true))
        assertEquals(0L, wallet)
        assertEquals(3, attempts)
    }

    @Test
    fun `a stale queued arrival callback invalidates a passive hold`() {
        assertEquals(
            Fleets.GoToAction.RESET,
            Fleets.decideGoToAction(
                com.fs.starfarer.api.campaign.FleetAssignment.ORBIT_PASSIVE,
                sameTarget = true, hasCompletionScript = false, hasTrailingOrbitHold = false,
                hasUnexpectedQueued = true, withinHoldDistance = true,
            ),
        )
    }

    @Test
    fun `CodexVisibility hides locked or hidden entries unless player already knows them`() {
        assertTrue(CodexVisibility.isEntryAllowed(codexLocked = false, hiddenInCodex = false, playerKnows = false))
        assertFalse(CodexVisibility.isEntryAllowed(codexLocked = true, hiddenInCodex = false, playerKnows = false))
        assertFalse(CodexVisibility.isEntryAllowed(codexLocked = false, hiddenInCodex = true, playerKnows = false))
        assertTrue(CodexVisibility.isEntryAllowed(codexLocked = true, hiddenInCodex = false, playerKnows = true))
        assertTrue(CodexVisibility.isEntryAllowed(codexLocked = false, hiddenInCodex = true, playerKnows = true))
    }

    @Test
    fun `LootDispatchManager canAcceptDirectHandover validates proximity, limit, eligibility and trading setting`() {
        assertTrue(
            LootDispatchManager.canAcceptDirectHandover(
                activeDispatches = 1,
                maxActive = 2,
                nextToPlayer = true,
                canAcceptDispatch = true,
                isTrading = false,
                useTradingGroups = false,
                hasItems = true,
            ),
        )
        assertTrue(
            LootDispatchManager.canAcceptDirectHandover(
                activeDispatches = 0,
                maxActive = 2,
                nextToPlayer = true,
                canAcceptDispatch = true,
                isTrading = true,
                useTradingGroups = true,
                hasItems = true,
            ),
        )
        assertFalse(
            LootDispatchManager.canAcceptDirectHandover(
                activeDispatches = 0,
                maxActive = 2,
                nextToPlayer = true,
                canAcceptDispatch = true,
                isTrading = true,
                useTradingGroups = false,
                hasItems = true,
            ),
        )
        assertFalse(
            LootDispatchManager.canAcceptDirectHandover(
                activeDispatches = 2,
                maxActive = 2,
                nextToPlayer = true,
                canAcceptDispatch = true,
                isTrading = false,
                useTradingGroups = true,
                hasItems = true,
            ),
        )
        assertFalse(
            LootDispatchManager.canAcceptDirectHandover(
                activeDispatches = 0,
                maxActive = 2,
                nextToPlayer = false,
                canAcceptDispatch = true,
                isTrading = false,
                useTradingGroups = true,
                hasItems = true,
            ),
        )
        assertFalse(
            LootDispatchManager.canAcceptDirectHandover(
                activeDispatches = 0,
                maxActive = 2,
                nextToPlayer = true,
                canAcceptDispatch = false,
                isTrading = false,
                useTradingGroups = true,
                hasItems = true,
            ),
        )
        assertFalse(
            LootDispatchManager.canAcceptDirectHandover(
                activeDispatches = 0,
                maxActive = 2,
                nextToPlayer = true,
                canAcceptDispatch = true,
                isTrading = false,
                useTradingGroups = true,
                hasItems = false,
            ),
        )
    }

    @Test
    fun `legacy ProcurementWish and OrderLine XML missing minDMods and nearMisses deserialize cleanly`() {
        val xs = XStream()
        xs.allowTypesByWildcard(arrayOf("theinvisiblehand.**"))

        val legacyWishXml = """
            <theinvisiblehand.core.procurement.ProcurementWish>
              <id>w_old</id>
              <fleetId>f1</fleetId>
              <specIdOrBaseHull>odyssey</specIdOrBaseHull>
              <displayName>Odyssey</displayName>
              <maxDMods>2</maxDMods>
              <quantity>1</quantity>
              <maxAllInPrice>500000.0</maxAllInPrice>
              <allowBlackMarkets>false</allowBlackMarkets>
              <delivery>STORAGE</delivery>
              <storageMarketId>jangala</storageMarketId>
              <createdAt>100</createdAt>
              <expiresAt>99999</expiresAt>
              <boughtOrCommitted>0</boughtOrCommitted>
              <boughtTotal>0</boughtTotal>
              <committedInFlight>0</committedInFlight>
              <settledOrderIds/>
              <state>ACTIVE</state>
            </theinvisiblehand.core.procurement.ProcurementWish>
        """.trimIndent()
        val wish = xs.fromXML(legacyWishXml) as ProcurementWish
        assertEquals(0, wish.minDMods)
        assertNotNull(wish.nearMisses)
        assertTrue(wish.nearMisses.isEmpty())

        wish.recordNearMiss("culann", "Culann", NearMissReason.TOO_MANY_DMODS, 3, -55_000L)
        val roundTripped = xs.fromXML(xs.toXML(wish)) as ProcurementWish
        assertEquals(1, roundTripped.nearMisses.size)
        val miss: WishNearMiss = roundTripped.nearMisses.single()
        assertEquals("Culann", miss.marketName)
        assertEquals(NearMissReason.TOO_MANY_DMODS, miss.reason)
        assertEquals(3, miss.detail)

        val legacyLineXml = """
            <theinvisiblehand.core.procurement.OrderLine>
              <id>ship:1</id>
              <itemId>1</itemId>
              <data>odyssey</data>
              <name>Odyssey</name>
              <wanted>1</wanted>
              <quotedUnitPrice>400000.0</quotedUnitPrice>
              <marketId>jangala</marketId>
              <fuelPerLy>10.0</fuelPerLy>
              <bought>0</bought>
              <spent>0.0</spent>
              <dropped>0</dropped>
              <hardMaxUnitPrice>0.0</hardMaxUnitPrice>
              <hasMaxDModsLimit>true</hasMaxDModsLimit>
              <maxDMods>2</maxDMods>
              <maxBuyQty>0</maxBuyQty>
            </theinvisiblehand.core.procurement.OrderLine>
        """.trimIndent()
        val line = xs.fromXML(legacyLineXml) as OrderLine
        assertEquals(0, line.minDMods)
        assertTrue(line.allowsShipDMods(0))
        assertTrue(line.allowsShipDMods(2))
        assertFalse(line.allowsShipDMods(3))
    }
}
