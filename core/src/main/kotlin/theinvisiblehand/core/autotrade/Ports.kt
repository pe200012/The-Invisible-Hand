package theinvisiblehand.core.autotrade

import theinvisiblehand.core.trade.BudgetSnapshot
import theinvisiblehand.core.trade.CommodityInfo
import theinvisiblehand.core.trade.CommodityQuote
import theinvisiblehand.core.trade.FleetLogistics
import theinvisiblehand.core.trade.MarketView
import theinvisiblehand.core.trade.PriceModel
import theinvisiblehand.core.trade.TravelModel
import theinvisiblehand.core.trade.UnitCosts

/** What a fleet is doing; the game layer turns it into localized status text and map arrows. */
sealed interface Activity {
    data class Staging(val marketId: String) : Activity
    data class Offloading(val marketId: String) : Activity
    data object WaitingToPlan : Activity
    data class Idle(val reason: IdleReason) : Activity
    data class Relocating(val marketId: String) : Activity
    /** [commodityIds]: the costliest lot first. */
    data class Buying(val commodityIds: List<String>, val sourceId: String) : Activity
    data class Selling(val commodityIds: List<String>, val sourceId: String, val destId: String) : Activity
}

/** The fleet an agent drives. */
interface TradeFleet {
    val id: String
    val name: String

    fun logistics(): FleetLogistics

    fun quantityOf(commodityId: String): Float

    /** Quantity of [commodityId] quarantined as non-order post-battle loot (excluded from normal sales and offload). */
    fun quarantinedQuantityOf(commodityId: String): Float = 0f

    fun addCargo(commodityId: String, quantity: Float)

    fun removeCargo(commodityId: String, quantity: Float)

    /** True when the holds contain anything the fleet would sell or store before trading. */
    fun hasCargoToOffload(): Boolean

    fun cargoFull(): Boolean

    fun isAt(marketId: String): Boolean

    fun systemId(): String?

    fun hyperspacePositionLy(): Pair<Float, Float>

    /** Orders the fleet to [marketId]. Repeated calls with the same target must not restart the order. */
    fun travelTo(marketId: String, activity: Activity)

    /** Parks the fleet, near [marketId] when given. */
    fun hold(marketId: String?, activity: Activity)

    /** Where the player wants the fleet to wait while it finds no trade; null leaves that to the agent. */
    fun idleMarketId(): String?

    /** Effective combat escort DP for normal-mode route insurance; excludes mothballed, civilian and non-deployable ships. */
    fun effectiveCombatDp(): Float = 0f

    /** True when the underlying fleet is fleeing or engaged in battle; agents never overwrite orders then. */
    fun isFleeingOrInBattle(): Boolean = false
}

/** Outcome of attempting to execute and report a market trade batch. */
enum class TradeSubmitResult {
    COMMITTED,
    REJECTED,
    EXTERNAL_UNKNOWN,
}

/** Outcome of clearing loose cargo from a fleet's hold. */
data class OffloadResult(
    val sales: List<CommodityTrade>,
    val submitResult: TradeSubmitResult,
    val stored: List<Pair<String, Float>> = emptyList(),
)

/** Live market access for one fleet's faction. */
interface TradeMarkets {
    /** Markets the fleet may trade at, from a cache refreshed every few days. */
    fun snapshot(): List<MarketView>

    fun invalidateSnapshot()

    fun commodities(): Collection<CommodityInfo>

    fun unitCosts(): UnitCosts

    fun prices(): PriceModel

    fun travelFor(fleet: TradeFleet): TravelModel

    /** Live check: not hidden, has an open market, not hostile. */
    fun isAccessible(marketId: String): Boolean

    /** Refresh each venue once for all the lots in this stop. */
    fun refresh(marketId: String, commodities: List<String>, allowBlackMarkets: Boolean)

    fun liveQuote(marketId: String, commodityId: String, allowBlackMarkets: Boolean): CommodityQuote?

    /** Direction-aware live quote checking buy vs. sell legality on the target submarket. */
    fun liveQuoteFor(marketId: String, commodityId: String, allowBlackMarkets: Boolean, forSale: Boolean): CommodityQuote? =
        liveQuote(marketId, commodityId, allowBlackMarkets)

    fun nearestAccessible(fleet: TradeFleet): String?

    fun marketName(marketId: String): String

    /** True when the campaign is running Extended Mode (normal-mode route insurance is always 0). */
    fun isExtendedMode(): Boolean = false

    /** True when [marketId] is disrupted or blockaded. */
    fun marketDisrupted(marketId: String): Boolean = snapshot().firstOrNull { it.id == marketId }?.disrupted == true

    /** True when [marketId] is actively blockaded (hard pre-flight block). */
    fun isBlockaded(marketId: String): Boolean = false

    /** True when [marketId] has known hostile threat (used only for normal-mode insurance pricing). */
    fun marketHostileThreat(marketId: String): Boolean = false

