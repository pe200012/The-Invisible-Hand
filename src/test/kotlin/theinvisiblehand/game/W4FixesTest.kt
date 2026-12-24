package theinvisiblehand.game

import com.fs.starfarer.api.campaign.CampaignEventListener.FleetDespawnReason
import com.fs.starfarer.api.impl.campaign.ids.MemFlags
import com.thoughtworks.xstream.XStream
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import theinvisiblehand.core.combat.CombatIncidentLedger
import theinvisiblehand.core.combat.CombatLossReceipt
import theinvisiblehand.core.combat.DespawnKind
import theinvisiblehand.core.dispatch.DispatchRecord
import theinvisiblehand.core.logistics.DutyMode
import theinvisiblehand.core.logistics.FleetDutyRules
import theinvisiblehand.core.logistics.TowDisposition
import theinvisiblehand.procurement.TowedShips

class W4FixesTest {

    private class FakeFlagMemory : FleetDutyPolicy.FlagMemory {
        val reasons = HashMap<String, MutableSet<String>>()
        val bareBooleans = HashMap<String, Boolean>()

        override fun setWithReason(flag: String, reason: String, value: Boolean, expireDays: Float) {
            val set = reasons.getOrPut(flag) { LinkedHashSet() }
            if (value) set += reason else set -= reason
            if (set.isEmpty()) reasons.remove(flag)
        }

        override fun hasReason(flag: String, reason: String): Boolean = reasons[flag]?.contains(reason) == true

        override fun isTrue(flag: String): Boolean =
            !reasons[flag].isNullOrEmpty() || bareBooleans[flag] == true

        override fun unsetBare(flag: String) {
            bareBooleans.remove(flag)
        }

        override fun hasBareBoolean(flag: String): Boolean = flag in bareBooleans
    }

    @Test
    fun `FleetDutyPolicy keeps three flags in normal mode and revokes only TIH reasons in Extended Mode`() {
        val mem = FakeFlagMemory()
        // Pre-seed an external mod's protection on one flag, plus legacy TIH safety reasons and bare busy.
        mem.setWithReason(MemFlags.MEMORY_KEY_MAKE_NON_HOSTILE, "other_mod_diplomacy", true, -1f)
        for (flag in FleetDutyPolicy.SAFETY_FLAGS) {
            mem.setWithReason(flag, FleetDutyRules.LEGACY_SAFETY_REASON, true, -1f)
        }
        mem.bareBooleans[MemFlags.FLEET_BUSY] = true

        // Normal mode keeps safety flags and sets TIH busy/no-military-response leases without wiping bare/external FLEET_BUSY (m02).
        FleetDutyPolicy.reconcileMemory(mem, DutyMode.SHIELDED, holdsOurTask = true)
        for (flag in FleetDutyPolicy.SAFETY_FLAGS) {
            assertTrue(mem.isTrue(flag))
            assertTrue(mem.hasReason(flag, FleetDutyRules.SAFETY_REASON))
        }
        assertTrue(mem.hasBareBoolean(MemFlags.FLEET_BUSY))
        assertTrue(mem.hasReason(MemFlags.FLEET_BUSY, FleetDutyRules.DUTY_REASON))
        assertTrue(mem.hasReason(MemFlags.FLEET_NO_MILITARY_RESPONSE, FleetDutyRules.DUTY_REASON))
        assertFalse(mem.hasReason(MemFlags.MEMORY_KEY_FLEET_DO_NOT_GET_SIDETRACKED, FleetDutyRules.DUTY_REASON))

        // Extended Mode revokes legacy & new TIH reasons, preserves external mod protection, and sets DO_NOT_GET_SIDETRACKED.
        val externalKept = FleetDutyPolicy.reconcileMemory(mem, DutyMode.UNSHIELDED, holdsOurTask = true)
        assertEquals(listOf(MemFlags.MEMORY_KEY_MAKE_NON_HOSTILE), externalKept)
        assertTrue(mem.isTrue(MemFlags.MEMORY_KEY_MAKE_NON_HOSTILE))
        assertTrue(mem.hasReason(MemFlags.MEMORY_KEY_MAKE_NON_HOSTILE, "other_mod_diplomacy"))
        assertFalse(mem.hasReason(MemFlags.MEMORY_KEY_MAKE_NON_HOSTILE, FleetDutyRules.LEGACY_SAFETY_REASON))
        assertFalse(mem.isTrue(MemFlags.FLEET_IGNORED_BY_OTHER_FLEETS))
        assertFalse(mem.isTrue(MemFlags.FLEET_IGNORES_OTHER_FLEETS))
        assertTrue(mem.hasReason(MemFlags.MEMORY_KEY_FLEET_DO_NOT_GET_SIDETRACKED, FleetDutyRules.DUTY_REASON))
        assertTrue(mem.hasReason(MemFlags.FLEET_BUSY, FleetDutyRules.DUTY_REASON))
        assertTrue(mem.hasReason(MemFlags.FLEET_NO_MILITARY_RESPONSE, FleetDutyRules.DUTY_REASON))

        // Release removes only TIH reasons, leaving external mod flag and uncorroborated bare flag intact.
        FleetDutyPolicy.releaseMemory(mem, hasOurTaskOrLegacyOwnership = true)
        assertTrue(mem.isTrue(MemFlags.MEMORY_KEY_MAKE_NON_HOSTILE))
        assertFalse(mem.isTrue(MemFlags.MEMORY_KEY_FLEET_DO_NOT_GET_SIDETRACKED))
        assertFalse(mem.hasReason(MemFlags.FLEET_BUSY, FleetDutyRules.DUTY_REASON))
        assertTrue(mem.hasBareBoolean(MemFlags.FLEET_BUSY))
        assertFalse(mem.isTrue(MemFlags.FLEET_NO_MILITARY_RESPONSE))
    }

