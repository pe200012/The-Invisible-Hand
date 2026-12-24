package theinvisiblehand.game

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.PlayerMarketTransaction
import com.fs.starfarer.api.campaign.SubmarketPlugin
import com.fs.starfarer.api.campaign.econ.SubmarketAPI
import com.fs.starfarer.api.campaign.listeners.ListenerUtil
import com.fs.starfarer.api.impl.campaign.shared.PlayerTradeDataForSubmarket
import com.fs.starfarer.api.impl.campaign.shared.PlayerTradeProfitabilityData
import com.fs.starfarer.api.impl.campaign.shared.SharedData
import com.fs.starfarer.api.impl.campaign.submarkets.BlackMarketPlugin
import com.fs.starfarer.api.impl.campaign.submarkets.MilitarySubmarketPlugin
import com.fs.starfarer.api.impl.campaign.submarkets.OpenMarketPlugin
import exerelin.campaign.submarkets.Nex_BlackMarketPlugin
import exerelin.campaign.submarkets.Nex_MilitarySubmarketPlugin
import exerelin.campaign.submarkets.Nex_OpenMarketPlugin
import theinvisiblehand.config.ModSettings

/** Identifies which mod flow originated a market transaction for XP isolation. */
enum class TradeOrigin {
    AUTO_BUY,
    AUTO_SELL,
    AUTO_OFFLOAD,
    PROCUREMENT,
    DISPATCH,
    TRANSFER,
    ;

    val isAutoTrade: Boolean
        get() = this == AUTO_BUY || this == AUTO_SELL || this == AUTO_OFFLOAD
}

internal object TradeBooks {
    private val log = Global.getLogger(TradeBooks::class.java)
    private var isolationDepth = 0
    private var activeReportDepth = 0
    private var nestedActivityEpoch = 0L
    private var warnedReentrantOrReplaced = false

    enum class ReportResult {
        REPORTED,
        PLUGIN_FAILED,
        LISTENER_FAILED,
    }

    /** Zero-reflection value snapshot of a single commodity's profit-XP cost basis. */
    internal data class CommodityXpSnapshot(val id: String, val quantity: Float, val totalPrice: Float)

    /** Accessor seam for testing XP isolation without Starsector globals. */
    internal interface XpPoolAccess {
        fun token(): Any
        fun readAccruedXp(): Long
        fun writeAccruedXp(value: Long)
        fun readCommodity(id: String): Pair<Float, Float>
        fun writeCommodity(id: String, quantity: Float, totalPrice: Float)
    }

    /** Only these exact Nex classes inherit the audited vanilla transaction handlers. */
    internal fun usesVanillaXpHandler(cls: Class<out SubmarketPlugin>): Boolean =
        cls === OpenMarketPlugin::class.java || cls === Nex_OpenMarketPlugin::class.java ||
            cls === BlackMarketPlugin::class.java || cls === Nex_BlackMarketPlugin::class.java ||
            cls === MilitarySubmarketPlugin::class.java || cls === Nex_MilitarySubmarketPlugin::class.java

    internal fun isWhitelistedXpPlugin(plugin: SubmarketPlugin): Boolean =
        usesVanillaXpHandler(plugin.javaClass) || Economy.isWhitelistedXpSubmarket(plugin)

    fun shouldIsolateXp(
        suppressEnabled: Boolean,
        origin: TradeOrigin,
        participatesInEconomy: Boolean,
        whitelistedPlugin: Boolean,
    ): Boolean = suppressEnabled && origin.isAutoTrade && participatesInEconomy && whitelistedPlugin

    fun refresh(sub: SubmarketAPI) {
        // Some mods' listeners assume the player is docked. Keep the stock the plugin generated.
        try {
            sub.plugin.updateCargoPrePlayerInteraction()
            ListenerUtil.reportSubmarketCargoAndShipsUpdated(sub)
        } catch (e: RuntimeException) {
            log.warn("Could not refresh ${sub.specId} at ${sub.market.id}", e)
        }
    }

