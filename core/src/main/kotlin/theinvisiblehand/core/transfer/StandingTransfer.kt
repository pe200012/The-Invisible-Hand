package theinvisiblehand.core.transfer

import theinvisiblehand.core.time.GameClock
import theinvisiblehand.core.time.NEVER
import theinvisiblehand.core.dispatch.CargoKey
import theinvisiblehand.core.dispatch.CargoKind
import theinvisiblehand.core.dispatch.CargoRoom
import java.io.Serializable
import kotlin.math.floor

// Classes in this file are written into saves; PersistenceContractTest guards them.

enum class StandingKind {
    /** Moves the picked goods, or everything, from each source into the destination storage. */
    GATHER,

    /** Sells what each source holds beyond the amounts kept there, at the best buyer of each run. */
    CLEAR,

    /** Brings the destination storage up to the picked amounts, taken from the sources. */
    TOP_UP,
}

enum class StandingSchedule(val days: Float) {
    EVERY_14_DAYS(14f),
    EVERY_30_DAYS(30f),
    EVERY_90_DAYS(90f),

    /** Looked at daily; a cycle starts once it would fill half of the group's free room. */
    WHEN_HALF_FULL(1f),

    /** Once a month, on the second day: the month's custom production reaches the gathering point at its turn. */
    AFTER_PRODUCTION(0f),
}

/** Why a standing transfer stopped starting runs until the player resumes it. */
enum class StandingPause {
    /** Paused by the player. */
    PLAYER,
    GROUP_GONE,
    SOURCE_GONE,
    DESTINATION_GONE,

    /** A run ended early: the player gave the group other orders, or it could not go on. */
    RUN_STOPPED,
}

/** Goods of one kind a standing transfer names: the kinds to gather, the amounts to keep, or the levels to reach. */
class StandingLine(val kind: CargoKind, val id: String, val data: String?, val name: String, val amount: Float) : Serializable {
    val key: CargoKey get() = CargoKey(kind, id, data)

    companion object {
        private const val serialVersionUID = 1L
    }
}

/**
 * A transfer one task group repeats on a schedule. Each cycle visits the sources in turn, one transfer run
 * each, as far as a source has something to move; [plan] says what.
 */