    @Test
    fun `FleetDutyPolicy never clears uncorroborated third-party bare FLEET_BUSY`() {
        val mem = FakeFlagMemory()
        mem.bareBooleans[MemFlags.FLEET_BUSY] = true
        FleetDutyPolicy.releaseMemory(mem, hasOurTaskOrLegacyOwnership = true)
        assertTrue(mem.hasBareBoolean(MemFlags.FLEET_BUSY))
    }

    @Test
    fun `TIHCombatListener deduplicates per generation, marks stale listeners retired, and maps despawn reasons`() {
        val current = TIHCombatListener("fleet_1", "g1|fleet_1|2")
        val duplicate = TIHCombatListener("fleet_1", "g1|fleet_1|2")
        val oldEpoch = TIHCombatListener("fleet_1", "g1|fleet_1|1")
        val (shouldAdd, stale) = TIHCombatListener.planRegistration(listOf(oldEpoch, current, duplicate), "fleet_1", "g1|fleet_1|2")
        assertFalse(shouldAdd)
        assertFalse(current.retired)
        assertTrue(oldEpoch.retired)
        assertTrue(duplicate.retired)
        assertEquals(2, stale.size)

        val (shouldAddFresh, staleAll) = TIHCombatListener.planRegistration(listOf(oldEpoch), "fleet_1", "g1|fleet_1|3")
        assertTrue(shouldAddFresh)
        assertEquals(1, staleAll.size)

        assertEquals(DespawnKind.DESTROYED_BY_BATTLE, TIHCombatListener.mapDespawnReason(FleetDespawnReason.DESTROYED_BY_BATTLE))
        assertEquals(DespawnKind.NO_MEMBERS, TIHCombatListener.mapDespawnReason(FleetDespawnReason.NO_MEMBERS))
        assertEquals(DespawnKind.REACHED_DESTINATION, TIHCombatListener.mapDespawnReason(FleetDespawnReason.REACHED_DESTINATION))
        assertEquals(DespawnKind.NONE, TIHCombatListener.mapDespawnReason(null))
        assertEquals(DespawnKind.OTHER, TIHCombatListener.mapDespawnReason(FleetDespawnReason.PLAYER_FAR_AWAY))
    }

    @Test
    fun `TIHCombatListener, TrackedFleetMeta and CombatIncidentLedger round-trip cleanly via XStream`() {
        val xs = XStream()
        val listener = TIHCombatListener("fleet_1", "g1|fleet_1|2", retired = false)
        val listenerCopy = xs.fromXML(xs.toXML(listener)) as TIHCombatListener
        assertEquals("fleet_1", listenerCopy.fleetId)
        assertEquals("g1|fleet_1|2", listenerCopy.carrierEpoch)
        assertFalse(listenerCopy.retired)

        val meta = TrackedFleetMeta("fleet_1", "g1", "g1|fleet_1|2", unshieldedContract = true, lastKnownSystemId = "sys_a")
        meta.lastSeenCargo["COMMODITY:food"] = 120f
        val metaCopy = xs.fromXML(xs.toXML(meta)) as TrackedFleetMeta
        assertTrue(metaCopy.unshieldedContract)
        assertEquals("sys_a", metaCopy.lastKnownSystemId)
        assertEquals(120f, metaCopy.lastSeenCargo["COMMODITY:food"] ?: 0f, 1e-4f)

        val ledger = CombatIncidentLedger()
        val inc = ledger.recordDespawn("fleet_1", "g1", "g1|fleet_1|2", 10L, DespawnKind.DESTROYED_BY_BATTLE)
        ledger.claimWriteOff(inc.incidentId, "proc:1:ship:m1")
        ledger.recordReceipt(CombatLossReceipt(inc.incidentId, "proc:1:ship:m1", "proc:1", "m1", 1f, 0L, 10L, isShip = true))
        val ledgerCopy = xs.fromXML(xs.toXML(ledger)) as CombatIncidentLedger
        assertTrue(ledgerCopy.hasApplied(inc.incidentId, "proc:1:ship:m1"))
        assertEquals(1, ledgerCopy.lossReceipts.size)
        assertTrue(ledgerCopy.lossReceipts.single().isShip)
    }

    @Test
    fun `Tow ownership record and DispatchRecord courier escort fields default safely`() {
        assertTrue(TowedShips.canClaim(null, null, "ord_1"))
        assertFalse(TowedShips.canClaim("ord_1", TowDisposition.TOWED, "ord_2"))
        assertTrue(TowedShips.canClaim("ord_1", TowDisposition.LOST, "ord_2"))

        val record = DispatchRecord("d1", 100L)
        assertFalse(record.unshieldedContract)
        assertEquals(0, record.escortFP)
        assertEquals(0f, record.escortFeePaid, 1e-4f)
    }
}