    /**
     * Executes [reportPlugin] with optional synchronous value-snapshot restoration of direct trading
     * profit XP and affected resource cost-pool entries before [reportSector] runs.
     * Reputation accumulators (`totalPlayerTradeValue` / positive / negative) are never altered.
     */
    internal fun reportWith(
        hasTracker: Boolean,
        transponderOn: Boolean,
        computeMissing: () -> Float,
        reportPlugin: () -> Unit,
        reportSector: () -> Unit,
        updateShelf: () -> Unit,
        applyMissing: (Float) -> Unit,
        onPluginError: (Throwable) -> Unit,
        onSectorError: (Throwable) -> Unit,
        isolateXp: Boolean = false,
        resourceCommodityIds: Collection<String> = emptyList(),
        xpPool: XpPoolAccess? = null,
        onIsolationSkipped: ((String) -> Unit)? = null,
    ): ReportResult {
        // Any synchronous nested report inside an active plugin call taints the shared XP pool (m01).
        if (activeReportDepth > 0) nestedActivityEpoch += 1L
        activeReportDepth++
        try {
            // Recording consumes the recent trades that offset this one.
            val missing = if (!hasTracker || transponderOn) 0f else computeMissing()
            val runIsolation = isolateXp && xpPool != null
            val reentrant = runIsolation && isolationDepth > 0
            var beforeToken: Any? = null
            var entryNestedEpoch = nestedActivityEpoch
            var savedXp = 0L
            var savedCommodities: List<CommodityXpSnapshot> = emptyList()
            if (runIsolation && !reentrant) {
                beforeToken = xpPool!!.token()
                entryNestedEpoch = nestedActivityEpoch
                savedXp = xpPool.readAccruedXp()
                savedCommodities = resourceCommodityIds.distinct().map { id ->
                    val (qty, total) = xpPool.readCommodity(id)
                    CommodityXpSnapshot(id, qty, total)
                }
                isolationDepth++
            } else if (reentrant) {
                onIsolationSkipped?.invoke("reentrant_xp_isolation")
            }
            try {
                try {
                    reportPlugin()
                } catch (e: LinkageError) {
                    onPluginError(e)
                    return ReportResult.PLUGIN_FAILED
                } catch (e: RuntimeException) {
                    onPluginError(e)
                    return ReportResult.PLUGIN_FAILED
                }
            } finally {
                if (runIsolation && !reentrant) {
                    try {
                        val afterToken = xpPool!!.token()
                        when {
                            nestedActivityEpoch != entryNestedEpoch ->
                                onIsolationSkipped?.invoke("nested_transaction_detected")
                            afterToken !== beforeToken ->
                                onIsolationSkipped?.invoke("tracker_replaced_during_plugin")
                            else -> {
                                xpPool.writeAccruedXp(savedXp)
                                for (snap in savedCommodities) {
                                    xpPool.writeCommodity(snap.id, snap.quantity, snap.totalPrice)
                                }
                            }
                        }
                    } finally {
                        isolationDepth--
                    }
                }
            }
            var listenerFailed = false
            try {
                reportSector()
            } catch (e: LinkageError) {
                listenerFailed = true
                onSectorError(e)
            } catch (e: RuntimeException) {
                listenerFailed = true
                onSectorError(e)
            }
            runCatching { updateShelf() }.onFailure { onSectorError(it) }
            if (hasTracker && missing != 0f) {
                runCatching { applyMissing(missing) }.onFailure { onSectorError(it) }
            }
            return if (listenerFailed) ReportResult.LISTENER_FAILED else ReportResult.REPORTED
        } finally {
            activeReportDepth--
        }
    }