    /** Charges an incremental normal-mode route-insurance surcharge during reroutes; never blocks escape on false. */
    fun chargeInsurance(fleet: TradeFleet, amount: Long): Boolean = true

    /** Moves a stop's goods and reports each venue separately. False leaves all cargo where it was. */
    fun trade(fleet: TradeFleet, trades: List<CommodityTrade>): Boolean

    /**
     * Submits [trades] with monotonic [txId] for re-entrancy/idempotency protection.
     * When [prepayAmount] > 0, the wallet is charged before moving cargo and refunded if physical
     * movement rolls back. [onCommitted] updates internal agent state and books after payment and
     * cargo movement succeed, strictly before external submarket plugins, sector listeners and UI run.
     */
    fun tradeResult(
        fleet: TradeFleet,
        trades: List<CommodityTrade>,
        txId: Long = 0L,
        prepayAmount: Float = 0f,
        onCommitted: () -> Unit = {},
    ): TradeSubmitResult {
        if (!trade(fleet, trades)) return TradeSubmitResult.REJECTED
        onCommitted()
        return TradeSubmitResult.COMMITTED
    }

    /**
     * Submits [trades] with a persistent, order/entity-scoped deduplication key [txKey]
     * (`orderId|carrierEpoch|txSeq`) so restarting auto-trade on the same fleet never collides
     * with old transaction numbers.
     */
    fun tradeResultWithKey(
        fleet: TradeFleet,
        trades: List<CommodityTrade>,
        txId: Long = 0L,
        txKey: String = "",
        prepayAmount: Float = 0f,
        onCommitted: () -> Unit = {},
    ): TradeSubmitResult = tradeResult(fleet, trades, txId, prepayAmount, onCommitted)

    /** Clears the holds and returns completed sales. Stored cargo earns nothing. */
    fun offload(fleet: TradeFleet, marketId: String, allowBlackMarkets: Boolean): List<CommodityTrade>

    /** Clears the holds while preserving external plugin failure reporting for pause handling. */
    fun offloadResult(
        fleet: TradeFleet,
        marketId: String,
        allowBlackMarkets: Boolean,
        txId: Long = 0L,
    ): OffloadResult = OffloadResult(offload(fleet, marketId, allowBlackMarkets), TradeSubmitResult.COMMITTED)

    /**
     * Clears loose cargo and tracked leftover fuel lots with a scoped [txKey], invoking [onCommitted]
     * strictly after physical movement succeeds and BEFORE external plugin/sector/UI notifications.
     */
    fun offloadResultWithKey(
        fleet: TradeFleet,
        marketId: String,
        allowBlackMarkets: Boolean,
        txId: Long = 0L,
        txKey: String = "",
        trackedFuelLots: Map<String, Int> = emptyMap(),
        onCommitted: (OffloadResult) -> Unit = {},
    ): OffloadResult {
        val result = offloadResult(fleet, marketId, allowBlackMarkets, txId)
        if (result.submitResult != TradeSubmitResult.REJECTED) onCommitted(result)
        return result
    }
}

data class CommodityTrade(
    val marketId: String,
    val commodityId: String,
    val quantity: Float,
    val credits: Float,
    val sale: Boolean,
    val blackMarket: Boolean,
)

/**
 * Auto-trade's money. Each booking goes on the fleet's line of the month's income report, which the
 * game settles into the player's credits on the 1st. A purchase is booked only when its cargo sells,
 * together with the sale.
 */
interface Ledger {
    /** Free spendable cash before unbought reservations: `F = max(0, W - D - B - U - Z)`. */
    fun credits(): Float

    /** Full unified wallet-based budget snapshot for auto-trading fleets. */
    fun budgetSnapshot(agents: Collection<AutoTradeAgent>): BudgetSnapshot {
        val openPrepaid = lotLedger()?.openPrepaidCost()?.toFloat() ?: 0f
        val legacyU = (lotLedger()?.openLegacyAccountCost()?.toFloat() ?: 0f) +
            agents.sumOf { it.unsettledCost.toDouble() }.toFloat()
        val unmigratedCashCargo = agents
            .filter { !it.usesLotLedger && !it.legacyCostOnAccount && it.phase == AgentPhase.TO_DEST }
            .sumOf { it.cargoCost.toDouble() }
            .toFloat()
        return BudgetSnapshot(
            wallet = credits(),
            debt = 0f,
            reserveFloor = 0f,
            legacyAccountOwed = legacyU,
            hardCommitments = 0f,
            investedCapital = openPrepaid + legacyU + unmigratedCashCargo,
        )
    }

    /** Persistent lot basis ledger stored independently of active [AutoTradeAgent] instances; null in legacy fakes. */
    fun lotLedger(): LotLedger? = null

    /** Stable settlement period identifier (e.g. "206-03") independent of unrolled report timestamps. */
    fun currentPeriodId(): String = "current"

