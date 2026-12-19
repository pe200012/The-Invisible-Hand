package theinvisiblehand.game

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.CampaignFleetAPI
import com.fs.starfarer.api.campaign.CampaignUIAPI.CoreUITradeMode
import com.fs.starfarer.api.campaign.CargoAPI
import com.fs.starfarer.api.campaign.FactionAPI
import com.fs.starfarer.api.campaign.PlayerMarketTransaction
import com.fs.starfarer.api.campaign.SectorEntityToken
import com.fs.starfarer.api.campaign.SubmarketPlugin
import com.fs.starfarer.api.campaign.SubmarketPlugin.PlayerEconomyImpactMode
import com.fs.starfarer.api.campaign.econ.MarketAPI
import com.fs.starfarer.api.campaign.econ.SubmarketAPI
import com.fs.starfarer.api.impl.campaign.fleets.RouteLocationCalculator
import com.fs.starfarer.api.impl.campaign.ids.Commodities
import com.fs.starfarer.api.impl.campaign.ids.Conditions
import com.fs.starfarer.api.impl.campaign.ids.Submarkets
import com.fs.starfarer.api.impl.campaign.submarkets.BlackMarketPlugin
import com.fs.starfarer.api.util.Misc
import theinvisiblehand.config.ModSettings
import theinvisiblehand.core.autotrade.CommodityTrade
import theinvisiblehand.core.autotrade.TradeFleet
import theinvisiblehand.core.autotrade.TradeMarkets
import theinvisiblehand.core.time.NEVER
import theinvisiblehand.core.time.daysSinceOrInfinity
import theinvisiblehand.core.trade.CommodityInfo
import theinvisiblehand.core.trade.CommodityQuote
import theinvisiblehand.core.trade.MarketView
import theinvisiblehand.core.trade.PriceModel
import theinvisiblehand.core.trade.TravelModel
import theinvisiblehand.core.trade.UnitCosts

/**
 * [TradeMarkets] for fleets of one faction. Keeps a market snapshot that is rebuilt every
 * `cacheRefreshDays` and a travel-time cache between markets; neither is saved.
 */
class StarsectorTradeMarkets private constructor(private val factionId: String) : TradeMarkets {

    private var snapshot: List<MarketView>? = null
    private var snapshotTakenAt: Long = NEVER

    private val faction: FactionAPI get() = Global.getSector().getFaction(factionId)

    override fun snapshot(): List<MarketView> {
        val cached = snapshot
        if (cached != null && CampaignClock.daysSinceOrInfinity(snapshotTakenAt) <= ModSettings.current.behavior.cacheRefreshDays) {
            return cached
        }
        val fresh = buildSnapshot()
        snapshot = fresh
        snapshotTakenAt = CampaignClock.now()
        return fresh
    }

    override fun invalidateSnapshot() {
        snapshot = null
    }

    override fun commodities(): Collection<CommodityInfo> = tradeableCommodities()

    override fun unitCosts(): UnitCosts {
        val economy = Global.getSector().economy
        return UnitCosts(
            supplies = economy.getCommoditySpec(Commodities.SUPPLIES)?.basePrice ?: 30f,
            fuel = economy.getCommoditySpec(Commodities.FUEL)?.basePrice ?: 25f,
        )
    }

    override fun prices(): PriceModel = LivePrices

    override fun travelFor(fleet: TradeFleet): TravelModel = FleetTravel((fleet as StarsectorTradeFleet).fleet)

    override fun isAccessible(marketId: String): Boolean = Markets.isTradeable(Markets.byId(marketId), faction)

    private fun blackMarket(market: MarketAPI): SubmarketAPI? = market.submarketsCopy.firstOrNull {
        it.plugin is BlackMarketPlugin && !it.plugin.isHidden && !it.plugin.isFreeTransfer
    }

    private fun acceptsContraband(market: MarketAPI, allowBlackMarkets: Boolean) =
        allowBlackMarkets && blackMarket(market) != null

    override fun liveQuote(marketId: String, commodityId: String, allowBlackMarkets: Boolean): CommodityQuote? =
        Markets.byId(marketId)?.let { quote(it, commodityId, allowBlackMarkets) }

    private fun quote(market: MarketAPI, id: String, allowBlackMarkets: Boolean): CommodityQuote? {
        val black = market.isIllegal(id)
        if (black && !acceptsContraband(market, allowBlackMarkets)) return null
        val stock = Economy.stock(market.getCommodityData(id))
        return CommodityQuote(
            unitBuyPrice = Markets.buyPrice(market, id, 1f, payTariffs(), black),
            unitSellPrice = Markets.sellPrice(market, id, 1f, payTariffs(), black),
            excess = stock.excess,
            deficit = stock.deficit,
            supplied = stock.supplied,
            demanded = stock.demanded,
            blackMarket = black,
        )
    }