    /** The vanilla tracker reads the player's transponder even though the task group's is always on. */
    fun report(transaction: PlayerMarketTransaction, origin: TradeOrigin = TradeOrigin.PROCUREMENT): ReportResult {
        val sub = transaction.submarket
        val participates = sub.plugin.isParticipatesInEconomy
        val activityTracker = if (participates) SharedData.getData().playerActivityTracker else null
        val tracker = activityTracker?.getPlayerTradeData(sub)
        val isolate = shouldIsolateXp(
            suppressEnabled = ModSettings.current.budget.suppressAutoTradeXP,
            origin = origin,
            participatesInEconomy = participates,
            whitelistedPlugin = isWhitelistedXpPlugin(sub.plugin),
        )
        val resourceIds = if (isolate) {
            (transaction.bought.stacksCopy + transaction.sold.stacksCopy)
                .filter { it.isCommodityStack }
                .mapNotNull { it.commodityId }
                .distinct()
        } else {
            emptyList()
        }
        val xpPool = if (isolate && activityTracker != null) StarsectorXpPoolAccess(activityTracker.profitabilityData) else null
        return reportWith(
            hasTracker = tracker != null,
            transponderOn = Global.getSector().playerFleet.isTransponderOn,
            computeMissing = {
                tradeImpact(transaction, tracker!!) * (1f - Global.getSettings().getFloat("transponderOffMarketAwarenessMult"))
            },
            reportPlugin = { sub.plugin.reportPlayerMarketTransaction(transaction) },
            reportSector = { Global.getSector().reportPlayerMarketTransaction(transaction) },
            updateShelf = { StarsectorTradeMarkets.updateShelf(sub) },
            applyMissing = { missing ->
                tracker!!.totalPlayerTradeValue += missing
                tracker.accumulatedPlayerTradeValueForPositive += missing
                tracker.accumulatedPlayerTradeValueForNegative += missing
            },
            onPluginError = { e -> log.error("Plugin report failed for ${sub.specId} at ${transaction.market.id}; outcome unknown.", e) },
            onSectorError = { e -> log.warn("Failed to notify trade listeners at ${transaction.market.id}", e) },
            isolateXp = isolate,
            resourceCommodityIds = resourceIds,
            xpPool = xpPool,
            onIsolationSkipped = { reason ->
                if (!warnedReentrantOrReplaced) {
                    warnedReentrantOrReplaced = true
                    log.warn("Skipped XP restoration ($reason) for ${sub.specId} at ${transaction.market.id}.")
                }
            },
        )
    }

    internal fun resetWarnings() {
        warnedReentrantOrReplaced = false
        isolationDepth = 0
        activeReportDepth = 0
        nestedActivityEpoch = 0L
    }

    private class StarsectorXpPoolAccess(private val initial: PlayerTradeProfitabilityData) : XpPoolAccess {
        private fun current(): PlayerTradeProfitabilityData =
            SharedData.getData().playerActivityTracker.profitabilityData

        override fun token(): Any = current()

        override fun readAccruedXp(): Long = initial.accruedXP

        override fun writeAccruedXp(value: Long) {
            initial.accruedXP = value
        }

        override fun readCommodity(id: String): Pair<Float, Float> {
            val data = initial.getBoughtDataFor(id)
            return data.quantity to data.totalPrice
        }

        override fun writeCommodity(id: String, quantity: Float, totalPrice: Float) {
            val data = initial.getBoughtDataFor(id)
            data.quantity = quantity
            data.totalPrice = totalPrice
        }
    }

    private fun tradeImpact(transaction: PlayerMarketTransaction, tracker: PlayerTradeDataForSubmarket): Float {
        var impact = 0f
        val market = transaction.market
        val sales = transaction.sold.stacksCopy
        if (sales.isNotEmpty()) {
            val bought = tracker.recentPlayerBought.createCopy()
            for (stack in sales) {
                val quantity = stack.size - bought.getQuantity(stack.type, stack.data)
                bought.removeItems(stack.type, stack.data, stack.size)
                impact += PlayerTradeDataForSubmarket.computeImpactOfHavingAlreadySold(
                    market, stack.type, stack.data, stack.baseValuePerUnit.toFloat(), quantity,
                )
            }
        }
        val purchases = transaction.bought.stacksCopy
        if (purchases.isNotEmpty()) {
            val sold = tracker.recentPlayerSold.createCopy()
            for (stack in purchases) {
                val quantity = stack.size - sold.getQuantity(stack.type, stack.data)
                sold.removeItems(stack.type, stack.data, stack.size)
                impact += PlayerTradeDataForSubmarket.computeImpactOfHavingAlreadyBought(
                    market, stack.type, stack.data, stack.baseValuePerUnit.toFloat(), quantity,
                )
            }
        }
        if (transaction.shipsBought.isEmpty()) return impact
        val mult = Global.getSettings().getFloat("economyPlayerTradeImpactMult")
        val sold = tracker.recentlyPlayerSoldShips.associate { it.variantId to it.numShips }.toMutableMap()
        for (sale in transaction.shipsBought) {
            val id = sale.member.variant.hullSpec.hullId
            val offset = minOf(1f, sold[id] ?: 0f)
            impact += sale.price * mult * (1f - offset)
            if (offset > 0f) sold[id] = sold.getValue(id) - offset
        }
        return impact
    }
}
