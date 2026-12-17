package theinvisiblehand.logistics

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.CampaignFleetAPI
import com.fs.starfarer.api.campaign.econ.MarketAPI
import com.fs.starfarer.api.impl.campaign.ids.Commodities
import com.fs.starfarer.api.impl.campaign.ids.Submarkets
import com.fs.starfarer.api.impl.campaign.submarkets.LocalResourcesSubmarketPlugin
import theinvisiblehand.core.dispatch.CargoKey
import theinvisiblehand.core.dispatch.CargoKind
import theinvisiblehand.core.dispatch.ManifestLine
import theinvisiblehand.game.CargoRules
import theinvisiblehand.game.Markets

/**
 * The local resources stockpiles of the player's colonies. A colony that uses its stockpile against
 * shortages pays for what it draws, except for goods the player left there; deliveries count as left there.
 */
object Stockpiles {
    /** The player's colonies that keep a stockpile. */
    fun markets(): List<MarketAPI> = Global.getSector().economy.marketsCopy.filter { isStockpile(it) }

    /** [marketId] while it is a colony of the player's with a stockpile. */
    fun market(marketId: String?): MarketAPI? = Markets.byId(marketId)?.takeIf { isStockpile(it) }

    private fun isStockpile(market: MarketAPI): Boolean =
        market.isPlayerOwned && market.primaryEntity != null && market.hasSubmarket(Submarkets.LOCAL_RESOURCES)

    /** A stockpile takes commodities of the economy only, as the game's own transfer screen does. */
    fun accepts(key: CargoKey): Boolean {
        if (key.kind != CargoKind.COMMODITY) return false
        val spec = Global.getSector().economy.getCommoditySpec(key.id) ?: return false
        return !spec.hasTag(Commodities.TAG_NON_ECONOMIC)
    }

    /** What the stockpile of [market] holds. */
    fun held(market: MarketAPI): Map<CargoKey, Float> =
        market.getSubmarket(Submarkets.LOCAL_RESOURCES)?.cargo?.let { CargoRules.quantities(it) }.orEmpty()

    /**
     * Moves the commodities [fleet] carries for [manifest] into the stockpile of [market], booked as left there by
     * the player so the colony draws them for free; returns the units moved. Anything else stays aboard.
     */
    fun deliver(manifest: MutableList<ManifestLine>, fleet: CampaignFleetAPI, market: MarketAPI): Int {
        val submarket = market.getSubmarket(Submarkets.LOCAL_RESOURCES) ?: return 0
        val left = (submarket.plugin as? LocalResourcesSubmarketPlugin)?.left
        var units = 0f
        for (line in manifest) {
            if (!accepts(line.key)) continue
            val moved = CargoRules.move(fleet.cargo, submarket.cargo, line.key, line.quantity)
            left?.addCommodity(line.id, moved)
            line.quantity -= moved
            units += moved
        }
        manifest.removeAll { it.quantity <= 0f }
        fleet.cargo.removeEmptyStacks()
        return units.toInt()
    }
}
