package theinvisiblehand.core.logistics

/**
 * Contract duty mode controlling whether a managed fleet carries the mod's three combat-avoidance flags.
 * Normal mode and legacy pre-switch / insured contracts stay [SHIELDED]; new Extended Mode contracts run [UNSHIELDED].
 */
enum class DutyMode {
    SHIELDED,
    UNSHIELDED,
}

/** Reconciled flag operations to apply to one fleet's memory without wiping external mod reasons. */
data class DutyFlagAction(
    val setSafetyFlags: Boolean,
    val revokeSafetyFlags: Boolean,
    val setDoNotGetSidetracked: Boolean,
    val setBusyLease: Boolean,
    val setNoMilitaryResponse: Boolean,
)

/** Simplified hard pre-flight blocker (no 1.25H fleet-density estimation or port inspection rolls). */
enum class PreFlightBlock {
    NOT_TRADEABLE,
    BLOCKADED,
    IN_BATTLE,
    FLEEING,
    INSUFFICIENT_CAPACITY,
}

/** Post-battle retreat/repair trigger when a surviving fleet should stand down at a safe friendly port. */
enum class RetreatReason {
    INSUFFICIENT_CAPACITY,
    LOW_HULL,
    LOW_CR,
}

/** Lightweight post-battle health and hold snapshot evaluated for automatic retreat/repair. */
data class FleetHealthSnapshot(
    val averageHullFraction: Float,
    val avgCombatCrRatio: Float,
    val remainingCargoCapacity: Float,
    val remainingFuelCapacity: Float,
    val remainingPersonnelCapacity: Float,
    val neededCargo: Float,
    val neededFuel: Float,
    val neededPersonnel: Float,
)

/** Pure rules shared by the game layer's FleetDutyPolicy and CombatReconciler. */
object FleetDutyRules {
    const val LEGACY_SAFETY_REASON = "tih_auto_trade_safety"
    const val SAFETY_REASON = "tih_auto_trade_safety"
    const val DUTY_REASON = "tih_logistics_order"

    /** Short lease duration renewed independently of `Economy.busy()` so abandoned fleets never stay permanently busy. */
    const val BUSY_LEASE_DAYS = 1.5f
    const val DO_NOT_SIDETRACK_DAYS = 1.5f
    const val NO_MIL_RESPONSE_DAYS = 1.5f

    const val RETREAT_HULL_THRESHOLD = 0.60f
    const val RETREAT_CR_RATIO_THRESHOLD = 0.50f
    const val CAPACITY_EPSILON = 0.01f

    /**
     * Resolves whether a contract runs unshielded.
     * Existing insured contracts (`insurancePaid > 0`) or shielded legs already underway finish safely
     * before switching modes.
     */
    fun contractUnshielded(
        extendedMode: Boolean,
        insurancePaid: Long,
        existingUnshielded: Boolean,
        hasActiveProtectedLeg: Boolean,
    ): Boolean {
        if (insurancePaid > 0L) return false
        // The contract is fixed at loading, including a zero-premium or unshielded leg.
        return if (hasActiveProtectedLeg) existingUnshielded else extendedMode
    }

    /** Four managers never overwrite assignments while a fleet is fleeing or actively engaged in battle. */
    fun mayOverwriteOrders(isFleeing: Boolean, inBattle: Boolean): Boolean = !isFleeing && !inBattle

    fun planFlags(mode: DutyMode): DutyFlagAction = when (mode) {
        DutyMode.SHIELDED -> DutyFlagAction(
            setSafetyFlags = true,
            revokeSafetyFlags = false,
            setDoNotGetSidetracked = false,
            setBusyLease = true,
            setNoMilitaryResponse = true,
        )
        DutyMode.UNSHIELDED -> DutyFlagAction(
            setSafetyFlags = false,
            revokeSafetyFlags = true,
            setDoNotGetSidetracked = true,
            setBusyLease = true,
            setNoMilitaryResponse = true,
        )
    }

    /**
     * Only clears a legacy bare `FLEET_BUSY` boolean during explicit one-time legacy save migration
     * corroborated by our own legacy safety reason and active task ownership, so third-party mods'
     * reason-scoped `FLEET_BUSY` flags (which also store a Boolean root value) are never wiped.
     */
    fun mayClearLegacyBareBusy(
        hasLegacyReason: Boolean,
        holdsOurTask: Boolean,
        isLegacyMigration: Boolean = false,
    ): Boolean = isLegacyMigration && hasLegacyReason && holdsOurTask

    fun preFlightBlock(
        tradeable: Boolean,
        blockaded: Boolean,
        inBattle: Boolean,
        isFleeing: Boolean,
        canFit: Boolean,
    ): PreFlightBlock? = when {
        inBattle -> PreFlightBlock.IN_BATTLE
        isFleeing -> PreFlightBlock.FLEEING
        !tradeable -> PreFlightBlock.NOT_TRADEABLE
        blockaded -> PreFlightBlock.BLOCKADED
        !canFit -> PreFlightBlock.INSUFFICIENT_CAPACITY
        else -> null
    }

    fun needsRetreatAndRepair(health: FleetHealthSnapshot): RetreatReason? = when {
        health.neededCargo > health.remainingCargoCapacity + CAPACITY_EPSILON ||
            health.neededFuel > health.remainingFuelCapacity + CAPACITY_EPSILON ||
            health.neededPersonnel > health.remainingPersonnelCapacity + CAPACITY_EPSILON ->
            RetreatReason.INSUFFICIENT_CAPACITY
        health.averageHullFraction < RETREAT_HULL_THRESHOLD -> RetreatReason.LOW_HULL
        health.avgCombatCrRatio < RETREAT_CR_RATIO_THRESHOLD -> RetreatReason.LOW_CR
        else -> null
    }
}
