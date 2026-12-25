package theinvisiblehand.dispatch

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.CampaignFleetAPI
import com.fs.starfarer.api.campaign.CampaignUIAPI.CoreUITradeMode
import com.fs.starfarer.api.campaign.CargoAPI
import com.fs.starfarer.api.campaign.CargoStackAPI
import com.fs.starfarer.api.campaign.PlayerMarketTransaction
import com.fs.starfarer.api.campaign.SectorEntityToken
import com.fs.starfarer.api.campaign.SubmarketPlugin.TransferAction
import com.fs.starfarer.api.campaign.econ.MarketAPI
import com.fs.starfarer.api.impl.campaign.fleets.RouteLocationCalculator
import com.fs.starfarer.api.impl.campaign.ids.Submarkets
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
import theinvisiblehand.game.GameMode
import theinvisiblehand.game.Markets
import theinvisiblehand.game.PlayerTreasury
import theinvisiblehand.game.StarsectorTradeMarkets
import theinvisiblehand.game.TradeBooks
import theinvisiblehand.game.TradeOrigin
import theinvisiblehand.game.TravelTime

/** Prices and sales for dispatched loot, using the same prices the player would get in person. */
object DispatchPricing {
    private val log = Global.getLogger(DispatchPricing::class.java)

    /** True when [market]'s open market exists and legally accepts [key] for [TransferAction.PLAYER_SELL]. */
    fun canSellOnOpenMarket(market: MarketAPI, key: CargoKey, stack: CargoStackAPI? = null): Boolean {
        if (!saleRules().allows(key, DispatchMode.SELL)) return false
        val sub = market.getSubmarket(Submarkets.SUBMARKET_OPEN) ?: return false
        if (sub.plugin.isHidden || sub.plugin.isFreeTransfer) return false
        val sample = stack ?: sampleStack(key) ?: return false
        return try {
            !sub.plugin.isIllegalOnSubmarket(sample, TransferAction.PLAYER_SELL)
        } catch (e: RuntimeException) {
            false
        }
    }

    /** What [quantity] of [key] sells for at [market]'s open market; zero when refused or unsellable. */
    fun saleValue(market: MarketAPI, key: CargoKey, quantity: Float): Float =
        saleValue(market, key, quantity, stack = null)

    fun saleValue(market: MarketAPI, key: CargoKey, quantity: Float, stack: CargoStackAPI?): Float {
        if (quantity <= 0f || !canSellOnOpenMarket(market, key, stack)) return 0f
        val afterTariff = 1f - Markets.tariff(market)
        return when (key.kind) {
            CargoKind.COMMODITY -> Markets.sellPrice(market, key.id, quantity, withTariff = true)
            CargoKind.WEAPON -> computeItemSaleValue(
                baseValue = Global.getSettings().getWeaponSpec(key.id)?.baseValue ?: 0f,
                quantity = quantity,
                sellPriceMult = GameMode.weaponFighterSellPriceMult(),
                afterTariff = afterTariff,
            )
            CargoKind.FIGHTER -> computeItemSaleValue(
                baseValue = Global.getSettings().getFighterWingSpec(key.id)?.baseValue ?: 0f,
                quantity = quantity,
                sellPriceMult = GameMode.weaponFighterSellPriceMult(),
                afterTariff = afterTariff,
            )
            CargoKind.SPECIAL -> 0f
        }
    }

    internal fun computeItemSaleValue(baseValue: Float, quantity: Float, sellPriceMult: Float, afterTariff: Float): Float {
        if (quantity <= 0f || baseValue <= 0f || sellPriceMult <= 0f || afterTariff <= 0f) return 0f
        return baseValue * quantity * sellPriceMult * afterTariff
    }

    internal fun computeCommoditySaleValue(demandPrice: Float, commoditySellMult: Float, personnelSellMult: Float, afterTariff: Float): Float {
        if (demandPrice <= 0f || commoditySellMult <= 0f || personnelSellMult <= 0f || afterTariff <= 0f) return 0f
        return demandPrice * commoditySellMult * personnelSellMult * afterTariff
    }