    override fun nearestAccessible(fleet: TradeFleet): String? =
        Markets.nearest((fleet as StarsectorTradeFleet).fleet)?.id

    override fun marketName(marketId: String): String = Markets.byId(marketId)?.name ?: marketId

    override fun recordTrade(trade: CommodityTrade) {
        val market = Markets.byId(trade.marketId) ?: return
        val sub = if (trade.blackMarket) blackMarket(market) else market.getSubmarket(Submarkets.SUBMARKET_OPEN)
        val transaction = PlayerMarketTransaction(market, sub ?: return, CoreUITradeMode.OPEN)
        val cargo = if (trade.sale) transaction.sold else transaction.bought
        cargo.addCommodity(trade.commodityId, trade.quantity)
        transaction.creditValue = if (trade.sale) trade.credits else -trade.credits
        TradeBooks.recordAutoTrade(transaction)
        if (!trade.blackMarket) Economy.recordOpenTrade(transaction)
    }

    /**
     * Open-market purchases count in full even though vanilla limits the player's impact to
     * surplus. Up to that point this matches v1's cap. Beyond it, prices rise so the fleet cannot
     * keep trading the same price gap forever.
     *
     * On the black market vanilla allows purchases to consume surplus only. A plugin that also
     * counts purchases against supply can let the fleet cause a shortage.
     */
    override fun applyBuyImpact(marketId: String, commodityId: String, quantity: Float, blackMarket: Boolean) {
        if (quantity <= 0f) return
        val market = Markets.byId(marketId) ?: return
        val data = market.getCommodityData(commodityId) ?: return
        val id = impactId("buy", commodityId)
        if (blackMarket && !countsPurchases(blackMarket(market)?.plugin)) {
            data.addTradeModPlus(id, -quantity, impactDays())
        } else {
            data.addTradeModMinus(id, -quantity, impactDays())
        }
    }

    /** Both venues add the full sale to the market's supply. */
    override fun applySellImpact(marketId: String, commodityId: String, quantity: Float) {
        val data = Markets.byId(marketId)?.getCommodityData(commodityId) ?: return
        if (quantity > 0f) data.addTradeModPlus(impactId("sell", commodityId), quantity, impactDays())
    }

    override fun offload(fleet: TradeFleet, marketId: String, allowBlackMarkets: Boolean): List<CommodityTrade> {
        val market = Markets.byId(marketId) ?: return emptyList()
        val campaignFleet = (fleet as StarsectorTradeFleet).fleet
        val cargo = campaignFleet.cargo
        val storage = storageNear(campaignFleet, market) ?: Global.getSector().playerFleet.cargo
        val sales = ArrayList<CommodityTrade>()
        for (stack in cargo.stacksCopy) {
            if (!CargoRules.isLooseCommodity(stack)) continue
            val id = stack.commodityId ?: continue
            val quantity = stack.size
            val black = market.isIllegal(id)
            if (black && !acceptsContraband(market, allowBlackMarkets)) {
                storage.addCommodity(id, quantity)
                cargo.removeCommodity(id, quantity)
                continue
            }
            val price = Markets.sellPrice(market, id, quantity, payTariffs(), black)
            cargo.removeCommodity(id, quantity)
            sales += CommodityTrade(marketId, id, quantity, price, sale = true, blackMarket = black)
        }
        CargoRules.moveItems(cargo, storage)
        cargo.removeEmptyStacks()
        return sales
    }

    // --- snapshot ------------------------------------------------------------------------------

    private fun buildSnapshot(): List<MarketView> {
        val commodities = tradeableCommodities().map { it.id }
        val unitsPerLy = Misc.getUnitsPerLightYear()
        return Markets.tradeable(faction).map { market ->
            val quotes = HashMap<String, CommodityQuote>(commodities.size)
            for (id in commodities) {
                quotes[id] = quote(market, id, allowBlackMarkets = true) ?: continue
            }
            val hyper = market.locationInHyperspace
            MarketView(
                id = market.id,
                name = market.name,
                size = market.size,
                systemId = market.starSystem?.id,
                hyperX = hyper.x / unitsPerLy,
                hyperY = hyper.y / unitsPerLy,
                disrupted = market.hasCondition(TRADE_DISRUPTION_CONDITION) || market.hasCondition(Conditions.BLOCKADED),
                quotes = quotes,
            )
        }
    }

    private fun storageNear(fleet: CampaignFleetAPI, market: MarketAPI): CargoAPI? {
        if (market.hasSubmarket(Submarkets.SUBMARKET_STORAGE)) return market.getSubmarket(Submarkets.SUBMARKET_STORAGE).cargo
        return Global.getSector().economy.marketsCopy
            .filter { it.primaryEntity != null && it.hasSubmarket(Submarkets.SUBMARKET_STORAGE) }
            .minByOrNull { Misc.getDistanceLY(fleet, it.primaryEntity) }
            ?.getSubmarket(Submarkets.SUBMARKET_STORAGE)?.cargo
    }

