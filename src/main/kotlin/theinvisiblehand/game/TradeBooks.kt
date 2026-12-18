package theinvisiblehand.game

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.PlayerMarketTransaction
import com.fs.starfarer.api.impl.campaign.shared.PlayerTradeDataForSubmarket
import com.fs.starfarer.api.impl.campaign.shared.SharedData

/** The vanilla tracker reads the player's transponder even though the task group's is always on. */
internal object TradeBooks {
    fun reportProcurement(transaction: PlayerMarketTransaction) = report(transaction) {
        transaction.submarket.plugin.reportPlayerMarketTransaction(transaction)
        Global.getSector().reportPlayerMarketTransaction(transaction)
    }

    // The submarket plugin would apply auto-trade's supply changes a second time.
    fun recordAutoTrade(transaction: PlayerMarketTransaction) = report(transaction) { tracker ->
        tracker?.addTransaction(transaction)
    }

    private inline fun report(transaction: PlayerMarketTransaction, record: (PlayerTradeDataForSubmarket?) -> Unit) {
        val sub = transaction.submarket
        val tracker = if (sub.plugin.isParticipatesInEconomy) {
            SharedData.getData().playerActivityTracker.getPlayerTradeData(sub)
        } else {
            null
        }
        // Recording consumes the recent trades that offset this one.
        val missing = if (tracker == null || Global.getSector().playerFleet.isTransponderOn) 0f else {
            tradeImpact(transaction, tracker) * (1f - Global.getSettings().getFloat("transponderOffMarketAwarenessMult"))
        }
        try {
            record(tracker)
        } catch (e: RuntimeException) {
            Global.getLogger(TradeBooks::class.java).warn("Failed to report a trade at ${transaction.market.id}", e)
        }
        if (tracker != null && missing != 0f) {
            tracker.totalPlayerTradeValue += missing
            tracker.accumulatedPlayerTradeValueForPositive += missing
            tracker.accumulatedPlayerTradeValueForNegative += missing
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
