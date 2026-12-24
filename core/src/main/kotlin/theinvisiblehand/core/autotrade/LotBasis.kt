package theinvisiblehand.core.autotrade

import java.io.Serializable
import java.math.BigInteger
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/**
 * How an open auto-trade cargo lot was funded.
 * Persisted; append new values only at the end.
 */
enum class FundingKind {
    /** Bought from player credits up front; sale refunds min(C, R) and books max(R - C, 0) monthly. */
    PREPAID_MONTHLY,

    /** Migrated legacy cargo bought on account (costOnAccount == true); not prepaid, net books monthly. */
    LEGACY_ACCOUNT,

    /** Migrated legacy cargo already paid in cash (costOnAccount == false); full proceeds return to wallet. */
    LEGACY_CASH,
}

/**
 * Persistent cost basis for one commodity purchased by auto-trade, stored independently from [PlannedLeg]
 * so pausing, stopping or task-group reassignment cannot wipe out cost basis and wash cargo as free loot.
 */
class LotBasis(
    val orderId: String,
    val legSerial: Long,
    val receiptId: String,
    val commodityId: String,
    val qtyOriginal: Int,
    val costOriginal: Long,
    qtyOpen: Int = qtyOriginal,
    costOpen: Long = costOriginal,
    val fundingKind: FundingKind,
    val carrierEpoch: String? = null,
    val fleetId: String = "",
    val groupId: String? = null,
    /** Persistent per-lot unique id assigned by [LotLedger] (backfilled on readResolve for older saves). */
    var lotSeq: Long = 0L,
) : Serializable {

    var qtyOpen: Int = qtyOpen
        private set

    var costOpen: Long = costOpen
        private set

    val isClosed: Boolean get() = qtyOpen <= 0

    /**
     * Consumes up to [quantity] units using exact cumulative-ratio rounding so the sum of partial
     * allocations always equals [costOriginal] with zero drift.
     */
    fun consume(quantity: Int): LotConsumption {
        if (quantity <= 0 || qtyOpen <= 0) return LotConsumption(this, 0, 0L)
        val taken = min(quantity, qtyOpen)
        val allocated = if (taken >= qtyOpen) {
            costOpen
        } else {
            val remainingAfter = qtyOpen - taken
            val targetCostAfter = roundedRatio(costOriginal, remainingAfter, qtyOriginal).coerceIn(0L, costOpen)
            (costOpen - targetCostAfter).coerceIn(0L, costOpen)
        }
        qtyOpen -= taken
        costOpen = (costOpen - allocated).coerceAtLeast(0L)
        return LotConsumption(this, taken, allocated)
    }

    /** Restores exact open quantity/cost during an atomic commit rollback. */
    internal fun restoreOpen(quantity: Int, cost: Long) {
        qtyOpen = quantity.coerceIn(0, qtyOriginal)
        costOpen = cost.coerceIn(0L, costOriginal)
    }

    /** Matches legacy saves missing newer optional fields. */
    @Suppress("SENSELESS_COMPARISON")
    private fun readResolve(): Any {
        if (qtyOpen < 0) qtyOpen = 0
        if (costOpen < 0L) costOpen = 0L
        return this
    }

    override fun toString(): String =
        "LotBasis($orderId#$legSerial $commodityId $qtyOpen/$qtyOriginal cost=$costOpen/$costOriginal $fundingKind)"

    companion object {
        private const val serialVersionUID = 1L

        /** Computes round(cost * num / den) with exact integer arithmetic. */
        private fun roundedRatio(cost: Long, num: Int, den: Int): Long {
            if (den <= 0 || num <= 0 || cost <= 0L) return 0L
            val prod = BigInteger.valueOf(cost).multiply(BigInteger.valueOf(num.toLong()))
            val half = BigInteger.valueOf(den.toLong()).divide(BigInteger.valueOf(2L))
            return prod.add(half).divide(BigInteger.valueOf(den.toLong())).toLong()
        }

        /**
         * Splits integer [totalCost] across items proportionally to their raw tax-inclusive [weights].
         * Any rounding remainder goes to the last entry so the returned amounts sum strictly to [totalCost].
         */
        fun allocateCosts(weights: List<Double>, totalCost: Long): List<Long> {
            if (weights.isEmpty()) return emptyList()
            require(totalCost >= 0L) { "totalCost must be non-negative: $totalCost" }
            require(weights.all { it.isFinite() && it >= 0.0 }) { "weights must be finite and non-negative" }
            val sumWeight = weights.sum()
            val out = MutableList(weights.size) { 0L }
            var assigned = 0L
            for (i in 0 until weights.lastIndex) {
                val share = if (sumWeight > 0.0) {
                    (totalCost.toDouble() * weights[i] / sumWeight).roundToLong().coerceIn(0L, totalCost - assigned)
                } else {
                    (totalCost / weights.size).coerceIn(0L, totalCost - assigned)
                }
                out[i] = share
                assigned += share
            }
            out[weights.lastIndex] = (totalCost - assigned).coerceAtLeast(0L)
            return out
        }
    }
}