    private fun impactId(action: String, commodityId: String) = "tih_trade_${action}_${commodityId}_${Misc.genUID()}"

    private fun impactDays() = ModSettings.current.behavior.tradeModDurationDays

    /** Player prices for whole quantities, read live. */
    private object LivePrices : PriceModel {
        override fun buyTotal(marketId: String, commodityId: String, quantity: Int): Float =
            Markets.byId(marketId)?.let { Markets.buyPrice(it, commodityId, quantity.toFloat(), payTariffs(), it.isIllegal(commodityId)) } ?: Float.MAX_VALUE

        override fun sellTotal(marketId: String, commodityId: String, quantity: Int): Float =
            Markets.byId(marketId)?.let { Markets.sellPrice(it, commodityId, quantity.toFloat(), payTariffs(), it.isIllegal(commodityId)) } ?: 0f
    }

    /** Travel estimates from one fleet; market-to-market values are shared through [TravelCache]. */
    private class FleetTravel(private val fleet: CampaignFleetAPI) : TravelModel {
        private val fromFleetDays = HashMap<String, Float>()
        private val fromFleetLy = HashMap<String, Float>()

        override fun daysFromFleet(marketId: String) = fromFleetDays.getOrPut(marketId) {
            entity(marketId)?.let { RouteLocationCalculator.getTravelDays(fleet, it) } ?: UNREACHABLE
        }

        override fun lyFromFleet(marketId: String) = fromFleetLy.getOrPut(marketId) {
            entity(marketId)?.let { Misc.getDistanceLY(fleet, it) } ?: UNREACHABLE
        }

        override fun days(fromMarketId: String, toMarketId: String) = TravelCache.days(fromMarketId, toMarketId)

        override fun ly(fromMarketId: String, toMarketId: String) = TravelCache.ly(fromMarketId, toMarketId)
    }

    companion object {
        private const val TRADE_DISRUPTION_CONDITION = "event_trade_disruption"
        internal const val UNREACHABLE = 1e6f
        private val byFaction = HashMap<String, StarsectorTradeMarkets>()

        internal fun countsPurchases(plugin: SubmarketPlugin?): Boolean = when (plugin?.playerEconomyImpactMode) {
            PlayerEconomyImpactMode.BOTH, PlayerEconomyImpactMode.PLAYER_BUY_ONLY -> true
            else -> false
        }

        private fun payTariffs() = ModSettings.current.behavior.payTariffs

        fun forFaction(faction: FactionAPI): StarsectorTradeMarkets = byFaction.getOrPut(faction.id) { StarsectorTradeMarkets(faction.id) }

        /** Drops every cache, e.g. after loading a save or changing settings. */
        fun resetCaches() {
            byFaction.clear()
            TravelCache.clear()
        }

        fun entity(marketId: String): SectorEntityToken? = Markets.byId(marketId)?.primaryEntity

        fun tradeableCommodities(): List<CommodityInfo> {
            val economy = Global.getSector().economy
            return economy.allCommodityIds.mapNotNull { id ->
                val spec = economy.getCommoditySpec(id) ?: return@mapNotNull null
                if (spec.isPersonnel || spec.isMeta || spec.isNonEcon || spec.hasTag("nontradeable")) return@mapNotNull null
                CommodityInfo(id, spec.cargoSpace, storedAsFuel = spec.isFuel)
            }
        }
    }
}

/** Market-to-market travel times; markets barely move, so the values are cached (LRU, bounded by settings). */
internal object TravelCache {
    private val days = lru()
    private val ly = lru()

    fun days(from: String, to: String): Float = days.getOrPut("$from|$to") {
        val a = StarsectorTradeMarkets.entity(from)
        val b = StarsectorTradeMarkets.entity(to)
        if (a == null || b == null) StarsectorTradeMarkets.UNREACHABLE else RouteLocationCalculator.getTravelDays(a, b)
    }

    fun ly(from: String, to: String): Float = ly.getOrPut("$from|$to") {
        val a = StarsectorTradeMarkets.entity(from)
        val b = StarsectorTradeMarkets.entity(to)
        if (a == null || b == null) StarsectorTradeMarkets.UNREACHABLE else Misc.getDistanceLY(a, b)
    }

    fun clear() {
        days.clear()
        ly.clear()
    }

    private fun lru() = object : LinkedHashMap<String, Float>(1024, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Float>?): Boolean =
            size > ModSettings.current.behavior.travelCacheMaxEntries
    }
}
