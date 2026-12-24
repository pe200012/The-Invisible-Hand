package theinvisiblehand.game

import com.fs.starfarer.api.impl.campaign.ids.MemFlags
import com.thoughtworks.xstream.XStream
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import theinvisiblehand.core.combat.CombatOutcome
import theinvisiblehand.core.combat.PendingCombatIncident
import theinvisiblehand.core.dispatch.DispatchRecord
import theinvisiblehand.core.logistics.DutyMode
import theinvisiblehand.core.logistics.FleetDutyRules
import theinvisiblehand.core.time.NEVER
import theinvisiblehand.dispatch.LootDispatchManager
import theinvisiblehand.procurement.ProcurementManager
import theinvisiblehand.transfer.TransferManager

class FixBFixesTest {

    // --- C02: Site handoff short-write rollback, post-commit insurance error, reverse drop & launch rollback ---

    @Test
    fun `C02 executeSiteHandoff rolls back in reverse on short write and keeps cargo committed when insurance throws`() {
        val ops = ArrayList<String>()
        val site = mutableListOf("ore" to 10f, "food" to 20f)
        var siteAlive = true
        var committedStage = "TO_SITE"
        var rollbackCalled = false

        val shortOk = LootDispatchManager.executeSiteHandoff(
            lines = site,
            expectedQuantity = { it.second },
            addLine = { (id, qty) ->
                val actual = if (id == "food") 10f else qty // simulate short write on second line
                ops += "add:$id:$actual"
                actual
            },
            removeAdded = { (id, _), qty -> ops += "undo:$id:$qty" },
            commit = {
                siteAlive = false
                committedStage = "TRAVELING"
            },
            onAfterCommit = { error("must not charge") },
            onRollbackError = { rollbackCalled = true },
            onAfterCommitError = { error("must not happen") },
        )
        assertFalse(shortOk)
        assertTrue(rollbackCalled)
        assertTrue(siteAlive)
        assertEquals("TO_SITE", committedStage)
        assertEquals(listOf("add:ore:10.0", "add:food:10.0", "undo:food:10.0", "undo:ore:10.0"), ops)

        // Post-commit insurance failure must NOT roll back committed cargo or call onRollbackError.
        ops.clear()
        rollbackCalled = false
        var afterCommitErr = false
        val postErrOk = LootDispatchManager.executeSiteHandoff(
            lines = site,
            expectedQuantity = { it.second },
            addLine = { (id, qty) ->
                ops += "add:$id:$qty"
                qty
            },
            removeAdded = { (id, _), qty -> ops += "undo:$id:$qty" },
            commit = {
                siteAlive = false
                committedStage = "TRAVELING"
                ops += "commit"
            },
            onAfterCommit = { throw RuntimeException("insurance boom") },
            onRollbackError = { rollbackCalled = true },
            onAfterCommitError = { afterCommitErr = true },
        )
        assertTrue(postErrOk)
        assertFalse(rollbackCalled)
        assertTrue(afterCommitErr)
        assertFalse(siteAlive)
        assertEquals("TRAVELING", committedStage)
        assertEquals(listOf("add:ore:10.0", "add:food:20.0", "commit"), ops)
    }

    @Test
    fun `C02 executeDropFrom keeps cargo intact on site error and restores cargo on bind error`() {
        var fleetCargo = 100
        var siteExists = false
        var stage = "TRAVELING"

        // Site creation throws -> fleet cargo untouched, stage unchanged.
        val createFail = LootDispatchManager.executeDropFrom<String, Int>(
            createSite = { throw RuntimeException("no entity") },
            removeSite = { siteExists = false },
            takeFromFleet = { error("must not take cargo before site exists") },
            restoreToFleet = { fleetCargo += it.sum() },
            onSiteBound = { _, _ -> stage = "ORPHANED" },
        )
        assertEquals(LootDispatchManager.Companion.DropOutcome.FAILED, createFail)
        assertEquals(100, fleetCargo)
        assertFalse(siteExists)
        assertEquals("TRAVELING", stage)

        // Binding throws after take -> cargo restored and newly created site removed.
        val bindFail = LootDispatchManager.executeDropFrom<String, Int>(
            createSite = { siteExists = true; "site_1" },
            removeSite = { siteExists = false },
            takeFromFleet = { fleetCargo -= 100; listOf(100) },
            restoreToFleet = { fleetCargo += it.sum() },
            onSiteBound = { _, _ -> throw RuntimeException("bind boom") },
        )
        assertEquals(LootDispatchManager.Companion.DropOutcome.FAILED, bindFail)
        assertEquals(100, fleetCargo)
        assertFalse(siteExists)
        assertEquals("TRAVELING", stage)
    }

