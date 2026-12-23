package theinvisiblehand.game

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.PlayerMarketTransaction
import com.fs.starfarer.api.campaign.SubmarketPlugin
import com.fs.starfarer.api.campaign.econ.CommodityOnMarketAPI
import com.fs.starfarer.api.campaign.econ.MarketAPI
import theinvisiblehand.compat.ltv.LtvBridge
import theinvisiblehand.core.dispatch.CargoKey

internal class MarketStock(val excess: Int, val deficit: Int, val supplied: Boolean, val demanded: Boolean)

/** Result of writing a deposit into an external stockpile economy such as LTV-Economy. */
internal enum class DepositResult {
    DELIVERED,
    UNAVAILABLE,
    UNKNOWN,
}

internal interface MarketEconomy {
    fun price(market: MarketAPI, id: String, quantity: Float, selling: Boolean): Float
    fun stock(data: CommodityOnMarketAPI): MarketStock
    fun holdings(market: MarketAPI): Map<CargoKey, Float>?
    fun busy(): Boolean
    fun canDeposit(market: MarketAPI, id: String): Boolean
    fun reportDeposit(transaction: PlayerMarketTransaction): DepositResult
    /** True only for exact, audited concrete submarket plugin classes safe for direct XP isolation. */
    fun isWhitelistedXpSubmarket(plugin: SubmarketPlugin): Boolean = false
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
    override fun reportDeposit(transaction: PlayerMarketTransaction) = DepositResult.UNAVAILABLE
}

internal object Economy : MarketEconomy {
    private val log = Global.getLogger(Economy::class.java)
    private var current: MarketEconomy = VanillaEconomy
    private var warned = false

    val usesLtv: Boolean get() = current !== VanillaEconomy

    fun load() {
        current = VanillaEconomy
        warned = false
        if (!Global.getSettings().modManager.isModEnabled("wfg_ltv_econ")) return
        try {
            current = LtvBridge.create()
        } catch (e: LinkageError) {
            disable(e)
        } catch (e: RuntimeException) {
            disable(e)
        }
    }

    private fun disable(error: Throwable) {
        current = VanillaEconomy
        log.error("LTV-Economy integration unavailable. Using vanilla markets until the next load.", error)
    }

    /** Read-only fallback: only price, stock, holdings and capability checks fall back to vanilla. */
    private inline fun <T> callRead(action: MarketEconomy.() -> T): T {
        if (usesLtv) {
            try {
                return current.action()
            } catch (e: LinkageError) {
                disable(e)
            } catch (e: RuntimeException) {
                if (!warned) {
                    log.warn("LTV-Economy read failed. Using vanilla for this operation.", e)
                    warned = true
                }
            }
        }
        return VanillaEconomy.action()
    }

    /** Separates write failure (UNKNOWN) from read fallback so LTV deposit errors never turn into silent no-ops. */
    internal fun reportDepositWith(
        activeLtv: Boolean,
        write: () -> DepositResult,
        onLinkageError: (LinkageError) -> Unit,
        onRuntimeError: (RuntimeException) -> Unit,
    ): DepositResult {
        if (!activeLtv) return DepositResult.UNAVAILABLE
        return try {
            write()
        } catch (e: LinkageError) {
            onLinkageError(e)
            DepositResult.UNKNOWN
        } catch (e: RuntimeException) {
            onRuntimeError(e)
            DepositResult.UNKNOWN
        }
    }

    override fun price(market: MarketAPI, id: String, quantity: Float, selling: Boolean) =
        callRead { price(market, id, quantity, selling) }

    override fun stock(data: CommodityOnMarketAPI) = callRead { stock(data) }
    override fun holdings(market: MarketAPI) = callRead { holdings(market) }
    override fun canDeposit(market: MarketAPI, id: String) = callRead { canDeposit(market, id) }

    override fun busy(): Boolean {
        if (!usesLtv) return false
        return try {
            current.busy()
        } catch (e: LinkageError) {
            disable(e)
            true
        } catch (e: RuntimeException) {
            log.warn("LTV-Economy busy check failed; deferring market write.", e)
            true
        }
    }

    override fun reportDeposit(transaction: PlayerMarketTransaction): DepositResult =
        reportDepositWith(
            activeLtv = usesLtv,
            write = { current.reportDeposit(transaction) },
            onLinkageError = { disable(it) },
            onRuntimeError = { log.error("LTV-Economy deposit write outcome is unknown for ${transaction.market.id}.", it) },
        )

    override fun isWhitelistedXpSubmarket(plugin: SubmarketPlugin): Boolean {
        if (!usesLtv) return false
        return try {
            current.isWhitelistedXpSubmarket(plugin)
        } catch (e: LinkageError) {
            disable(e)
            false
        } catch (e: RuntimeException) {
            false
        }
    }
}
