package theinvisiblehand.game

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.PlayerMarketTransaction
import com.fs.starfarer.api.campaign.econ.SubmarketAPI
import com.fs.starfarer.api.campaign.listeners.ListenerUtil
import com.fs.starfarer.api.impl.campaign.shared.PlayerTradeDataForSubmarket
import com.fs.starfarer.api.impl.campaign.shared.SharedData

internal object TradeBooks {
    private val log = Global.getLogger(TradeBooks::class.java)

    fun refresh(sub: SubmarketAPI) {
        // Some mods' listeners assume the player is docked. Keep the stock the plugin generated.
        try {
            sub.plugin.updateCargoPrePlayerInteraction()
            ListenerUtil.reportSubmarketCargoAndShipsUpdated(sub)
        } catch (e: RuntimeException) {
            log.warn("Could not refresh ${sub.specId} at ${sub.market.id}", e)
        }
    }

    /** The vanilla tracker reads the player's transponder even though the task group's is always on. */
    fun report(transaction: PlayerMarketTransaction) {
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
            sub.plugin.reportPlayerMarketTransaction(transaction)
        } catch (e: RuntimeException) {
            log.warn("Failed to report a trade to ${sub.specId} at ${transaction.market.id}", e)
        }
        try {
            Global.getSector().reportPlayerMarketTransaction(transaction)
        } catch (e: RuntimeException) {
            log.warn("Failed to notify trade listeners at ${transaction.market.id}", e)
        }
        StarsectorTradeMarkets.updateShelf(sub)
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