    @Test
    fun `C02 rollbackLaunchedCarrier despawns courier and restores task group order`() {
        val log = ArrayList<String>()
        LootDispatchManager.rollbackLaunchedCarrier(
            spawnedCourier = true,
            assignedTaskGroup = false,
            retireListener = { log += "retire" },
            releaseFlags = { log += "release" },
            despawnCourier = { log += "despawn" },
            restoreTaskGroup = { log += "restoreTask" },
        )
        assertEquals(listOf("retire", "release", "despawn"), log)

        log.clear()
        LootDispatchManager.rollbackLaunchedCarrier(
            spawnedCourier = false,
            assignedTaskGroup = true,
            retireListener = { log += "retire" },
            releaseFlags = { log += "release" },
            despawnCourier = { log += "despawn" },
            restoreTaskGroup = { log += "restoreTask" },
        )
        assertEquals(listOf("retire", "release", "restoreTask"), log)
    }

    // --- M07: Nex task mutation guard ----------------------------------------------------------

    @Test
    fun `M07 NexBridge mayMutateTask blocks battle, fleeing, frozen and dead entities`() {
        assertTrue(NexBridge.mayMutateTask(alive = true, expired = false, inBattle = false, isFleeing = false, isFrozen = false))
        assertFalse(NexBridge.mayMutateTask(alive = true, expired = false, inBattle = true, isFleeing = false, isFrozen = false))
        assertFalse(NexBridge.mayMutateTask(alive = true, expired = false, inBattle = false, isFleeing = true, isFrozen = false))
        assertFalse(NexBridge.mayMutateTask(alive = true, expired = false, inBattle = false, isFleeing = false, isFrozen = true))
        assertFalse(NexBridge.mayMutateTask(alive = false, expired = false, inBattle = false, isFleeing = false, isFrozen = false))
        assertFalse(NexBridge.mayMutateTask(alive = true, expired = true, inBattle = false, isFleeing = false, isFrozen = false))
    }

    // --- M08: Waiting logistics orders never overwrite active Extended fleet owner -------------

    @Test
    fun `M08 selectActiveOwner excludes WAITING_FOR_GROUP and keeps Extended auto-trade owner`() {
        val trade = CombatReconciler.ActiveFleetInfo(
            fleetId = "f1",
            groupId = "g1",
            carrierEpoch = "g1|f1|5",
            unshielded = true,
            ownerKind = CombatReconciler.OwnerKind.AUTO_TRADE,
            assignmentEpoch = 5,
            holdsCurrentNexTask = true,
        )
        val waitingTransfer = CombatReconciler.ActiveFleetInfo(
            fleetId = "f1",
            groupId = "g1",
            carrierEpoch = null,
            unshielded = false,
            ownerKind = CombatReconciler.OwnerKind.TRANSFER,
            assignmentEpoch = 0,
            holdsCurrentNexTask = false,
            isWaiting = true,
        )
        val picked = CombatReconciler.selectActiveOwner(listOf(trade, waitingTransfer))
        assertEquals(trade, picked)
        assertTrue(picked!!.unshielded)
        assertEquals("g1|f1|5", picked.carrierEpoch)
    }

    // --- M09: REBUILD -> ASSEMBLE pause continuity ---------------------------------------------

    @Test
    fun `M09 shouldStayPausedForRebuild stays paused through follow-up ASSEMBLE only after rebuild`() {
        // Standalone ASSEMBLE (not following REBUILD/RESUPPLY) does not pause.
        assertEquals(false to false, CombatReconciler.shouldStayPausedForRebuild(sawRebuild = false, isRebuildOrResupply = false, isAssemble = true))
        // Entering REBUILD pauses and remembers sawRebuild = true.
        assertEquals(true to true, CombatReconciler.shouldStayPausedForRebuild(sawRebuild = false, isRebuildOrResupply = true, isAssemble = false))
        // Follow-up ASSEMBLE stays paused with sawRebuild = true.
        assertEquals(true to true, CombatReconciler.shouldStayPausedForRebuild(sawRebuild = true, isRebuildOrResupply = false, isAssemble = true))
        // Once ASSEMBLE finishes, pause lifts so token can be restored.
        assertEquals(false to false, CombatReconciler.shouldStayPausedForRebuild(sawRebuild = true, isRebuildOrResupply = false, isAssemble = false))
    }

