package theinvisiblehand.game

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.CampaignFleetAPI
import com.fs.starfarer.api.campaign.rules.MemoryAPI
import com.fs.starfarer.api.impl.campaign.ids.MemFlags
import com.fs.starfarer.api.util.Misc
import theinvisiblehand.core.logistics.DutyMode
import theinvisiblehand.core.logistics.FleetDutyRules

/**
 * Single authority reconciling memory flags and order-overwrite permissions across all four managers
 * and [theinvisiblehand.migration.SaveMigrationV1].
 *
 * - Never calls global `clearFlag` on protection keys; only revokes our own reasons so external mod
 *   protections stay untouched.
 * - Never mutates faction, AI, or `MEMORY_KEY_WAR_FLEET`.
 * - Never registers a `0.1`-day `forceTargetReEval()` script.
 */
object FleetDutyPolicy {
    private val log = Global.getLogger(FleetDutyPolicy::class.java)

    val SAFETY_FLAGS = listOf(
        MemFlags.MEMORY_KEY_MAKE_NON_HOSTILE,
        MemFlags.FLEET_IGNORES_OTHER_FLEETS,
        MemFlags.FLEET_IGNORED_BY_OTHER_FLEETS,
    )

    private val externalProtectionLogged = HashSet<String>()

    /** Minimal memory adapter allowing pure unit tests to verify reason-scoped reconciliation. */
    internal interface FlagMemory {
        fun setWithReason(flag: String, reason: String, value: Boolean, expireDays: Float)
        fun hasReason(flag: String, reason: String): Boolean
        fun isTrue(flag: String): Boolean
        fun unsetBare(flag: String)
        fun hasBareBoolean(flag: String): Boolean
    }

    private class MemoryAdapter(private val mem: MemoryAPI) : FlagMemory {
        override fun setWithReason(flag: String, reason: String, value: Boolean, expireDays: Float) {
            Misc.setFlagWithReason(mem, flag, reason, value, expireDays)
        }

        override fun hasReason(flag: String, reason: String): Boolean = Misc.flagHasReason(mem, flag, reason)

        override fun isTrue(flag: String): Boolean = mem.getBoolean(flag)

        override fun unsetBare(flag: String) {
            mem.unset(flag)
        }

        override fun hasBareBoolean(flag: String): Boolean = mem.contains(flag) && mem.get(flag) is Boolean
    }

    /** True when managers are allowed to write assignments on [fleet] (never while fleeing or in battle). */
    fun canModifyAssignments(fleet: CampaignFleetAPI?): Boolean {
        if (fleet == null) return false
        return FleetDutyRules.mayOverwriteOrders(
            isFleeing = fleet.ai?.isFleeing == true,
            inBattle = fleet.battle != null,
        )
    }

    /** Reconciles flags on [fleet] according to its contract [mode]. */
    fun reconcile(
        fleet: CampaignFleetAPI,
        mode: DutyMode,
        reasonOwner: String = FleetDutyRules.DUTY_REASON,
        holdsOurTask: Boolean = true,
        clearLegacyBareBusy: Boolean = false,
    ) {
        val adapter = MemoryAdapter(fleet.memoryWithoutUpdate)
        val externalKept = reconcileMemory(adapter, mode, reasonOwner, holdsOurTask, clearLegacyBareBusy)
        if (externalKept.isNotEmpty() && externalProtectionLogged.add("${fleet.id}:${externalKept.joinToString(",")}")) {
            log.info("Preserved external protection flag(s) on ${fleet.name}[${fleet.id}]: $externalKept")
        }
    }

    /** Releases only our own reasons on [fleet]; respects all third-party flags and reasons. */
    fun release(
        fleet: CampaignFleetAPI,
        hasOurTaskOrLegacyOwnership: Boolean = true,
        reasonOwner: String = FleetDutyRules.DUTY_REASON,
        clearLegacyBareBusy: Boolean = false,
    ) {
        val adapter = MemoryAdapter(fleet.memoryWithoutUpdate)
        releaseMemory(adapter, hasOurTaskOrLegacyOwnership, reasonOwner, clearLegacyBareBusy)
        externalProtectionLogged.removeAll { it.startsWith("${fleet.id}:") }
    }