/** One consumed slice of a [LotBasis]. */
data class LotConsumption(
    val basis: LotBasis,
    val quantity: Int,
    val cost: Long,
)

/**
 * Settlement grouping key: same arrival, same order, same funding kind, same settlement period, and
 * **strictly separate open vs. black-market submarket receipts** (each refunds `min(C_sub, R_sub)`
 * independently; Q02 specification locked).
 */
data class LotGroupKey(
    val orderId: String,
    val fundingKind: FundingKind,
    val blackMarket: Boolean,
    val periodId: String,
)

/** Outcome of settling a sale group against its consumed cost basis. */
data class SaleSettlement(
    /** Cash returned immediately to the player's wallet. */
    val immediateWallet: Long,
    /** Positive net amount written to FDNode.income for monthly payout. */
    val monthlyIncome: Long,
    /** Negative net amount written to FDNode.upkeep (only for LEGACY_ACCOUNT; always 0 for PREPAID_MONTHLY). */
    val monthlyExpense: Long,
    /** Cost absorbed by a reduced wallet refund on PREPAID_MONTHLY (display/report metadata only; never written to upkeep). */
    val absorbedLoss: Long,
) {
    companion object {
        fun compute(fundingKind: FundingKind, soldCost: Long, revenue: Long): SaleSettlement {
            val c = max(0L, soldCost)
            val r = max(0L, revenue)
            return when (fundingKind) {
                FundingKind.PREPAID_MONTHLY -> {
                    val refund = min(c, r)
                    val profit = max(r - c, 0L)
                    val absorbed = max(c - r, 0L)
                    SaleSettlement(
                        immediateWallet = refund,
                        monthlyIncome = profit,
                        monthlyExpense = 0L,
                        absorbedLoss = absorbed,
                    )
                }
                FundingKind.LEGACY_ACCOUNT -> {
                    val net = r - c
                    if (net >= 0L) {
                        SaleSettlement(immediateWallet = 0L, monthlyIncome = net, monthlyExpense = 0L, absorbedLoss = 0L)
                    } else {
                        SaleSettlement(immediateWallet = 0L, monthlyIncome = 0L, monthlyExpense = -net, absorbedLoss = 0L)
                    }
                }
                FundingKind.LEGACY_CASH -> {
                    SaleSettlement(immediateWallet = r, monthlyIncome = 0L, monthlyExpense = 0L, absorbedLoss = 0L)
                }
            }
        }

        fun settleGroup(fundingKind: FundingKind, soldCosts: List<Long>, revenues: List<Long>): SaleSettlement =
            compute(fundingKind, soldCosts.sum(), revenues.sum())
    }
}

/**
 * Persistent ledger of open [LotBasis] entries, held by the manager independently from active [AutoTradeAgent]
 * instances so stopping, pausing or reassigning a fleet preserves prepaid cost basis.
 */
class LotLedger : Serializable {
    private var lots: MutableList<LotBasis> = ArrayList()
    private var nextLegSerial: Long = 0L
    private var nextLotSeq: Long = 0L

    fun nextLegSerial(): Long {
        nextLegSerial += 1L
        return nextLegSerial
    }

    private fun ensureLotSeq(lot: LotBasis) {
        if (lot.lotSeq <= 0L) {
            nextLotSeq += 1L
            lot.lotSeq = nextLotSeq
        } else if (lot.lotSeq > nextLotSeq) {
            nextLotSeq = lot.lotSeq
        }
    }

    fun add(newLots: Collection<LotBasis>) {
        for (lot in newLots) {
            if (lot.qtyOpen > 0) {
                ensureLotSeq(lot)
                lots.add(lot)
            }
        }
    }

    /** Removes the exact [LotBasis] instances inserted by an aborted atomic commit. */
    internal fun removeExact(entries: Collection<LotBasis>) {
        if (entries.isEmpty()) return
        lots.removeAll { candidate -> entries.any { it === candidate } }
    }

