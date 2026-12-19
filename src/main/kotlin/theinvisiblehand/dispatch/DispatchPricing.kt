package theinvisiblehand.dispatch

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.CampaignFleetAPI
import com.fs.starfarer.api.campaign.CampaignUIAPI.CoreUITradeMode
import com.fs.starfarer.api.campaign.CargoAPI
import com.fs.starfarer.api.campaign.PlayerMarketTransaction
import com.fs.starfarer.api.campaign.SectorEntityToken
import com.fs.starfarer.api.campaign.econ.MarketAPI
import com.fs.starfarer.api.impl.campaign.fleets.RouteLocationCalculator
import com.fs.starfarer.api.impl.campaign.ids.Submarkets
import com.fs.starfarer.api.impl.campaign.submarkets.BaseSubmarketPlugin
import com.fs.starfarer.api.util.Misc
import theinvisiblehand.config.ModSettings
import theinvisiblehand.core.dispatch.CargoKey
import theinvisiblehand.core.dispatch.CargoKind
import theinvisiblehand.core.dispatch.CargoSelection
import theinvisiblehand.core.dispatch.DispatchEstimates
import theinvisiblehand.core.dispatch.DispatchMode
import theinvisiblehand.core.dispatch.DispatchRules
import theinvisiblehand.core.dispatch.ManifestLine
import theinvisiblehand.core.dispatch.MarketChoice
import theinvisiblehand.game.CargoRules
import theinvisiblehand.game.Economy
import theinvisiblehand.game.Markets
import theinvisiblehand.game.PlayerTreasury
import theinvisiblehand.game.StarsectorTradeMarkets

/** Prices and sales for dispatched loot, using the same prices the player would get in person. */
object DispatchPricing {

    /** What [quantity] of [key] sells for at [market]; zero when the market does not buy it. */
    fun saleValue(market: MarketAPI, key: CargoKey, quantity: Float): Float {
        if (quantity <= 0f) return 0f
        val afterTariff = 1f - Markets.tariff(market)
        return when (key.kind) {
            CargoKind.COMMODITY -> Markets.sellPrice(market, key.id, quantity, withTariff = true)
            CargoKind.WEAPON -> (Global.getSettings().getWeaponSpec(key.id)?.baseValue ?: 0f) * quantity * afterTariff
            CargoKind.FIGHTER -> (Global.getSettings().getFighterWingSpec(key.id)?.baseValue ?: 0f) * quantity * afterTariff
            CargoKind.SPECIAL -> 0f
        }
    }

    fun displayName(key: CargoKey): String = when (key.kind) {
        CargoKind.COMMODITY -> Global.getSector().economy.getCommoditySpec(key.id)?.name ?: key.id
        CargoKind.WEAPON -> Global.getSettings().getWeaponSpec(key.id)?.weaponName ?: key.id
        CargoKind.FIGHTER -> Global.getSettings().getFighterWingSpec(key.id)?.wingName ?: key.id
        CargoKind.SPECIAL -> runCatching { Global.getSettings().getSpecialItemSpec(key.id)?.name }.getOrNull() ?: key.id
    }

    /** The selected stacks [mode] may take, limited to what [cargo] holds. */
    fun selectedItems(cargo: CargoAPI, selection: CargoSelection, rules: DispatchRules, mode: DispatchMode): Map<CargoKey, Float> =
        selection.quantities.keys
            .filter { rules.allows(it, mode) }
            .associateWith { selection.quantityFor(it, CargoRules.quantity(cargo, it)) }
            .filterValues { it > 0f }

    /** The lines of [manifest] a market may buy; protected commodities and special items go to storage instead. */
    fun sellable(manifest: List<ManifestLine>): Map<CargoKey, Float> {
        val rules = saleRules()
        return manifest.filter { rules.allows(it.key, DispatchMode.SELL) }.associate { it.key to it.quantity }
    }

    /** What [fleet] burns in fuel and supplies flying from [from] to [to], in credits. */
    fun burnCost(fleet: CampaignFleetAPI, from: SectorEntityToken, to: SectorEntityToken): Float {
        val costs = StarsectorTradeMarkets.forFaction(Global.getSector().playerFaction).unitCosts()
        return DispatchEstimates.tripCost(
            RouteLocationCalculator.getTravelDays(from, to), Misc.getDistanceLY(from, to),
            fleet.logistics.totalSuppliesPerDay, fleet.logistics.fuelCostPerLightYear, costs.supplies, costs.fuel,
        )
    }

    /** Markets whose storage the player may use: own colonies and markets where storage was rented. */
    fun storageMarkets(): List<MarketAPI> =
        Global.getSector().economy.marketsCopy.filter { it.primaryEntity != null && Misc.playerHasStorageAccess(it) }