    /** Books one grouped lot settlement according to [fundingKind]. Returns the computed [SaleSettlement]. */
    fun settleSaleGroup(
        fleetId: String,
        groupKey: LotGroupKey,
        soldCost: Long,
        revenue: Long,
        blackMarketSales: Long,
    ): SaleSettlement {
        val s = SaleSettlement.compute(groupKey.fundingKind, soldCost, revenue)
        when (groupKey.fundingKind) {
            FundingKind.PREPAID_MONTHLY -> {
                if (s.immediateWallet > 0L) deposit(s.immediateWallet.toFloat())
                if (s.monthlyIncome > 0L) bookSale(fleetId, revenue.toFloat(), soldCost.toFloat(), blackMarketSales.toFloat())
            }
            FundingKind.LEGACY_ACCOUNT -> bookSale(fleetId, revenue.toFloat(), soldCost.toFloat(), blackMarketSales.toFloat())
            FundingKind.LEGACY_CASH -> if (s.immediateWallet > 0L) deposit(s.immediateWallet.toFloat())
        }
        return s
    }

    /** Records confirmed loss on PREPAID_MONTHLY cargo for display/intel only (never deducted from upkeep). */
    fun recordPrepaidLoss(fleetId: String, cost: Long) {}

    /** Settles confirmed loss or handover of LEGACY_ACCOUNT cargo against monthly upkeep (removing it from U). */
    fun recordLegacyAccountLoss(fleetId: String, cost: Long) {
        if (cost > 0L) bookUnsold(fleetId, cost.toFloat())
    }

    /** Records an already-paid trade fee for tooltip/intel transparency without deducting cash again. */
    fun recordFeePaid(fleetId: String, fee: Long) {}

    /** Exits up to [quantity] units of open lot basis from auto-trade accounting (storage transfer or player handover). */
    fun transferCargoOut(fleetId: String, commodityId: String, quantity: Int) {
        if (quantity <= 0) return
        val book = lotLedger() ?: return
        val slices = book.transferToPlayer(fleetId, commodityId, quantity)
        val accountCost = slices.filter { it.basis.fundingKind == FundingKind.LEGACY_ACCOUNT }.sumOf { it.cost }
        if (accountCost > 0L) recordLegacyAccountLoss(fleetId, accountCost)
    }

    /** A leg's cargo sold for [revenue], bought for [cost]. */
    fun bookSale(fleetId: String, revenue: Float, cost: Float, blackMarketSales: Float)

    /** Cargo the player already owned, sold from the hold for [revenue]. */
    fun bookOffload(fleetId: String, revenue: Float, blackMarketSales: Float)

    /** A leg's cargo given up unsold, charged at its purchase [cost]: kept aboard when trading stops, or lost. */
    fun bookUnsold(fleetId: String, cost: Float)

    /** Pays [amount] into the player's credits now. */
    fun deposit(amount: Float)
}

/** Units of one commodity bought or sold. */
data class Goods(val commodityId: String, val quantity: Int, val blackMarket: Boolean = false)

/** Things worth telling the player or writing to the log. */
sealed interface AgentEvent {
    /** Everything a leg buys at its source. [firstOfRun]: the fleet's first purchase since auto-trade was started for it. */
    data class Bought(
        val marketId: String,
        val goods: List<Goods>,
        val cost: Float,
        val firstOfRun: Boolean,
    ) : AgentEvent
    /**
     * Everything a leg sells at its destination. [profit] subtracts the cost of the leg's cargo, including any
     * that did not sell, but not of goods missing from the hold, which [CargoLost] reports. [booked]: the result
     * went into the month's report; otherwise the revenue was paid at once, see [AutoTradeAgent.unsettledCost].
     */
    data class Sold(
        val marketId: String,
        val goods: List<Goods>,
        val revenue: Float,
        val profit: Float,
        val booked: Boolean,
        val refunded: Float = 0f,
        val absorbedLoss: Float = 0f,
        val prepaid: Boolean = false,
    ) : AgentEvent
    /**
     * Goods of a leg that were no longer in the hold when the fleet came to sell. [cost]: their share of what
     * the leg cost, charged to the month's report when [booked], otherwise paid at purchase.
     */
    data class CargoLost(val goods: List<Goods>, val cost: Float, val booked: Boolean, val prepaid: Boolean = false) : AgentEvent
    data class Offloaded(val marketId: String, val revenue: Float, val blackMarketGoods: List<String> = emptyList()) : AgentEvent
    /** The fleet found no trade; sent once per idle spell, see [AutoTradeAgent]. */
    data class Idle(val reason: IdleReason) : AgentEvent
    data class Relocating(val marketId: String) : AgentEvent
    data class Rerouted(val fromMarketId: String, val toMarketId: String, val reason: String) : AgentEvent
    data class Replanned(val reason: String) : AgentEvent
    data class Paused(val reason: String) : AgentEvent
}

fun interface AgentEventSink {
    fun emit(fleet: TradeFleet, event: AgentEvent)
}
