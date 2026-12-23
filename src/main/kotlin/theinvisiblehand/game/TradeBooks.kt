package theinvisiblehand.game

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.PlayerMarketTransaction
import com.fs.starfarer.api.campaign.econ.SubmarketAPI
import com.fs.starfarer.api.campaign.listeners.ListenerUtil
import com.fs.starfarer.api.impl.campaign.shared.PlayerTradeDataForSubmarket
import com.fs.starfarer.api.impl.campaign.shared.SharedData

internal object TradeBooks {
    private val log = Global.getLogger(TradeBooks::class.java)

    enum class ReportResult {
        REPORTED,
        PLUGIN_FAILED,
        LISTENER_FAILED,
    }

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
     * Reports [transaction] to its submarket plugin first, then sector listeners, shelf cache and
     * missing transponder-off trade impact. If the plugin throws, returns [ReportResult.PLUGIN_FAILED]
     * without adding [missing] or notifying sector listeners (external write outcome is unknown).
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
        onSectorError: (RuntimeException) -> Unit,
    ): ReportResult {
        // Recording consumes the recent trades that offset this one.
        val missing = if (!hasTracker || transponderOn) 0f else computeMissing()
        try {
            reportPlugin()
        } catch (e: LinkageError) {
            onPluginError(e)
            return ReportResult.PLUGIN_FAILED
        } catch (e: RuntimeException) {
            onPluginError(e)
            return ReportResult.PLUGIN_FAILED
        }
        var listenerFailed = false
        try {
            reportSector()
        } catch (e: RuntimeException) {
            listenerFailed = true
            onSectorError(e)
        }
        updateShelf()
        if (hasTracker && missing != 0f) applyMissing(missing)
        return if (listenerFailed) ReportResult.LISTENER_FAILED else ReportResult.REPORTED
    }

    /** The vanilla tracker reads the player's transponder even though the task group's is always on. */
    fun report(transaction: PlayerMarketTransaction): ReportResult {
        val sub = transaction.submarket
        val tracker = if (sub.plugin.isParticipatesInEconomy) {
            SharedData.getData().playerActivityTracker.getPlayerTradeData(sub)
        } else {
            null
        }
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
        )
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
