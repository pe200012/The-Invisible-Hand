package theinvisiblehand.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import theinvisiblehand.core.combat.CombatIncidentLedger
import theinvisiblehand.core.combat.CombatOutcome
import theinvisiblehand.core.combat.DespawnKind
import theinvisiblehand.core.logistics.CommDelayRules.MS_PER_DAY
import theinvisiblehand.core.logistics.HandoverRules
import theinvisiblehand.core.logistics.HandoverRules.PursuitStep
import theinvisiblehand.core.procurement.Catalog
import theinvisiblehand.core.procurement.ChannelSnapshot
import theinvisiblehand.core.procurement.IntelSource
import theinvisiblehand.core.procurement.Offer
import theinvisiblehand.core.procurement.PortIntelStore
import theinvisiblehand.core.procurement.ProcurementOrder
import theinvisiblehand.core.time.NEVER
import theinvisiblehand.core.transfer.TransferOrder
import java.io.ByteArrayOutputStream
import java.io.ObjectInputStream
import java.io.ObjectOutputStream

class CampaignRegressionTest {
    private val now = -55_656_018_111_000L

    @Test
    fun `pursuit expires at the negative deadline unless contact occurs on the same tick`() {
        val end = HandoverRules.lockPursuitDeadline(NEVER, now, 1f)
        assertEquals(now + 14 * MS_PER_DAY, end)
        assertEquals(PursuitStep.CONTINUE, HandoverRules.resolvePursuitStep(false, end - 1, end))
        assertEquals(PursuitStep.MEET, HandoverRules.resolvePursuitStep(true, end, end))
        for (t in end..end + 1) assertEquals(PursuitStep.EXPIRE, HandoverRules.resolvePursuitStep(false, t, end))
        for (unset in listOf(0L, NEVER)) {
            assertFalse(HandoverRules.isPursuitExpired(1L, unset))
            assertFalse(HandoverRules.isFollowExpired(1L, unset))
            assertNull(HandoverRules.daysRemaining(now, unset))
        }
    }

    @Test
    fun `save load and partial deliveries preserve both timers on procurement and transfer orders`() {
        val pursuit = HandoverRules.lockPursuitDeadline(0L, now, 10f)
        val (start, end) = HandoverRules.lockFollowWindow(NEVER, NEVER, now, 3f)
        val proc = ProcurementOrder("p", "f", now, emptyList()).apply {
            pursuitDeadlineAt = pursuit
            followStartedAt = start
            followDeadlineAt = end
        }
        val transfer = TransferOrder("t", "f", now, "src", emptyList(), emptyList()).apply {
            pursuitDeadlineAt = pursuit
            followStartedAt = start
            followDeadlineAt = end
        }
        val bytes = ByteArrayOutputStream()
        ObjectOutputStream(bytes).use {
            it.writeObject(proc)
            it.writeObject(transfer)
        }
        ObjectInputStream(bytes.toByteArray().inputStream()).use {
            val p = it.readObject() as ProcurementOrder
            val t = it.readObject() as TransferOrder
            for (saved in listOf(p.pursuitDeadlineAt, t.pursuitDeadlineAt)) {
                assertEquals(pursuit, HandoverRules.lockPursuitDeadline(saved, now + MS_PER_DAY, 90f))
            }
            for (saved in listOf(p.followStartedAt to p.followDeadlineAt, t.followStartedAt to t.followDeadlineAt)) {
                assertEquals(start to end, HandoverRules.lockFollowWindow(saved.first, saved.second, now + MS_PER_DAY, 7f))
            }
        }
        assertEquals(2f, HandoverRules.daysRemaining(now + MS_PER_DAY, end))
        assertFalse(HandoverRules.isFollowExpired(end - 1, end))
        assertTrue(HandoverRules.isFollowExpired(end, end))
        assertTrue(HandoverRules.isFollowExpired(end + 1, end))
        assertEquals(0f, HandoverRules.daysRemaining(end + 1, end))
    }

    @Test
    fun `absent snapshot times cannot contribute stale inventory or prices`() {
        val store = PortIntelStore()
        for (time in listOf(NEVER, 0L, now)) {
            val snap = ChannelSnapshot("a", "open_market", time, IntelSource.PLAYER_VISIT, "player", false, false, emptyList())
            store.record(snap)
            val valid = store.validSnapshot("a", "open_market", "player", null, false, true)
            assertEquals(if (time == now) snap else null, valid)
        }
    }

    @Test
    fun `negative rare quote retains the age of its own price when merged with live and newer offers`() {
        val snap = ChannelSnapshot("a", "open_market", now, IntelSource.PLAYER_VISIT, "player", false, false, emptyList())
        assertTrue(snap.isFresh(now, 7f))
        val stale = !snap.isFresh(now + 30 * MS_PER_DAY, 7f)
        assertTrue(stale)
        val live = Offer("b", "open_market", "gun", 3, 40f)
        assertEquals(NEVER, live.seenAt)
        val old = live.copy(marketId = "a", available = 2, unitPrice = 20f, seenAt = now, stale = stale, intelSource = snap.source)
        val fresh = old.copy(unitPrice = 30f, seenAt = now + 29 * MS_PER_DAY, stale = false, blackMarket = true)
        val summary = Catalog.summarizeOffers(listOf(live, fresh, old), emptyMap())!!
        assertEquals(old, summary.bestOffer)
        assertEquals(2, summary.staleStock)
        assertEquals(5, summary.freshStock)
    }

    @Test
    fun `polling an active battle stays quiet while fresh callbacks still force reconciliation`() {
        val ledger = CombatIncidentLedger()
        val inc = ledger.getOrCreateActive("f", null, null, now)
        assertTrue(inc.observe(CombatOutcome.IN_BATTLE))
        inc.dirty = false
        repeat(1000) {
            val same = ledger.getOrCreateActive("f", null, null, now)
            assertFalse(same.observe(CombatOutcome.IN_BATTLE))
            assertFalse(ledger.hasDirtyIncidents())
        }
        ledger.recordBattle("f", null, null, now, true)
        assertTrue(ledger.hasDirtyIncidents())
        inc.dirty = false
        ledger.recordDespawn("f", null, null, now, DespawnKind.DESTROYED_BY_BATTLE)
        assertTrue(ledger.hasDirtyIncidents())
        assertTrue(inc.observe(CombatOutcome.CONFIRMED_DESTROYED))
        ledger.resolve(inc, CombatOutcome.CONFIRMED_DESTROYED)
        assertFalse(ledger.hasDirtyIncidents())
    }
}
