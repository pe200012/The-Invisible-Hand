package theinvisiblehand.core.logistics

import theinvisiblehand.core.time.isRecordedTime
import kotlin.math.roundToLong

object HandoverRules {
    /**
     * Remote player-handover dispatch fee:
     * `min(0.35 * B, 0.08 * B + 0.004 * B * max(0, d - 5)) * handoverFeeMult`
     * where `B` is the mode's base resupply cost (150k normal / 225k Extended) and `d` is the distance in ly
     * from the carrier to the confirmed rendezvous at booking time. Free only when [isLocal] is true
     * (same non-empty star system or physical hyperspace contact).
     */
    fun handoverFee(
        baseResupplyCost: Float,
        distanceLy: Float,
        isLocal: Boolean,
        handoverFeeMult: Float,
    ): Long {
        if (isLocal) return 0L
        if (!baseResupplyCost.isFinite() || baseResupplyCost <= 0f) return 0L
        val mult = if (handoverFeeMult.isFinite() && handoverFeeMult > 0f) handoverFeeMult.toDouble() else 0.0
        if (mult <= 0.0) return 0L
        val b = baseResupplyCost.toDouble()
        val d = if (distanceLy.isFinite() && distanceLy > 0f) distanceLy.toDouble() else 0.0
        val raw = minOf(0.35 * b, 0.08 * b + 0.004 * b * maxOf(0.0, d - 5.0))
        return (raw * mult).roundToLong()
    }

    /** Additional fee when the rendezvous system changes; never double-charges partial handovers. */
    fun handoverFeeDelta(alreadyPaid: Long, newTotalFee: Long): Long =
        maxOf(0L, newTotalFee - maxOf(0L, alreadyPaid))

    /** Maximum pursuit window in days before an uncompleted intercept returns to storage. */
    fun pursuitWindowDays(estimatedDays: Float): Float {
        val est = if (estimatedDays.isFinite() && estimatedDays > 0f) estimatedDays else 0f
        return maxOf(14f, est * 2.5f + 7f)
    }

    /** Fixed follow window once the carrier physically meets the player. */
    fun followWindowDays(extendedMode: Boolean, normalDays: Float, extendedDays: Float): Float {
        val raw = if (extendedMode) extendedDays else normalDays
        return if (raw.isFinite() && raw > 0f) raw else if (extendedMode) 3f else 7f
    }

    fun daysRemaining(now: Long, deadline: Long): Float? =
        if (isRecordedTime(deadline)) (deadline - now).coerceAtLeast(0L).toFloat() / CommDelayRules.MS_PER_DAY else null

    /** Locks [pursuitDeadlineAt] once on departure; reloading or retrying never extends it. */
    fun lockPursuitDeadline(existingDeadlineAt: Long, now: Long, estimatedDays: Float): Long {
        if (isRecordedTime(existingDeadlineAt)) return existingDeadlineAt
        return now + (pursuitWindowDays(estimatedDays).toDouble() * CommDelayRules.MS_PER_DAY).roundToLong()
    }

    /**
     * Locks `(followStartedAt, followDeadlineAt)` on first physical rendezvous.
     * Partial handovers and save/load cycles keep the original timestamps unchanged.
     */
    fun lockFollowWindow(existingStartedAt: Long, existingDeadlineAt: Long, now: Long, followDays: Float): Pair<Long, Long> {
        if (isRecordedTime(existingDeadlineAt)) return existingStartedAt to existingDeadlineAt
        val safeDays = if (followDays.isFinite() && followDays > 0f) followDays.toDouble() else 1.0
        val deadline = now + (safeDays * CommDelayRules.MS_PER_DAY).roundToLong()
        return now to deadline
    }

    /** Deterministic same-frame resolution when checking rendezvous arrival against pursuit expiry (M15). */
    enum class PursuitStep {
        /** Carrier is within meet distance: prioritize entering the follow window over expiry on the same tick. */
        MEET,
        /** Not arrived and pursuit deadline reached: return cargo to storage. */
        EXPIRE,
        /** Still en route to the confirmed rendezvous. */
        CONTINUE,
    }

    fun resolvePursuitStep(arrived: Boolean, now: Long, pursuitDeadlineAt: Long): PursuitStep = when {
        arrived -> PursuitStep.MEET
        isPursuitExpired(now, pursuitDeadlineAt) -> PursuitStep.EXPIRE
        else -> PursuitStep.CONTINUE
    }

    fun isPursuitExpired(now: Long, pursuitDeadlineAt: Long): Boolean =
        isRecordedTime(pursuitDeadlineAt) && now >= pursuitDeadlineAt

    fun isFollowExpired(now: Long, followDeadlineAt: Long): Boolean =
        isRecordedTime(followDeadlineAt) && now >= followDeadlineAt
}