    /** Captures the open state of every lot currently tracked so an aborted commit can roll back cleanly. */
    internal fun snapshotOpenState(): List<Triple<LotBasis, Int, Long>> =
        lots.map { Triple(it, it.qtyOpen, it.costOpen) }

    /** Restores lot list membership and open balances after a failed commit callback. */
    internal fun restoreOpenState(snapshot: List<Triple<LotBasis, Int, Long>>) {
        lots.clear()
        for ((basis, qty, cost) in snapshot) {
            basis.restoreOpen(qty, cost)
            if (basis.qtyOpen > 0) lots.add(basis)
        }
    }

    /** Removes the exact [basis] instance once its settlement/write-off has been recorded. */
    fun removeOne(basis: LotBasis): Boolean = lots.removeAll { it === basis }

    fun allOpen(): List<LotBasis> = lots.filter { !it.isClosed }

    fun openFor(fleetId: String): List<LotBasis> = lots.filter { !it.isClosed && it.fleetId == fleetId }

    fun openPrepaidCost(): Long = lots.filter { !it.isClosed && it.fundingKind == FundingKind.PREPAID_MONTHLY }
        .sumOf { it.costOpen }

    fun openLegacyAccountCost(): Long = lots.filter { !it.isClosed && it.fundingKind == FundingKind.LEGACY_ACCOUNT }
        .sumOf { it.costOpen }

    fun openCostFor(fleetId: String): Long = lots.filter { !it.isClosed && it.fleetId == fleetId }
        .sumOf { it.costOpen }

    fun openPrepaidCostFor(fleetId: String): Long =
        lots.filter { !it.isClosed && it.fleetId == fleetId && it.fundingKind == FundingKind.PREPAID_MONTHLY }
            .sumOf { it.costOpen }

    fun openLegacyAccountCostFor(fleetId: String): Long =
        lots.filter { !it.isClosed && it.fleetId == fleetId && it.fundingKind == FundingKind.LEGACY_ACCOUNT }
            .sumOf { it.costOpen }

    /**
     * Consumes up to [quantity] units of [commodityId] for [fleetId] in FIFO order (`legSerial`, insertion order).
     * Removes closed lots automatically.
     */
    fun consume(fleetId: String, commodityId: String, quantity: Int): List<LotConsumption> {
        if (quantity <= 0) return emptyList()
        var remaining = quantity
        val out = ArrayList<LotConsumption>()
        val candidates = lots.filter { !it.isClosed && it.fleetId == fleetId && it.commodityId == commodityId }
            .sortedBy { it.legSerial }
        for (basis in candidates) {
            if (remaining <= 0) break
            val slice = basis.consume(remaining)
            if (slice.quantity > 0) {
                out.add(slice)
                remaining -= slice.quantity
            }
        }
        pruneClosed()
        return out
    }

    /**
     * Closes and returns open lots of [fundingKind] for [fleetId] (e.g. settling LEGACY_ACCOUNT or
     * retiring LEGACY_CASH on stop). Never call this to drop PREPAID_MONTHLY lots on pause/stop.
     */
    fun closeByKind(fleetId: String, fundingKind: FundingKind): List<LotBasis> {
        val matched = lots.filter { !it.isClosed && it.fleetId == fleetId && it.fundingKind == fundingKind }
        if (matched.isEmpty()) return emptyList()
        lots.removeAll { it in matched }
        return matched
    }

    /** Records an explicit handover of cargo to the present player (asset transfer out, no operating loss). */
    fun transferToPlayer(fleetId: String, commodityId: String, quantity: Int): List<LotConsumption> =
        consume(fleetId, commodityId, quantity)

    fun hasOpenFor(fleetId: String, orderId: String? = null): Boolean =
        lots.any { !it.isClosed && it.fleetId == fleetId && (orderId == null || it.orderId == orderId) }

    private fun pruneClosed() {
        lots.removeAll { it.isClosed }
    }

    @Suppress("SENSELESS_COMPARISON")
    private fun readResolve(): Any {
        if (lots == null) lots = ArrayList()
        var maxSeq = nextLotSeq
        for (lot in lots) {
            if (lot.lotSeq > maxSeq) maxSeq = lot.lotSeq
        }
        nextLotSeq = maxSeq
        for (lot in lots) {
            if (lot.lotSeq <= 0L) ensureLotSeq(lot)
        }
        return this
    }

    companion object {
        private const val serialVersionUID = 1L
    }
}
