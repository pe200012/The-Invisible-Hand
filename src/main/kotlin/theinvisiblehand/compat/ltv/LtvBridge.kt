package theinvisiblehand.compat.ltv

import com.fs.starfarer.api.campaign.PlayerMarketTransaction
import com.fs.starfarer.api.campaign.econ.CommodityOnMarketAPI
import com.fs.starfarer.api.campaign.econ.MarketAPI
import com.fs.starfarer.api.campaign.econ.PriceVariability
import theinvisiblehand.core.dispatch.CargoKey
import theinvisiblehand.core.dispatch.CargoKind
import theinvisiblehand.game.MarketEconomy
import theinvisiblehand.game.MarketStock
import theinvisiblehand.game.VanillaEconomy
import wfg.ltv_econ.config.EconConfig
import wfg.ltv_econ.constant.strings.Income
import wfg.ltv_econ.economy.commodity.CommodityCell
import wfg.ltv_econ.economy.engine.EconomyEngine
import wfg.ltv_econ.economy.registry.MarketFinanceRegistry
import wfg.ltv_econ.serializable.LtvEconSaveData
import kotlin.math.abs

internal object LtvBridge {
    fun create(): MarketEconomy = LtvEconomy()
}

private class LtvEconomy : MarketEconomy {
    // instance() can initialize save data. Let LTV do that in its own load hook.
    private fun engine() = if (LtvEconSaveData.isInitialized()) EconomyEngine.instance() else null

    private fun cell(market: MarketAPI, id: String): CommodityCell? {
        val engine = engine() ?: return null
        return if (engine.hasCommodity(id)) engine.getComCell(id, market.id) else null
    }

    // Only the player's transfer screen gets a MarketWrapper. Sector lookups return vanilla markets.
    override fun price(market: MarketAPI, id: String, quantity: Float, selling: Boolean): Float {
        if (quantity <= 0f) return 0f
        val spec = market.getCommodityData(id).commodity
        if (spec.isNonEcon || spec.isExotic) return VanillaEconomy.price(market, id, quantity, selling)
        val cell = cell(market, id) ?: return VanillaEconomy.price(market, id, quantity, selling)
        if (spec.priceVariability == PriceVariability.V0) return spec.basePrice * quantity
        return cell.computeVanillaPrice(quantity.toLong(), 0.0, selling, true, false)
    }

    override fun stock(data: CommodityOnMarketAPI): MarketStock {
        val cell = cell(data.market, data.id) ?: return VanillaEconomy.stock(data)
        val impact = data.combinedTradeModQuantity
        return MarketStock(
            excess = (cell.storedExcess + impact - cell.shortfallToExportFloor).coerceAtLeast(0.0).toInt(),
            deficit = (cell.storedDeficit - impact - cell.excessOverDeficitThreshold).coerceAtLeast(0.0).toInt(),
            supplied = cell.stored >= 1.0,
            demanded = cell.getTargetQuantum(true) > 0f,
        )
    }

    override fun holdings(market: MarketAPI): Map<CargoKey, Float>? {
        val engine = engine() ?: return null
        val held = LinkedHashMap<CargoKey, Float>()
        for (domain in engine.comDomains) {
            if (domain.mSpec.isMeta) continue
            val cell = domain.getCell(market.id) ?: return null
            if (cell.stored > 0.0) held[CargoKey(CargoKind.COMMODITY, domain.mComID)] = cell.stored.toFloat()
        }
        return held
    }

    override fun busy() = engine()?.ismMainLoopExecutorRunning() == true

    override fun canDeposit(market: MarketAPI, id: String) = cell(market, id) != null

    override fun reportDeposit(transaction: PlayerMarketTransaction) {
        transaction.submarket.plugin.reportPlayerMarketTransaction(transaction)
    }

    // OpenSubmarketPlugin calls vanilla's tracker first. TIH has already applied those trade mods.
    override fun recordOpenTrade(transaction: PlayerMarketTransaction) {
        val engine = engine() ?: return
        val market = transaction.market
        val tariff = transaction.submarket.plugin.tariff
        if (tariff > 0f) {
            val key = Income.PLAYER_MARKET_TRANSACTION_KEY
            val amount = abs(transaction.creditValue * tariff)
            MarketFinanceRegistry.instance().getLedger(market.id).add(key, amount.toDouble(), Income.getDesc(key))
        }
        for (stack in transaction.sold.stacksCopy) {
            val id = stack.commodityId ?: continue
            if (!engine.hasCommodity(id)) continue
            val added = stack.size * EconConfig.OPEN_MARKET_TO_STOCKPILES_RATIO
            engine.getComCell(id, market.id)?.addStoredAmount(added.toDouble())
        }
    }
}
