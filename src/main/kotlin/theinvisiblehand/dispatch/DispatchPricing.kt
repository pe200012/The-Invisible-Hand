package theinvisiblehand.dispatch

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.CampaignFleetAPI
import com.fs.starfarer.api.campaign.CargoAPI
import com.fs.starfarer.api.campaign.econ.MarketAPI
import com.fs.starfarer.api.impl.campaign.fleets.RouteLocationCalculator
import com.fs.starfarer.api.impl.campaign.submarkets.BaseSubmarketPlugin
import com.fs.starfarer.api.util.Misc
import theinvisiblehand.core.dispatch.CargoKey
import theinvisiblehand.core.dispatch.CargoKind
import theinvisiblehand.core.dispatch.CargoSelection
import theinvisiblehand.core.dispatch.DispatchEstimates
import theinvisiblehand.core.dispatch.DispatchMode
import theinvisiblehand.core.dispatch.DispatchRules
import theinvisiblehand.core.dispatch.ManifestLine
import theinvisiblehand.core.dispatch.MarketChoice
import theinvisiblehand.game.CargoRules
import theinvisiblehand.game.Markets
import theinvisiblehand.game.PlayerTreasury
import theinvisiblehand.game.StarsectorTradeMarkets

/** Prices and sales for dispatched loot, using the same prices the player would get in person. */
object DispatchPricing {

    /** What [quantity] of [key] sells for at [market]; zero when the market does not buy it. */
    fun saleValue(market: MarketAPI, key: CargoKey, quantity: Float): Float {
        if (quantity <= 0f) return 0f
        val afterTariff = (1f - market.tariff.modifiedValue).coerceIn(0f, 1f)
        return when (key.kind) {
            CargoKind.COMMODITY -> market.getDemandPrice(key.id, quantity.toDouble(), true)
            CargoKind.WEAPON -> (Global.getSettings().getWeaponSpec(key.id)?.baseValue ?: 0f) * quantity * afterTariff
            CargoKind.FIGHTER -> (Global.getSettings().getFighterWingSpec(key.id)?.baseValue ?: 0f) * quantity * afterTariff
            CargoKind.SPECIAL -> 0f
        }
    }

    fun displayName(key: CargoKey): String = when (key.kind) {
        CargoKind.COMMODITY -> Global.getSector().economy.getCommoditySpec(key.id)?.name ?: key.id
        CargoKind.WEAPON -> Global.getSettings().getWeaponSpec(key.id)?.weaponName ?: key.id
        CargoKind.FIGHTER -> Global.getSettings().getFighterWingSpec(key.id)?.wingName ?: key.id
        CargoKind.SPECIAL -> key.id
    }

    /** The selected stacks [mode] may take, limited to what [cargo] holds. */
    fun selectedItems(cargo: CargoAPI, selection: CargoSelection, rules: DispatchRules, mode: DispatchMode): Map<CargoKey, Float> =
        selection.quantities.keys
            .filter { rules.allows(it, mode) }
            .associateWith { selection.quantityFor(it, CargoRules.quantity(cargo, it)) }
            .filterValues { it > 0f }

    /** Markets whose storage the player may use: own colonies and markets where storage was rented. */
    fun storageMarkets(): List<MarketAPI> =
        Global.getSector().economy.marketsCopy.filter { it.primaryEntity != null && Misc.playerHasStorageAccess(it) }

    /** What the player pays for sending [fleet] to [market]: the supplies and fuel it burns on the way. */
    fun tripCost(fleet: CampaignFleetAPI, market: MarketAPI): Float {
        val entity = market.primaryEntity ?: return 0f
        val costs = StarsectorTradeMarkets.forFaction(Global.getSector().playerFaction).unitCosts()
        return DispatchEstimates.tripCost(
            days = RouteLocationCalculator.getTravelDays(fleet, entity),
            ly = Misc.getDistanceLY(fleet, entity),
            suppliesPerDay = fleet.logistics.totalSuppliesPerDay,
            fuelPerLy = fleet.logistics.fuelCostPerLightYear,
            supplyUnitCost = costs.supplies,
            fuelUnitCost = costs.fuel,
        )
    }

    /** Markets ranked by estimated profit of selling [items] after [fleet] flies there. */
    fun rankMarkets(fleet: CampaignFleetAPI, items: Map<CargoKey, Float>): List<MarketChoice> {
        val markets = Markets.tradeable(Global.getSector().playerFaction).associateBy { it.id }
        val costs = StarsectorTradeMarkets.forFaction(Global.getSector().playerFaction).unitCosts()
        return DispatchEstimates.rank(
            marketIds = markets.keys,
            revenueAt = { id -> items.entries.sumOf { (key, qty) -> saleValue(markets.getValue(id), key, qty).toDouble() }.toFloat() },
            daysTo = { id -> RouteLocationCalculator.getTravelDays(fleet, markets.getValue(id).primaryEntity) },
            lyTo = { id -> Misc.getDistanceLY(fleet, markets.getValue(id).primaryEntity) },
            suppliesPerDay = fleet.logistics.totalSuppliesPerDay,
            fuelPerLy = fleet.logistics.fuelCostPerLightYear,
            supplyUnitCost = costs.supplies,
            fuelUnitCost = costs.fuel,
        ).filter { it.estimatedRevenue > 0f }
    }

    /** Result of selling a manifest; lines that found no buyer keep their remaining quantity. */
    class Sale(val revenue: Float, val units: Int, val goodsNames: List<String>)

    /**
     * Sells every manifest line [market] buys: removes the goods from [fleet], pays the player and, for
     * commodities, applies the market impact a player's own sale would (vanilla `addTradeModPlus`).
     */
    fun sell(fleet: CampaignFleetAPI, market: MarketAPI, manifest: List<ManifestLine>): Sale {
        var revenue = 0f
        var units = 0
        val names = ArrayList<String>()
        for (line in manifest) {
            val key = line.key
            val held = minOf(line.quantity, CargoRules.quantity(fleet.cargo, key))
            val value = saleValue(market, key, held)
            if (held <= 0f || value <= 0f) continue
            fleet.cargo.removeItems(CargoRules.itemType(key.kind), CargoRules.itemData(key), held)
            if (key.kind == CargoKind.COMMODITY) {
                market.getCommodityData(key.id).addTradeModPlus(
                    "tih_dispatch_sell_${Misc.genUID()}", held, BaseSubmarketPlugin.TRADE_IMPACT_DAYS,
                )
            }
            line.quantity -= held
            revenue += value
            units += held.toInt()
            names += displayName(key)
        }
        fleet.cargo.removeEmptyStacks()
        if (revenue > 0f) PlayerTreasury.deposit(revenue)
        return Sale(revenue, units, names)
    }
}