class StandingTransfer(
    val id: String,
    val fleetId: String,
    val kind: StandingKind,
    val createdAt: Long,
    sources: List<String>,
    /** The storage gathered into or topped up; null for [StandingKind.CLEAR]. */
    destinationMarketId: String?,
    lines: List<StandingLine>,
) : Serializable {
    var sources: MutableList<String> = ArrayList(sources)

    var destinationMarketId: String? = destinationMarketId

    /** [StandingKind.GATHER]: the kinds to move; every kind when [everything]. CLEAR: what to keep. TOP_UP: the levels to reach. */
    var lines: MutableList<StandingLine> = ArrayList(lines)

    /** [StandingKind.GATHER] takes every kind of goods, [lines] aside. */
    var everything: Boolean = false

    /** [StandingKind.GATHER] also takes the ships stored at the sources. */
    var ships: Boolean = false

    /** [StandingKind.TOP_UP] fills the stockpile of the colony at [destinationMarketId] instead of its storage. */
    var intoStockpile: Boolean = false

    /**
     * For [StandingKind.TOP_UP]: fraction of each line's target level at or below which restocking triggers (s, S).
     * Defaults to 1f so older saves without this field preserve their existing behavior.
     */
    var reorderRatio: Float = 1f

    var schedule: StandingSchedule = StandingSchedule.EVERY_30_DAYS

    var pause: StandingPause? = null

    /** The run under way; null between runs. */
    var runOrderId: String? = null

    /** Sources still to visit in the current cycle; empty between cycles. */
    var cycleSources: MutableList<String> = ArrayList()

    /** When the last cycle started, and its month as cycle × 12 + month. */
    var lastCycleAt: Long = NEVER
    var lastCycleMonth: Int = -1

    /** Set by "Run now": the next cycle starts at once, whatever the schedule says. */
    var runNow: Boolean = false

    var runs: Int = 0
    var unitsMoved: Int = 0
    var shipsMoved: Int = 0
    var unitsSold: Int = 0
    var revenue: Float = 0f
    var towFees: Float = 0f
    var lastRunAt: Long = NEVER

    val paused: Boolean get() = pause != null

    fun inCycle(): Boolean = cycleSources.isNotEmpty() || runOrderId != null

    /** True when a new cycle may start: [month] is cycle × 12 + month and [day] the day of the month. */
    fun isDue(clock: GameClock, month: Int, day: Int): Boolean = when {
        runNow -> true
        schedule == StandingSchedule.AFTER_PRODUCTION -> month != lastCycleMonth && day >= PRODUCTION_DAY
        lastCycleAt == NEVER -> true
        else -> clock.daysSince(lastCycleAt) >= schedule.days
    }

    /** Starts a cycle over [visit], the sources with something to move now. */
    fun startCycle(now: Long, month: Int, visit: List<String>) {
        cycleSources = ArrayList(visit)
        lastCycleAt = now
        lastCycleMonth = month
        runNow = false
    }

    /** A due check found nothing to move: the cycle counts as done. */
    fun skipCycle(now: Long, month: Int) = startCycle(now, month, emptyList())

    /** The cycle's next source, taken off the list. */
    fun nextSource(): String? = if (cycleSources.isEmpty()) null else cycleSources.removeAt(0)

    /** Ends the cycle early: the remaining sources wait for the next one. */
    fun endCycle() {
        cycleSources.clear()
    }

    /**
     * What a run from a source holding [stock] moves, in whole units. [destination] is what the destination
     * storage holds, for TOP_UP; [sellable] tells CLEAR which goods a market may buy.
     * [ignoreThreshold] lets a multi-source TOP_UP continuation keep topping up to the target level once triggered.
     */
    fun plan(
        stock: Map<CargoKey, Float>,
        destination: Map<CargoKey, Float>,
        sellable: (CargoKey) -> Boolean,
    ): Map<CargoKey, Float> = plan(stock, destination, ignoreThreshold = false, sellable = sellable)

    fun plan(
        stock: Map<CargoKey, Float>,
        destination: Map<CargoKey, Float>,
        ignoreThreshold: Boolean,
        sellable: (CargoKey) -> Boolean,
    ): Map<CargoKey, Float> {
        val out = LinkedHashMap<CargoKey, Float>()
        fun put(key: CargoKey, amount: Float) {
            val whole = floor(amount + ROUNDING)
            if (whole >= 1f) out[key] = whole
        }
        when (kind) {
            StandingKind.GATHER -> {
                val picked = lines.map { it.key }.toSet()
                for ((key, held) in stock) if (everything || key in picked) put(key, held)
            }
            StandingKind.CLEAR -> {
                val keep = lines.associate { it.key to it.amount }
                for ((key, held) in stock) if (sellable(key)) put(key, held - (keep[key] ?: 0f))
            }
            StandingKind.TOP_UP -> {
                val ratio = normalizedReorderRatio()
                for (line in lines) {
                    val held = destination[line.key] ?: 0f
                    val trigger = line.amount * ratio
                    if (ignoreThreshold || held <= trigger + ROUNDING) {
                        val missing = line.amount - held
                        put(line.key, minOf(missing, stock[line.key] ?: 0f))
                    }
                }
            }
        }
        return out
    }

    /** Whole-unit TOP_UP shortages across the destination right now for lines at or below their reorder trigger. */
    fun topUpNeed(destination: Map<CargoKey, Float>): Map<CargoKey, Float> {
        if (kind != StandingKind.TOP_UP) return emptyMap()
        val ratio = normalizedReorderRatio()
        val out = LinkedHashMap<CargoKey, Float>()
        for (line in lines) {
            val held = destination[line.key] ?: 0f
            val trigger = line.amount * ratio
            if (held <= trigger + ROUNDING) {
                val whole = floor((line.amount - held) + ROUNDING)
                if (whole >= 1f) out[line.key] = whole
            }
        }
        return out
    }

    private fun normalizedReorderRatio(): Float =
        if (reorderRatio <= 0f || reorderRatio > 1f || reorderRatio.isNaN()) 1f else reorderRatio

    /** Books a finished run; one that moved and sold nothing, such as a run called off on the way, is not counted. */
    fun record(now: Long, moved: Int, ships: Int, sold: Int, revenue: Float, towFee: Float) {
        if (moved + ships + sold > 0) runs++
        unitsMoved += moved
        shipsMoved += ships
        unitsSold += sold
        this.revenue += revenue
        towFees += towFee
        lastRunAt = now
    }

    @Suppress("SENSELESS_COMPARISON")
    private fun readResolve(): Any {
        if (sources == null) sources = ArrayList()
        if (lines == null) lines = ArrayList()
        if (cycleSources == null) cycleSources = ArrayList()
        if (schedule == null) schedule = StandingSchedule.EVERY_30_DAYS
        if (reorderRatio <= 0f || reorderRatio > 1f || reorderRatio.isNaN()) reorderRatio = 1f
        return this
    }

    companion object {
        private const val serialVersionUID = 1L

        /** The share of the free room a run must fill to start a [StandingSchedule.WHEN_HALF_FULL] cycle. */
        const val HALF = 0.5f

        /** The day of the month after production lands at the gathering point. */
        const val PRODUCTION_DAY = 2

        private const val ROUNDING = 1e-3f

        /** How full [load] makes [room], by the fullest of hold, tanks and berths. */
        fun fill(load: CargoRoom, room: CargoRoom): Float {
            fun part(used: Float, free: Float) = if (used <= 0f) 0f else if (free <= 0f) Float.MAX_VALUE else used / free
            return maxOf(part(load.cargo, room.cargo), part(load.fuel, room.fuel), part(load.personnel, room.personnel))
        }
    }
}