    fun nearestStorage(from: SectorEntityToken): MarketAPI? =
        storageMarkets().minByOrNull { RouteLocationCalculator.getTravelDays(from, it.primaryEntity) }

    /** Markets ranked by what the player keeps from selling [items] picked up at [pickup] by [carrier]. */
    fun rankMarkets(carrier: Carrier, pickup: SectorEntityToken, items: Map<CargoKey, Float>): List<MarketChoice> {
        val markets = Markets.tradeable(Global.getSector().playerFaction).associateBy { it.id }
        val units = items.values.sum()
        val toPickup = carrier.daysTo(pickup)
        return DispatchEstimates.rank(
            marketIds = markets.keys,
            revenueAt = { id -> revenue(markets.getValue(id), items) },
            daysTo = { id -> toPickup + RouteLocationCalculator.getTravelDays(pickup, markets.getValue(id).primaryEntity) },
            tripCostTo = { id -> carrier.tripCost(pickup, markets.getValue(id).primaryEntity, DispatchMode.SELL, units) },
            feeRate = carrier.feeRate,
        ).filter { it.estimatedRevenue > 0f }
    }

    /** The market that pays most for [items] once [fleet] has flown there; for a carrier whose market fell through. */
    fun bestBuyer(fleet: CampaignFleetAPI, items: Map<CargoKey, Float>): MarketAPI? {
        val markets = Markets.tradeable(Global.getSector().playerFaction).associateBy { it.id }
        val best = DispatchEstimates.rank(
            marketIds = markets.keys,
            revenueAt = { id -> revenue(markets.getValue(id), items) },
            daysTo = { id -> RouteLocationCalculator.getTravelDays(fleet, markets.getValue(id).primaryEntity) },
            tripCostTo = { id -> burnCost(fleet, fleet, markets.getValue(id).primaryEntity) },
            feeRate = 0f,
        ).firstOrNull { it.estimatedRevenue > 0f }
        return Markets.byId(best?.marketId)
    }

    fun revenue(market: MarketAPI, items: Map<CargoKey, Float>): Float =
        items.entries.sumOf { (key, qty) -> saleValue(market, key, qty).toDouble() }.toFloat()

    private fun saleRules() = DispatchRules(ModSettings.current.dispatch.protectedCommodities)

    /** Result of selling a manifest; lines that found no buyer keep their remaining quantity. */
    class Sale(val revenue: Float, val fee: Float, val units: Int, val goodsNames: List<String>)

    /**
     * Sells every [sellable] manifest line [market] buys: removes the goods from [fleet], pays the player
     * what is left after the carrier's [feeRate] cut and, for commodities, applies the market impact a
     * player's own sale would (vanilla `addTradeModPlus`). [Sale.revenue] is what the player received.
     */
    fun sell(fleet: CampaignFleetAPI, market: MarketAPI, manifest: List<ManifestLine>, feeRate: Float): Sale {
        val rules = saleRules()
        // The ledger rounds each entry down, so book the whole sale before the carrier takes its cut.
        val transaction = if (Economy.usesLtv) market.getSubmarket(Submarkets.SUBMARKET_OPEN)?.let {
            PlayerMarketTransaction(market, it, CoreUITradeMode.OPEN)
        } else null
        var gross = 0f
        var units = 0
        val names = ArrayList<String>()
        for (line in manifest) {
            val key = line.key
            if (!rules.allows(key, DispatchMode.SELL)) continue
            val held = minOf(line.quantity, CargoRules.quantity(fleet.cargo, key))
            val value = saleValue(market, key, held)
            if (held <= 0f || value <= 0f) continue
            fleet.cargo.removeItems(CargoRules.itemType(key.kind), CargoRules.itemData(key), held)
            if (key.kind == CargoKind.COMMODITY) {
                transaction?.sold?.addCommodity(key.id, held)
                market.getCommodityData(key.id).addTradeModPlus(
                    "tih_dispatch_sell_${Misc.genUID()}", held, BaseSubmarketPlugin.TRADE_IMPACT_DAYS,
                )
            }
            line.quantity -= held
            gross += value
            units += held.toInt()
            names += displayName(key)
        }
        fleet.cargo.removeEmptyStacks()
        if (transaction != null && gross > 0f) {
            transaction.creditValue = gross
            Economy.recordOpenTrade(transaction)
        }
        val fee = gross * feeRate.coerceIn(0f, 1f)
        val paid = gross - fee
        if (paid > 0f) PlayerTreasury.deposit(paid)
        return Sale(paid, fee, units, names)
    }
}
