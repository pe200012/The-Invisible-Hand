package theinvisiblehand.logistics

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.CampaignFleetAPI
import com.fs.starfarer.api.campaign.CampaignUIAPI.CoreUITradeMode
import com.fs.starfarer.api.campaign.PlayerMarketTransaction
import com.fs.starfarer.api.campaign.econ.MarketAPI
import com.fs.starfarer.api.impl.campaign.ids.Commodities
import com.fs.starfarer.api.impl.campaign.ids.Submarkets
import com.fs.starfarer.api.impl.campaign.submarkets.LocalResourcesSubmarketPlugin
import theinvisiblehand.core.dispatch.CargoKey
import theinvisiblehand.core.dispatch.CargoKind
import theinvisiblehand.core.dispatch.ManifestLine
import theinvisiblehand.game.CargoRules
import theinvisiblehand.game.DepositResult
import theinvisiblehand.game.Economy
import theinvisiblehand.game.Markets

object Stockpiles {
    private const val LTV_STOCKPILES = "stockpiles"

    fun usesLtv(market: MarketAPI) = Economy.usesLtv && market.hasSubmarket(LTV_STOCKPILES)

    fun needsShortageWarning(market: MarketAPI) = !usesLtv(market) && !market.isUseStockpilesForShortages

    // Keep the order and its cargo aboard until LTV finishes updating the colony.
    fun awaitingUpdate(market: MarketAPI) = usesLtv(market) && Economy.busy()

    /** The player's colonies that keep a stockpile. */
    fun markets(): List<MarketAPI> = Global.getSector().economy.marketsCopy.filter { isStockpile(it) }

    /** [marketId] while it is a colony of the player's with a stockpile. */
    fun market(marketId: String?): MarketAPI? = Markets.byId(marketId)?.takeIf { isStockpile(it) }

    private fun isStockpile(market: MarketAPI): Boolean =
        market.isPlayerOwned && market.primaryEntity != null &&
            (usesLtv(market) || market.hasSubmarket(Submarkets.LOCAL_RESOURCES))

    /** A stockpile takes commodities of the economy only, as the game's own transfer screen does. */
    fun accepts(key: CargoKey): Boolean {
        if (key.kind != CargoKind.COMMODITY) return false
        val spec = Global.getSector().economy.getCommoditySpec(key.id) ?: return false
        return !spec.hasTag(Commodities.TAG_NON_ECONOMIC)
    }

    fun held(market: MarketAPI): Map<CargoKey, Float> {
        // LTV caps the amount shown in the transfer screen and replenishes it gradually.
        val ltv = usesLtv(market)
        if (ltv) Economy.holdings(market)?.let { return it }
        val id = if (ltv) LTV_STOCKPILES else Submarkets.LOCAL_RESOURCES
        return market.getSubmarket(id)?.cargo?.let { CargoRules.quantities(it) }.orEmpty()
    }

    internal data class DeliveryOutcome(val units: Int, val status: DepositResult)

    /** Vanilla lets colonies draw the player's deposits for free. LTV books them through the transfer plugin. */
    internal fun deliver(manifest: MutableList<ManifestLine>, fleet: CampaignFleetAPI, market: MarketAPI): DeliveryOutcome {
        val ltv = usesLtv(market)
        val submarket = market.getSubmarket(if (ltv) LTV_STOCKPILES else Submarkets.LOCAL_RESOURCES)
            ?: return DeliveryOutcome(0, DepositResult.UNAVAILABLE)
        // The transfer plugin assumes every sold stack already has a cell. Check before unloading.
        if (ltv && !Economy.usesLtv) return DeliveryOutcome(0, DepositResult.UNAVAILABLE)
        val lines = manifest.filter { accepts(it.key) && (!ltv || Economy.canDeposit(market, it.id)) }
        val transaction = if (ltv) PlayerMarketTransaction(market, submarket, CoreUITradeMode.OPEN) else null
        val left = (submarket.plugin as? LocalResourcesSubmarketPlugin)?.left
        var units = 0f
        for (line in lines) {
            val moved = CargoRules.move(fleet.cargo, submarket.cargo, line.key, line.quantity)
            if (moved <= 0f) continue
            if (transaction != null) transaction.sold.addCommodity(line.id, moved)
            else left?.addCommodity(line.id, moved)
            line.quantity = (line.quantity - moved).coerceAtLeast(0f)
            units += moved
        }
        manifest.removeAll { it.quantity <= 0f }
        fleet.cargo.removeEmptyStacks()
        val status = if (transaction != null && units > 0f) {
            Economy.reportDeposit(transaction)
        } else {
            DepositResult.DELIVERED
        }
        return DeliveryOutcome(units.toInt(), status)
    }
}
