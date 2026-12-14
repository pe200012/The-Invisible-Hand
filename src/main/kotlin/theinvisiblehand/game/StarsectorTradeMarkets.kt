package theinvisiblehand.game

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.CampaignFleetAPI
import com.fs.starfarer.api.campaign.CargoAPI
import com.fs.starfarer.api.campaign.FactionAPI
import com.fs.starfarer.api.campaign.SectorEntityToken
import com.fs.starfarer.api.campaign.econ.MarketAPI
import com.fs.starfarer.api.impl.campaign.fleets.RouteLocationCalculator
import com.fs.starfarer.api.impl.campaign.ids.Commodities
import com.fs.starfarer.api.impl.campaign.ids.Conditions
import com.fs.starfarer.api.impl.campaign.ids.Submarkets
import com.fs.starfarer.api.util.Misc
import theinvisiblehand.config.ModSettings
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
import kotlin.math.min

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

    override fun excess(marketId: String, commodityId: String): Int =
        Markets.byId(marketId)?.getCommodityData(commodityId)?.excessQuantity ?: 0

    override fun deficit(marketId: String, commodityId: String): Int =
        Markets.byId(marketId)?.getCommodityData(commodityId)?.deficitQuantity ?: 0

    override fun hasSupply(marketId: String, commodityId: String): Boolean {
        val market = Markets.byId(marketId) ?: return false
        return !market.isIllegal(commodityId) && market.getCommodityData(commodityId).available > 0
    }

    override fun hasDemand(marketId: String, commodityId: String): Boolean {
        val market = Markets.byId(marketId) ?: return false
        return !market.isIllegal(commodityId) && market.getCommodityData(commodityId).maxDemand > 0
    }

    override fun nearestAccessible(fleet: TradeFleet): String? =
        Markets.nearest((fleet as StarsectorTradeFleet).fleet)?.id

    override fun marketName(marketId: String): String = Markets.byId(marketId)?.name ?: marketId

    /**
     * The whole purchase counts against the market's supply, like a player's own purchase. Within the
     * excess this equals v1's capped impact; beyond it, it is what makes prices rise so the same price
     * gap cannot be traded forever.
     */
    override fun applyBuyImpact(marketId: String, commodityId: String, quantity: Float) {
        val data = Markets.byId(marketId)?.getCommodityData(commodityId) ?: return
        if (quantity > 0f) data.addTradeModMinus(impactId("buy", commodityId), -quantity, impactDays())
    }

    /** The whole sale adds to the market's supply; see [applyBuyImpact]. */
    override fun applySellImpact(marketId: String, commodityId: String, quantity: Float) {
        val data = Markets.byId(marketId)?.getCommodityData(commodityId) ?: return
        if (quantity > 0f) data.addTradeModPlus(impactId("sell", commodityId), quantity, impactDays())
    }

    override fun offload(fleet: TradeFleet, marketId: String): Float {
        val market = Markets.byId(marketId) ?: return 0f
        val campaignFleet = (fleet as StarsectorTradeFleet).fleet
        val cargo = campaignFleet.cargo
        var revenue = 0f
        for (stack in cargo.stacksCopy) {
            if (!CargoRules.isLooseCommodity(stack)) continue
            val id = stack.commodityId ?: continue
            val quantity = stack.size
            val price = Markets.sellPrice(market, id, quantity, payTariffs())
            cargo.removeCommodity(id, quantity)
            revenue += price
            applySellImpact(marketId, id, quantity)
        }
        if (revenue > 0f) PlayerTreasury.deposit(revenue)
        CargoRules.moveItems(cargo, storageNear(campaignFleet, market) ?: Global.getSector().playerFleet.cargo)
        cargo.removeEmptyStacks()
        return revenue
    }

    override fun resupply(fleet: TradeFleet, marketId: String, lifetimeProfit: Double) {
        val settings = ModSettings.current.resupply
        if (lifetimeProfit < settings.minProfitBuffer) return
        val market = Markets.byId(marketId) ?: return
        val cargo = (fleet as StarsectorTradeFleet).fleet.cargo

        val suppliesThreshold = min(MAX_SUPPLIES_THRESHOLD, cargo.maxCapacity * settings.suppliesThreshold)
        if (cargo.supplies < suppliesThreshold) {
            val amount = suppliesThreshold * settings.suppliesTarget
            val price = Markets.buyPrice(market, Commodities.SUPPLIES, amount, payTariffs())
            if (amount > 0f && PlayerTreasury.withdraw(price)) cargo.addSupplies(amount)
        }
        if (cargo.fuel < cargo.maxFuel * settings.fuelThreshold) {
            val amount = (cargo.maxFuel * settings.fuelTarget - cargo.fuel).coerceAtLeast(0f)
            val price = Markets.buyPrice(market, Commodities.FUEL, amount, payTariffs())
            if (amount > 0f && PlayerTreasury.withdraw(price)) cargo.addFuel(amount)
        }
    }

    // --- snapshot ------------------------------------------------------------------------------

    private fun buildSnapshot(): List<MarketView> {
        val commodities = tradeableCommodities().map { it.id }
        val unitsPerLy = Misc.getUnitsPerLightYear()
        val withTariff = payTariffs()
        return Markets.tradeable(faction).map { market ->
            val quotes = HashMap<String, CommodityQuote>(commodities.size)
            for (id in commodities) {
                if (market.isIllegal(id)) continue // the open market will not trade it
                val data = market.getCommodityData(id)
                quotes[id] = CommodityQuote(
                    unitBuyPrice = Markets.buyPrice(market, id, 1f, withTariff),
                    unitSellPrice = Markets.sellPrice(market, id, 1f, withTariff),
                    excess = data.excessQuantity,
                    deficit = data.deficitQuantity,
                    supplied = data.available > 0,
                    demanded = data.maxDemand > 0,
                )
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
            Markets.byId(marketId)?.let { Markets.buyPrice(it, commodityId, quantity.toFloat(), payTariffs()) } ?: Float.MAX_VALUE

        override fun sellTotal(marketId: String, commodityId: String, quantity: Int): Float =
            Markets.byId(marketId)?.let { Markets.sellPrice(it, commodityId, quantity.toFloat(), payTariffs()) } ?: 0f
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
        private const val MAX_SUPPLIES_THRESHOLD = 200f
        private const val TRADE_DISRUPTION_CONDITION = "event_trade_disruption"
        internal const val UNREACHABLE = 1e6f
        private val byFaction = HashMap<String, StarsectorTradeMarkets>()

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
