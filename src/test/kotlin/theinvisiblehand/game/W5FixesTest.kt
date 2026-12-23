package theinvisiblehand.game

import com.thoughtworks.xstream.XStream
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import theinvisiblehand.core.dispatch.DispatchRecord
import theinvisiblehand.core.dispatch.DispatchStage
import theinvisiblehand.core.logistics.PendingIntentKind
import theinvisiblehand.core.logistics.PendingOrderIntent
import theinvisiblehand.core.procurement.ProcurementOrder
import theinvisiblehand.core.time.NEVER
import theinvisiblehand.core.transfer.TransferOrder

class W5FixesTest {

    @Test
    fun `legacy DispatchRecord defaults W5 fields safely and does not treat missing lifetime as infinite`() {
        val xml = """
            <theinvisiblehand.core.dispatch.DispatchRecord>
              <id>tih_dispatch_old</id>
              <requestedAt>100</requestedAt>
              <stage>PENDING_SPAWN</stage>
              <mode>SELL</mode>
              <manifest/>
              <lastPromptAt>90</lastPromptAt>
              <revenue>0.0</revenue>
              <unitsSold>0</unitsSold>
              <soldMixedGoods>false</soldMixedGoods>
              <siteId>site_1</siteId>
              <siteSince>1000</siteSince>
            </theinvisiblehand.core.dispatch.DispatchRecord>
        """.trimIndent()

        val record = XStream().fromXML(xml) as DispatchRecord
        assertEquals(DispatchStage.PENDING_SPAWN, record.stage)
        assertEquals(0, record.intentVersion)
        assertNull(record.pendingIntent)
        assertEquals(0f, record.groundDaysUsed, 1e-4f)
        assertEquals(NEVER, record.groundSince)
        assertFalse(record.cacheLifetimeFrozen)
        assertEquals(-1f, record.cacheLifetimeLimit, 1e-4f)
        // Must still expire using fallback limit rather than returning null (infinite)
        assertEquals(120f, record.remainingGroundDays(10f, fallbackLimitDays = 120f)!!, 1e-4f)
        // Once LootDispatchManager.expire() syncs legacy siteSince -> groundSince, elapsed days count down properly
        record.startGroundClock(record.siteSince)
        assertEquals(110f, record.remainingGroundDays(10f, fallbackLimitDays = 120f)!!, 1e-4f)
    }

    @Test
    fun `DispatchRecord with AWAITING_DISPATCH, PendingOrderIntent, and explicit infinite lifetime round-trips`() {
        val xs = XStream()
        val record = DispatchRecord("d_w5", 500L)
        record.stage = DispatchStage.AWAITING_DISPATCH
        record.freezeLifetimeLimit(extendedMode = true, normalLimitDays = 120f, extendedLimitDays = 0f)
        record.startGroundClock(500L)
        record.groundDaysUsed = 12.5f
        record.intentVersion = 2
        record.pendingIntent = PendingOrderIntent(
            kind = PendingIntentKind.DISPATCH_LAUNCH,
            version = 2,
            createdAt = 500L,
            deliverAt = 600L,
            targetMarketId = "jangala",
            modeName = "STORE",
            carrierKindName = "COURIER",
            carrierOriginMarketId = "culann",
            priceLimit = 12_500f,
            escortFP = 20,
            escortFee = 5_000f,
            expectedTripCost = 12_500f,
        )

        val copy = xs.fromXML(xs.toXML(record)) as DispatchRecord
        assertEquals(DispatchStage.AWAITING_DISPATCH, copy.stage)
        assertTrue(copy.cacheLifetimeFrozen)
        assertEquals(0f, copy.cacheLifetimeLimit, 1e-4f)
        assertNull(copy.remainingGroundDays(50f, fallbackLimitDays = 120f))
        assertEquals(12.5f, copy.groundDaysUsed, 1e-4f)
        assertEquals(500L, copy.groundSince)
        assertEquals(2, copy.intentVersion)
        assertEquals(PendingIntentKind.DISPATCH_LAUNCH, copy.pendingIntent?.kind)
        assertEquals("jangala", copy.pendingIntent?.targetMarketId)
        assertEquals("culann", copy.pendingIntent?.carrierOriginMarketId)
        assertEquals(12_500f, copy.pendingIntent?.priceLimit ?: 0f, 1e-4f)
    }

    @Test
    fun `legacy ProcurementOrder and TransferOrder default W5 handover and intent fields cleanly`() {
        val xs = XStream()
        val procXml = """
            <theinvisiblehand.core.procurement.ProcurementOrder>
              <id>p1</id>
              <fleetId>f1</fleetId>
              <placedAt>100</placedAt>
              <stage>DELIVERING</stage>
              <delivery>PLAYER</delivery>
              <lines/>
              <stops/>
              <manifest/>
              <towedShipIds/>
              <purchases/>
              <spent>0.0</spent>
            </theinvisiblehand.core.procurement.ProcurementOrder>
        """.trimIndent()
        val proc = xs.fromXML(procXml) as ProcurementOrder
        assertEquals(0L, proc.handoverFeePaid)
        assertNull(proc.rendezvousSystemId)
        assertEquals(NEVER, proc.pursuitDeadlineAt)
        assertEquals(NEVER, proc.followStartedAt)
        assertEquals(NEVER, proc.followDeadlineAt)
        assertEquals(0, proc.intentVersion)
        assertNull(proc.pendingIntent)

        val xferXml = """
            <theinvisiblehand.core.transfer.TransferOrder>
              <id>x1</id>
              <fleetId>f1</fleetId>
              <placedAt>100</placedAt>
              <sourceMarketId>culann</sourceMarketId>
              <stage>DELIVERING</stage>
              <destination>PLAYER</destination>
              <lines/>
              <ships/>
              <manifest/>
              <towedShipIds/>
            </theinvisiblehand.core.transfer.TransferOrder>
        """.trimIndent()
        val xfer = xs.fromXML(xferXml) as TransferOrder
        assertEquals(0L, xfer.handoverFeePaid)
        assertNull(xfer.rendezvousSystemId)
        assertEquals(NEVER, xfer.pursuitDeadlineAt)
        assertEquals(NEVER, xfer.followStartedAt)
        assertEquals(NEVER, xfer.followDeadlineAt)
        assertEquals(0, xfer.intentVersion)
        assertNull(xfer.pendingIntent)
    }
}