    // --- M12: Custody deletion guard -----------------------------------------------------------

    @Test
    fun `M12 mayDeleteOrder refuses deletion while towed ships or cargo remain`() {
        assertTrue(ProcurementManager.mayDeleteOrder(0f, 0))
        assertFalse(ProcurementManager.mayDeleteOrder(1f, 0))
        assertFalse(ProcurementManager.mayDeleteOrder(0f, 1))

        assertTrue(TransferManager.mayDeleteOrder(0f, 0))
        assertFalse(TransferManager.mayDeleteOrder(5f, 0))
        assertFalse(TransferManager.mayDeleteOrder(0f, 2))
    }

    // --- m02: External mod FLEET_BUSY survives normal reconcile and release --------------------

    private class FakeFlagMemory : FleetDutyPolicy.FlagMemory {
        val reasons = HashMap<String, MutableSet<String>>()
        val bareBooleans = HashMap<String, Boolean>()

        override fun setWithReason(flag: String, reason: String, value: Boolean, expireDays: Float) {
            val set = reasons.getOrPut(flag) { LinkedHashSet() }
            if (value) set += reason else set -= reason
            if (set.isEmpty()) reasons.remove(flag)
            // Mirror Starsector Misc.setFlagWithReason storing a Boolean root key alongside reason keys.
            if (value) bareBooleans[flag] = true
        }

        override fun hasReason(flag: String, reason: String): Boolean = reasons[flag]?.contains(reason) == true
        override fun isTrue(flag: String): Boolean = !reasons[flag].isNullOrEmpty() || bareBooleans[flag] == true
        override fun unsetBare(flag: String) {
            bareBooleans.remove(flag)
            reasons.remove(flag)
        }
        override fun hasBareBoolean(flag: String): Boolean = flag in bareBooleans
    }

    @Test
    fun `m02 normal reconcile and release never wipe external mod FLEET_BUSY reason`() {
        val mem = FakeFlagMemory()
        mem.setWithReason(MemFlags.FLEET_BUSY, "external_mod_patrol", true, 5f)
        // Even when our own normal safety reason matches LEGACY_SAFETY_REASON, external FLEET_BUSY must survive.
        FleetDutyPolicy.reconcileMemory(mem, DutyMode.SHIELDED, holdsOurTask = true, clearLegacyBareBusy = false)
        assertTrue(mem.hasReason(MemFlags.FLEET_BUSY, "external_mod_patrol"))
        FleetDutyPolicy.releaseMemory(mem, hasOurTaskOrLegacyOwnership = true, clearLegacyBareBusy = false)
        assertTrue(mem.hasReason(MemFlags.FLEET_BUSY, "external_mod_patrol"))
        assertFalse(mem.hasReason(MemFlags.FLEET_BUSY, FleetDutyRules.DUTY_REASON))
    }

    // --- Persistence round-trip for new Fix B fields -------------------------------------------

    @Test
    fun `Fix B persisted fields default cleanly on legacy XML and round-trip`() {
        val xs = XStream()
        val oldDispatch = xs.fromXML("<theinvisiblehand.core.dispatch.DispatchRecord><id>d</id><requestedAt>1</requestedAt></theinvisiblehand.core.dispatch.DispatchRecord>") as DispatchRecord
        assertFalse(oldDispatch.hasSiteHyper)
        assertEquals(0f, oldDispatch.siteHyperX, 1e-4f)
        assertEquals(0f, oldDispatch.siteHyperY, 1e-4f)
        assertEquals(0f, oldDispatch.storeFreightPaid, 1e-4f)

        val oldMeta = xs.fromXML("<theinvisiblehand.game.TrackedFleetMeta><fleetId>f</fleetId><unshieldedContract>true</unshieldedContract></theinvisiblehand.game.TrackedFleetMeta>") as TrackedFleetMeta
        assertFalse(oldMeta.inNexRebuild)
        assertTrue(oldMeta.lastExpectedGoods.isEmpty())
        assertNull(oldMeta.pendingRetreatPortId)

        val oldInc = xs.fromXML("<theinvisiblehand.core.combat.PendingCombatIncident><incidentId>i</incidentId><fleetId>f</fleetId><createdAt>1</createdAt></theinvisiblehand.core.combat.PendingCombatIncident>") as PendingCombatIncident
        assertEquals(NEVER, oldInc.emptyMembersObservedAt)
        assertEquals(0, oldInc.emptyMembersTicks)
        assertEquals(CombatOutcome.NONE, oldInc.outcome)
    }
}