    internal fun reconcileMemory(
        mem: FlagMemory,
        mode: DutyMode,
        reasonOwner: String = FleetDutyRules.DUTY_REASON,
        holdsOurTask: Boolean = true,
        clearLegacyBareBusy: Boolean = false,
    ): List<String> {
        val plan = FleetDutyRules.planFlags(mode)
        val hasLegacy = SAFETY_FLAGS.any { mem.hasReason(it, FleetDutyRules.LEGACY_SAFETY_REASON) }
        val externalKept = ArrayList<String>()

        if (plan.setSafetyFlags) {
            for (flag in SAFETY_FLAGS) {
                mem.setWithReason(flag, FleetDutyRules.SAFETY_REASON, true, -1f)
            }
            mem.setWithReason(MemFlags.MEMORY_KEY_FLEET_DO_NOT_GET_SIDETRACKED, FleetDutyRules.DUTY_REASON, false, 0f)
        }
        if (plan.revokeSafetyFlags) {
            for (flag in SAFETY_FLAGS) {
                mem.setWithReason(flag, FleetDutyRules.LEGACY_SAFETY_REASON, false, 0f)
                mem.setWithReason(flag, FleetDutyRules.DUTY_REASON, false, 0f)
                if (reasonOwner != FleetDutyRules.DUTY_REASON && reasonOwner != FleetDutyRules.LEGACY_SAFETY_REASON) {
                    mem.setWithReason(flag, reasonOwner, false, 0f)
                }
                if (mem.isTrue(flag)) externalKept += flag
            }
        }
        if (plan.setDoNotGetSidetracked) {
            mem.setWithReason(
                MemFlags.MEMORY_KEY_FLEET_DO_NOT_GET_SIDETRACKED,
                FleetDutyRules.DUTY_REASON,
                true,
                FleetDutyRules.DO_NOT_SIDETRACK_DAYS,
            )
        }
        if (FleetDutyRules.mayClearLegacyBareBusy(hasLegacy, holdsOurTask, isLegacyMigration = clearLegacyBareBusy) &&
            mem.hasBareBoolean(MemFlags.FLEET_BUSY) &&
            !mem.hasReason(MemFlags.FLEET_BUSY, reasonOwner) &&
            !mem.hasReason(MemFlags.FLEET_BUSY, FleetDutyRules.DUTY_REASON)
        ) {
            mem.unsetBare(MemFlags.FLEET_BUSY)
        }
        if (plan.setBusyLease) {
            mem.setWithReason(MemFlags.FLEET_BUSY, reasonOwner, true, FleetDutyRules.BUSY_LEASE_DAYS)
        }
        if (plan.setNoMilitaryResponse) {
            mem.setWithReason(MemFlags.FLEET_NO_MILITARY_RESPONSE, reasonOwner, true, FleetDutyRules.NO_MIL_RESPONSE_DAYS)
        }
        return externalKept
    }

    internal fun releaseMemory(
        mem: FlagMemory,
        hasOurTaskOrLegacyOwnership: Boolean = true,
        reasonOwner: String = FleetDutyRules.DUTY_REASON,
        clearLegacyBareBusy: Boolean = false,
    ) {
        val hasLegacy = SAFETY_FLAGS.any { mem.hasReason(it, FleetDutyRules.LEGACY_SAFETY_REASON) }
        for (flag in SAFETY_FLAGS) {
            mem.setWithReason(flag, FleetDutyRules.LEGACY_SAFETY_REASON, false, 0f)
            mem.setWithReason(flag, FleetDutyRules.DUTY_REASON, false, 0f)
            if (reasonOwner != FleetDutyRules.DUTY_REASON && reasonOwner != FleetDutyRules.LEGACY_SAFETY_REASON) {
                mem.setWithReason(flag, reasonOwner, false, 0f)
            }
        }
        mem.setWithReason(MemFlags.MEMORY_KEY_FLEET_DO_NOT_GET_SIDETRACKED, FleetDutyRules.DUTY_REASON, false, 0f)
        mem.setWithReason(MemFlags.FLEET_BUSY, FleetDutyRules.DUTY_REASON, false, 0f)
        mem.setWithReason(MemFlags.FLEET_NO_MILITARY_RESPONSE, FleetDutyRules.DUTY_REASON, false, 0f)
        if (reasonOwner != FleetDutyRules.DUTY_REASON) {
            mem.setWithReason(MemFlags.FLEET_BUSY, reasonOwner, false, 0f)
            mem.setWithReason(MemFlags.FLEET_NO_MILITARY_RESPONSE, reasonOwner, false, 0f)
        }
        if (FleetDutyRules.mayClearLegacyBareBusy(hasLegacy, hasOurTaskOrLegacyOwnership, isLegacyMigration = clearLegacyBareBusy) &&
            mem.hasBareBoolean(MemFlags.FLEET_BUSY)
        ) {
            mem.unsetBare(MemFlags.FLEET_BUSY)
        }
    }

    fun resetLogs() {
        externalProtectionLogged.clear()
    }
}
