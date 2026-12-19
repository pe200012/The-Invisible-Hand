package theinvisiblehand.game

import com.fs.starfarer.api.EveryFrameScript
import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.PlayerMarketTransaction
import com.fs.starfarer.api.campaign.econ.CommodityOnMarketAPI
import com.fs.starfarer.api.campaign.econ.MarketAPI
import theinvisiblehand.compat.ltv.LtvBridge
import theinvisiblehand.core.dispatch.CargoKey

internal class MarketStock(val excess: Int, val deficit: Int, val supplied: Boolean, val demanded: Boolean)

internal interface MarketEconomy {
    fun price(market: MarketAPI, id: String, quantity: Float, selling: Boolean): Float
    fun stock(data: CommodityOnMarketAPI): MarketStock
    fun holdings(market: MarketAPI): Map<CargoKey, Float>?
    fun busy(): Boolean
    fun canDeposit(market: MarketAPI, id: String): Boolean
    fun reportDeposit(transaction: PlayerMarketTransaction)
    fun recordOpenTrade(transaction: PlayerMarketTransaction)
}

internal object VanillaEconomy : MarketEconomy {
    override fun price(market: MarketAPI, id: String, quantity: Float, selling: Boolean) =
        if (selling) market.getDemandPrice(id, quantity.toDouble(), true)
        else market.getSupplyPrice(id, quantity.toDouble(), true)

    override fun stock(data: CommodityOnMarketAPI) =
        MarketStock(data.excessQuantity, data.deficitQuantity, data.available > 0, data.maxDemand > 0)

    override fun holdings(market: MarketAPI) = null
    override fun busy() = false
    override fun canDeposit(market: MarketAPI, id: String) = false
    override fun reportDeposit(transaction: PlayerMarketTransaction) = Unit
    override fun recordOpenTrade(transaction: PlayerMarketTransaction) = Unit
}

internal object Economy : MarketEconomy {
    private val log = Global.getLogger(Economy::class.java)
    private var current: MarketEconomy = VanillaEconomy
    private var warned = false
    private val pending = ArrayDeque<MarketEconomy.() -> Unit>()

    val usesLtv: Boolean get() = current !== VanillaEconomy

    fun load() {
        current = VanillaEconomy
        warned = false
        pending.clear()
        if (!Global.getSettings().modManager.isModEnabled("wfg_ltv_econ")) return
        try {
            current = LtvBridge.create()
            Global.getSector().addTransientScript(FlushTrades())
        } catch (e: LinkageError) {
            disable(e)
        } catch (e: RuntimeException) {
            disable(e)
        }
    }

    private fun disable(error: Throwable) {
        current = VanillaEconomy
        pending.clear()
        log.error("LTV-Economy integration unavailable. Using vanilla markets until the next load.", error)
    }

    private inline fun <T> call(action: MarketEconomy.() -> T): T {
        if (usesLtv) {
            try {
                return current.action()
            } catch (e: LinkageError) {
                disable(e)
            } catch (e: RuntimeException) {
                if (!warned) {
                    log.warn("LTV-Economy call failed. Using vanilla for this operation.", e)
                    warned = true
                }
            }
        }
        return VanillaEconomy.action()
    }

    override fun price(market: MarketAPI, id: String, quantity: Float, selling: Boolean) =
        call { price(market, id, quantity, selling) }

    override fun stock(data: CommodityOnMarketAPI) = call { stock(data) }
    override fun holdings(market: MarketAPI) = call { holdings(market) }
    override fun busy() = call { busy() }
    override fun canDeposit(market: MarketAPI, id: String) = call { canDeposit(market, id) }
    override fun reportDeposit(transaction: PlayerMarketTransaction) {
        write { reportDeposit(transaction) }
    }

    override fun recordOpenTrade(transaction: PlayerMarketTransaction) {
        if (usesLtv && !transaction.market.isPlayerOwned) write { recordOpenTrade(transaction) }
    }

    private fun write(action: MarketEconomy.() -> Unit) {
        call {
            if (pending.isNotEmpty() || busy()) pending.addLast(action)
            else action()
        }
    }

    // The daily loop can finish while the campaign is paused. Never carry trades into another save.
    private class FlushTrades : EveryFrameScript {
        override fun runWhilePaused() = true
        override fun isDone() = !usesLtv
        override fun advance(amount: Float) {
            while (pending.isNotEmpty()) {
                val trade = pending.first()
                call {
                    if (busy()) return
                    trade()
                }
                pending.removeFirstOrNull()
            }
        }
    }
}