    private fun sampleStack(key: CargoKey): CargoStackAPI? {
        val cargo = Global.getFactory().createCargo(true)
        cargo.addItems(CargoRules.itemType(key.kind), CargoRules.itemData(key), 1f)
        return cargo.stacksCopy.firstOrNull { !it.isNull }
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
            TravelTime.days(fleet, from, to), Misc.getDistanceLY(from, to),
            fleet.logistics.totalSuppliesPerDay, fleet.logistics.fuelCostPerLightYear, costs.supplies, costs.fuel,
        )
    }

    /** Markets whose storage the player may use: own colonies and markets where storage was rented. */
    fun storageMarkets(): List<MarketAPI> =
        Global.getSector().economy.marketsCopy.filter { it.primaryEntity != null && Misc.playerHasStorageAccess(it) }

    fun nearestStorage(from: SectorEntityToken): MarketAPI? =
        storageMarkets().minByOrNull { RouteLocationCalculator.getTravelDays(from, it.primaryEntity) }

    /** Markets ranked by what the player keeps from selling [items] picked up at [pickup] by [carrier]. */
    fun rankMarkets(
        carrier: Carrier,
        pickup: SectorEntityToken,
        items: Map<CargoKey, Float>,
        direct: Boolean = false,
    ): List<MarketChoice> {
        val markets = Markets.tradeable(Global.getSector().playerFaction).associateBy { it.id }
        val samples = items.keys.associateWith { sampleStack(it) }
        val units = items.values.sum()
        val toPickup = carrier.daysTo(pickup)
        val scale = TravelTime.scale(carrier.fleet)
        return DispatchEstimates.rank(
            marketIds = markets.keys,
            revenueAt = { id -> revenue(markets.getValue(id), items, samples) },
            daysTo = { id -> toPickup + RouteLocationCalculator.getTravelDays(pickup, markets.getValue(id).primaryEntity) * scale },
            tripCostTo = { id ->
                val market = markets.getValue(id)
                if (direct) LootDispatchManager.directPremium(carrier.fleet, market, items).toFloat()
                else carrier.tripCost(pickup, market.primaryEntity, DispatchMode.SELL, units)
            },
            feeRate = carrier.feeRate,
        ).filter { it.estimatedRevenue > 0f }
    }

    /** The market that pays most for [items] once [fleet] has flown there; for a carrier whose market fell through. */
    fun bestBuyer(fleet: CampaignFleetAPI, items: Map<CargoKey, Float>): MarketAPI? {
        val markets = Markets.tradeable(Global.getSector().playerFaction).associateBy { it.id }
        val samples = items.keys.associateWith { sampleStack(it) }
        val scale = TravelTime.scale(fleet)
        val best = DispatchEstimates.rank(
            marketIds = markets.keys,
            revenueAt = { id -> revenue(markets.getValue(id), items, samples) },
            daysTo = { id -> RouteLocationCalculator.getTravelDays(fleet, markets.getValue(id).primaryEntity) * scale },
            tripCostTo = { id -> burnCost(fleet, fleet, markets.getValue(id).primaryEntity) },
            feeRate = 0f,
        ).firstOrNull { it.estimatedRevenue > 0f }
        return Markets.byId(best?.marketId)
    }

    fun revenue(market: MarketAPI, items: Map<CargoKey, Float>): Float =
        revenue(market, items, samples = null)

    private fun revenue(market: MarketAPI, items: Map<CargoKey, Float>, samples: Map<CargoKey, CargoStackAPI?>?): Float =
        items.entries.sumOf { (key, qty) -> saleValue(market, key, qty, samples?.get(key)).toDouble() }.toFloat()

    private fun saleRules() = DispatchRules(ModSettings.current.dispatch.protectedCommodities)

    /** Result of selling a manifest; lines that found no buyer keep their remaining quantity. */
    class Sale(
        val revenue: Float,
        val fee: Float,
        val units: Int,
        val goodsNames: List<String>,
        val reportUnknown: Boolean = false,
    )

    /** The market records the full sale. Only the player's proceeds are reduced by the carrier's fee. */
    fun sell(
        fleet: CampaignFleetAPI,
        market: MarketAPI,
        manifest: List<ManifestLine>,
        feeRate: Float,
        origin: TradeOrigin = TradeOrigin.DISPATCH,
    ): Sale {
        val rules = saleRules()
        val sub = market.getSubmarket(Submarkets.SUBMARKET_OPEN) ?: return Sale(0f, 0f, 0, emptyList())
        TradeBooks.refresh(sub)
        val transaction = PlayerMarketTransaction(market, sub, CoreUITradeMode.OPEN)
        var gross = 0f
        var units = 0
        var skippedIllegal = 0
        val names = ArrayList<String>()
        for (line in manifest) {
            val key = line.key
            if (!rules.allows(key, DispatchMode.SELL)) continue
            val held = minOf(line.quantity, CargoRules.quantity(fleet.cargo, key))
            if (held <= 0f) continue
            val stack = fleet.cargo.stacksCopy.firstOrNull { !it.isNull && CargoRules.keyOf(it) == key } ?: continue
            if (!canSellOnOpenMarket(market, key, stack)) {
                skippedIllegal++
                continue
            }
            if (saleValue(market, key, held, stack) <= 0f) continue
            val moved = CargoRules.move(fleet.cargo, sub.cargo, key, held)
            if (moved <= 0f) continue
            val value = saleValue(market, key, moved, stack)
            transaction.sold.addItems(CargoRules.itemType(key.kind), CargoRules.itemData(key), moved)
            line.quantity = (line.quantity - moved).coerceAtLeast(0f)
            gross += value
            units += moved.toInt()
            names += displayName(key)
        }
        fleet.cargo.removeEmptyStacks()
        val fee = gross * feeRate.coerceIn(0f, 1f)
        val paid = gross - fee
        if (paid > 0f) PlayerTreasury.deposit(paid)
        var reportUnknown = false
        if (gross > 0f) {
            transaction.creditValue = gross
            reportUnknown = TradeBooks.report(transaction, origin) == TradeBooks.ReportResult.PLUGIN_FAILED
        }
        if (units > 0 || skippedIllegal > 0 || reportUnknown) {
            log.info(
                "Dispatch sale ${StarsectorTradeMarkets.diagTag(market.id)} fleet=${fleet.name}[${fleet.id}] " +
                    "units=$units gross=${Math.round(gross)} fee=${Math.round(fee)} paid=${Math.round(paid)} skippedIllegal=$skippedIllegal reportUnknown=$reportUnknown",
            )
        }
        return Sale(paid, fee, units, names, reportUnknown)
    }
}
