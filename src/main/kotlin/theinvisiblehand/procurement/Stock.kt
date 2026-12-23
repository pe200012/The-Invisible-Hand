package theinvisiblehand.procurement

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.CampaignFleetAPI
import com.fs.starfarer.api.campaign.CampaignUIAPI.CoreUITradeMode
import com.fs.starfarer.api.campaign.CargoAPI
import com.fs.starfarer.api.campaign.CargoStackAPI
import com.fs.starfarer.api.campaign.CoreUIAPI
import com.fs.starfarer.api.campaign.SectorEntityToken
import com.fs.starfarer.api.campaign.SubmarketPlugin
import com.fs.starfarer.api.campaign.SubmarketPlugin.TransferAction
import com.fs.starfarer.api.campaign.econ.MarketAPI
import com.fs.starfarer.api.campaign.econ.SubmarketAPI
import com.fs.starfarer.api.fleet.FleetMemberAPI
import com.fs.starfarer.api.impl.campaign.DModManager
import com.fs.starfarer.api.impl.campaign.fleets.RouteLocationCalculator
import com.fs.starfarer.api.impl.campaign.submarkets.BaseSubmarketPlugin
import com.fs.starfarer.api.impl.campaign.submarkets.BlackMarketPlugin
import com.fs.starfarer.api.impl.campaign.submarkets.MilitarySubmarketPlugin
import com.fs.starfarer.api.impl.campaign.submarkets.OpenMarketPlugin
import com.fs.starfarer.api.ui.HintPanelAPI
import com.fs.starfarer.api.ui.UIPanelAPI
import theinvisiblehand.core.dispatch.CargoKey
import theinvisiblehand.core.dispatch.CargoKind
import theinvisiblehand.core.dispatch.CargoRoom
import theinvisiblehand.core.procurement.CatalogEntry
import theinvisiblehand.core.procurement.CatalogTab
import theinvisiblehand.core.procurement.Offer
import theinvisiblehand.core.procurement.OrderLine
import theinvisiblehand.core.procurement.PurchasePlanner
import theinvisiblehand.game.BlackMarketTariff
import theinvisiblehand.game.CargoRules
import theinvisiblehand.game.Economy
import theinvisiblehand.game.Markets
import theinvisiblehand.game.StarsectorTradeMarkets
import theinvisiblehand.game.TradeBooks
import theinvisiblehand.game.TravelTime
import theinvisiblehand.text.Text

internal val SubmarketAPI.blackMarket: Boolean get() = plugin is BlackMarketPlugin

/** Goods of one kind on sale somewhere: what the window shows and the planner buys from. */
data class GoodsListing(
    val key: CargoKey,
    /** A one-unit stack, for the icon and the game's own tooltip. */
    val sample: CargoAPI,
    val name: String,
    val unitRoom: CargoRoom,
    val offers: List<Offer>,
)

/** One ship on sale. */
class ShipListing(
    val member: FleetMemberAPI,
    val marketId: String,
    val marketName: String,
    val submarketId: String,
    val price: Float,
    val dMods: Int,
    val blackMarket: Boolean,
)

/**
 * The legal catalog plus a combined catalog whose black-market stock is refreshed and read only
 * when the player first checks the Black markets box.
 */
class StockListing(private val legal: StockCatalog, withBlackMarkets: () -> StockCatalog) {
    private val all by lazy(withBlackMarkets)

    fun catalog(allowBlackMarkets: Boolean): StockCatalog = if (allowBlackMarkets) all else legal
}

class StockCatalog(
    val entries: List<CatalogEntry>,
    val goods: Map<String, GoodsListing>,
    val ships: Map<String, ShipListing>,
    /** Travel days from the task group to each market, keyed by market ID. */
    val daysTo: Map<String, Float>,
)

/** Open, military and optional black-market offers at the prices the player pays with the transponder on. */
object Stock {
    private val playerFaction get() = Global.getSector().playerFaction
    private val log = Global.getLogger(Stock::class.java)

    // CoreUIAPI extends UIPanelAPI as of 0.98.5a. The game forbids reflection-based proxies.
    private val openTradeScreen: CoreUIAPI by lazy {
        object : CoreUIAPI, UIPanelAPI by Global.getSettings().createCustom(1f, 1f, null) {
            override fun getTradeMode(): CoreUITradeMode = CoreUITradeMode.OPEN

            override fun getHintPanel(): HintPanelAPI = throw UnsupportedOperationException("no hint panel")
        }
    }

    /** Markets an order may buy at. */
    fun markets(): List<MarketAPI> = Markets.tradeable(playerFaction)

    /** The submarkets of [market] an order may buy at. */
    fun submarkets(market: MarketAPI, allowBlackMarkets: Boolean): List<SubmarketAPI> = market.submarketsCopy.filter { sub ->
        val plugin = sub.plugin
        isSubmarketAllowed(
            isHidden = plugin.isHidden,
            isFreeTransfer = plugin.isFreeTransfer,
            isBlackMarketPlugin = plugin is BlackMarketPlugin,
            isOtherBlackMarket = plugin.isBlackMarket,
            isOpenOrMilitary = plugin is OpenMarketPlugin || plugin is MilitarySubmarketPlugin,
            allowBlackMarkets = allowBlackMarkets,
            isEnabled = {
                try {
                    plugin.isEnabled(openTradeScreen)
                } catch (e: RuntimeException) {
                    false
                }
            },
        )
    }

    internal fun isSubmarketAllowed(
        isHidden: Boolean,
        isFreeTransfer: Boolean,
        isBlackMarketPlugin: Boolean,
        isOtherBlackMarket: Boolean,
        isOpenOrMilitary: Boolean,
        allowBlackMarkets: Boolean,
        isEnabled: () -> Boolean,
    ): Boolean = when {
        isHidden || isFreeTransfer -> false
        isBlackMarketPlugin -> allowBlackMarkets && isEnabled()
        isOtherBlackMarket -> false
        !isOpenOrMilitary -> false
        else -> isEnabled()
    }

    /**
     * Brings the stock of [market] up to date, as the game does when the player opens its trade screen;
     * weapons and ships are restocked only once their interval has passed.
     */
    fun refresh(market: MarketAPI, allowBlackMarkets: Boolean) {
        for (sub in submarkets(market, allowBlackMarkets)) TradeBooks.refresh(sub)
    }

    internal fun shouldRefresh(plugin: SubmarketPlugin): Boolean =
        plugin !is BaseSubmarketPlugin || plugin.okToUpdateShipsAndWeapons()

    internal fun refreshIfDue(sub: SubmarketAPI, refresh: (SubmarketAPI) -> Unit = TradeBooks::refresh): Boolean =
        if (shouldRefresh(sub.plugin)) {
            refresh(sub)
            true
        } else {
            false
        }

    /** Refreshes open and military stock only when due and measures travel from [fleet] once for both catalogs. */
    fun scan(fleet: CampaignFleetAPI): StockListing {
        val markets = markets()
        val scale = TravelTime.scale(fleet)
        val daysTo = markets.associate { it.id to RouteLocationCalculator.getTravelDays(fleet, it.primaryEntity) * scale }
        val legal = catalog(markets, daysTo)
        return StockListing(legal) { catalog(markets, daysTo, legal) }
    }

    private fun catalog(markets: List<MarketAPI>, daysTo: Map<String, Float>, legal: StockCatalog? = null): StockCatalog {
        val black = legal != null
        val goodsOffers = LinkedHashMap<CargoKey, MutableList<Offer>>()
        val samples = HashMap<CargoKey, CargoStackAPI>()
        val ships = LinkedHashMap<String, ShipListing>()
        val started = System.nanoTime()
        for (market in markets) {
            for (sub in submarkets(market, allowBlackMarkets = black)) {
                if (sub.blackMarket != black) continue
                val refreshed = refreshIfDue(sub)
                val cargo = sub.cargo
                val plugin = sub.plugin
                val seenCommodities = HashSet<String>()
                for (stack in cargo.stacksCopy) {
                    val key = CargoRules.keyOf(stack) ?: continue
                    if (key.kind == CargoKind.COMMODITY) {
                        seenCommodities += key.id
                        if (!mayBuy(sub, stack)) continue
                        val available = StarsectorTradeMarkets.estimatedCommodityShelf(market, sub, key.id, stack.size)
                        if (available < 1) continue
                        val price = commodityPrice(market, sub, key.id, 1f)
                        goodsOffers.getOrPut(key) { ArrayList() } += Offer(
                            market.id, sub.specId, OrderLine.goodsLineId(key), available, price, sub.blackMarket,
                        )
                        samples.putIfAbsent(key, stack)
                    } else {
                        if (stack.size < 1f || !mayBuy(sub, stack)) continue
                        val price = itemUnitPrice(stack, sub)
                        goodsOffers.getOrPut(key) { ArrayList() } += Offer(
                            market.id, sub.specId, OrderLine.goodsLineId(key), stack.size.toInt(), price, sub.blackMarket,
                        )
                        samples.putIfAbsent(key, stack)
                    }
                }
                if (!refreshed && plugin is BaseSubmarketPlugin) {
                    for (com in market.commoditiesCopy) {
                        if (com.id in seenCommodities) continue
                        val spec = com.commodity ?: continue
                        if (spec.isMeta || spec.isNonEcon) continue
                        if (!plugin.shouldHaveCommodity(com)) continue
                        val key = CargoKey(CargoKind.COMMODITY, com.id)
                        val sample = samples[key] ?: sampleCargo(key).stacksCopy.firstOrNull() ?: continue
                        if (!mayBuy(sub, sample)) continue
                        val available = StarsectorTradeMarkets.estimatedCommodityShelf(market, sub, com.id, 0f)
                        if (available < 1) continue
                        goodsOffers.getOrPut(key) { ArrayList() } += Offer(
                            market.id, sub.specId, OrderLine.goodsLineId(key), available, commodityPrice(market, sub, com.id, 1f), sub.blackMarket,
                        )
                        samples.putIfAbsent(key, sample)
                    }
                }
                for (member in cargo.mothballedShips?.membersListCopy.orEmpty()) {
                    if (sub.plugin.isIllegalOnSubmarket(member, TransferAction.PLAYER_BUY)) continue
                    ships[OrderLine.shipLineId(member.id)] = ShipListing(
                        member, market.id, market.name, sub.specId, shipPrice(member, sub), DModManager.getNumDMods(member.variant), sub.blackMarket,
                    )
                }
            }
        }
        val goods = LinkedHashMap(legal?.goods.orEmpty())
        val entries = legal?.entries.orEmpty().associateByTo(LinkedHashMap()) { it.lineId }
        for ((key, added) in goodsOffers) {
            val lineId = OrderLine.goodsLineId(key)
            val stack = samples.getValue(key)
            val prior = goods[lineId]
            val listing = prior?.copy(offers = prior.offers + added)
                ?: GoodsListing(key, sampleCargo(key), stack.displayName, unitRoom(key), added)
            val offers = listing.offers
            goods[lineId] = listing
            val price = entries[lineId]?.unitPrice ?: added.minOf { it.unitPrice }
            entries[lineId] = CatalogEntry(
                lineId, tabOf(stack), listing.name, searchText(stack), price, offers.sumOf { it.available },
                offers.map { it.marketId }.distinct().size, offers.minOf { daysTo.getValue(it.marketId) },
            )
        }
        for ((lineId, ship) in ships) {
            entries[lineId] = CatalogEntry(
                lineId, CatalogTab.SHIPS, shipName(ship.member), searchText(ship.member),
                ship.price, 1, 1, daysTo.getValue(ship.marketId),
            )
        }
        log.info("Scanned ${daysTo.size} markets in ${(System.nanoTime() - started) / 1_000_000} ms")
        return StockCatalog(entries.values.toList(), goods, legal?.ships.orEmpty() + ships, daysTo)
    }

    /**
     * What every market offers of the open lines now. Commodity prices are taken at the quantity a market
     * would sell: what is still wanted, as far as it fits into [room]. A ship line is offered its own ship
     * while that is listed, otherwise the cheapest ship of the same base hull at each submarket.
     */
    fun offers(lines: Collection<OrderLine>, room: CargoRoom, allowBlackMarkets: Boolean): List<Offer> {
        val open = lines.filter { it.open > 0 }
        if (open.isEmpty()) return emptyList()
        val fits = open.associate { line -> line.id to (line.key?.let { PurchasePlanner.unitsFitting(room, unitRoom(it)) } ?: Int.MAX_VALUE) }
        // Ships another line picked are not anyone's replacement.
        val picked = lines.filter { it.isShip }.map { it.itemId }.toSet()
        val listed = open.filter { it.isShip && listedShip(it, allowBlackMarkets) != null }.map { it.id }.toSet()
        val replacementsByHull = open.filter { it.isShip && it.id !in listed }.groupingBy { it.data }.eachCount()
        val out = ArrayList<Offer>()
        for (market in markets()) {
            for (sub in submarkets(market, allowBlackMarkets)) {
                for (line in open) {
                    when {
                        !line.isShip -> goodsOffer(market, sub, line, fits.getValue(line.id))?.let { out += it }
                        line.id in listed -> listedOffer(market, sub, line)?.let { out += it }
                        else -> {
                            val limit = replacementsByHull[line.data] ?: 1
                            for ((member, price) in replacements(sub, line, picked, limit)) {
                                out += Offer(
                                    market.id, sub.specId, line.id, 1, price, sub.blackMarket,
                                    replacement = true, exclusiveId = member.id,
                                )
                            }
                        }
                    }
                }
            }
        }
        return out
    }

    /** The ship [line] names, where it is listed, while the player may buy it there. */
    fun listedShip(line: OrderLine, allowBlackMarkets: Boolean): Pair<SubmarketAPI, FleetMemberAPI>? {
        val market = Markets.byId(line.marketId) ?: return null
        for (sub in submarkets(market, allowBlackMarkets)) {
            val member = ship(sub, line.itemId) ?: continue
            return if (sub.plugin.isIllegalOnSubmarket(member, TransferAction.PLAYER_BUY)) null else sub to member
        }
        return null
    }

    private fun listedOffer(market: MarketAPI, sub: SubmarketAPI, line: OrderLine): Offer? {
        if (line.marketId != market.id) return null
        val member = ship(sub, line.itemId) ?: return null
        if (sub.plugin.isIllegalOnSubmarket(member, TransferAction.PLAYER_BUY)) return null
        return Offer(market.id, sub.specId, line.id, 1, shipPrice(member, sub), sub.blackMarket, exclusiveId = member.id)
    }

    /** Up to [limit] cheapest ships of [line]'s base hull at [sub] the player may buy, with prices; ships in [picked] excluded. */
    fun replacements(
        sub: SubmarketAPI,
        line: OrderLine,
        picked: Set<String>,
        limit: Int = Int.MAX_VALUE,
    ): List<Pair<FleetMemberAPI, Float>> =
        sub.cargo.mothballedShips?.membersListCopy.orEmpty()
            .filter { it.hullSpec.baseHullId == line.data && it.id !in picked && !sub.plugin.isIllegalOnSubmarket(it, TransferAction.PLAYER_BUY) }
            .map { it to shipPrice(it, sub) }
            .sortedBy { it.second }
            .take(limit)

    /** The cheapest ship of [line]'s base hull at [sub] the player may buy, and its price; ships in [picked] excluded. */
    fun replacement(sub: SubmarketAPI, line: OrderLine, picked: Set<String>): Pair<FleetMemberAPI, Float>? =
        replacements(sub, line, picked, limit = 1).firstOrNull()

    private fun goodsOffer(market: MarketAPI, sub: SubmarketAPI, line: OrderLine, fits: Int): Offer? {
        val key = line.key ?: return null
        val stack = stack(sub.cargo, key)
        if (key.kind == CargoKind.COMMODITY) {
            val sample = stack ?: sampleCargo(key).stacksCopy.firstOrNull() ?: return null
            if (!mayBuy(sub, sample)) return null
            val current = stack?.size ?: 0f
            val available = StarsectorTradeMarkets.estimatedCommodityShelf(market, sub, key.id, current)
            if (available < 1) return null
            val quantity = minOf(available, line.open, fits).coerceAtLeast(1)
            val price = commodityPrice(market, sub, key.id, quantity.toFloat()) / quantity
            return Offer(market.id, sub.specId, line.id, available, price, sub.blackMarket)
        }
        if (stack == null || stack.size < 1f || !mayBuy(sub, stack)) return null
        return Offer(market.id, sub.specId, line.id, stack.size.toInt(), itemUnitPrice(stack, sub), sub.blackMarket)
    }

    /** The price of [quantity] units of the goods of [stack] at [sub], tariff included. */
    fun price(market: MarketAPI, sub: SubmarketAPI, stack: CargoStackAPI, quantity: Int): Float =
        if (stack.isCommodityStack) commodityPrice(market, sub, stack.commodityId, quantity.toFloat()) else itemUnitPrice(stack, sub) * quantity

    fun ship(sub: SubmarketAPI, memberId: String): FleetMemberAPI? =
        sub.cargo.mothballedShips?.membersListCopy?.firstOrNull { it.id == memberId }

    fun stack(cargo: CargoAPI, key: CargoKey): CargoStackAPI? =
        cargo.stacksCopy.firstOrNull { !it.isNull && CargoRules.keyOf(it) == key }

    fun mayBuy(sub: SubmarketAPI, stack: CargoStackAPI): Boolean =
        try {
            !sub.plugin.isIllegalOnSubmarket(stack, TransferAction.PLAYER_BUY)
        } catch (e: RuntimeException) {
            false
        }

    // --- prices: the formulas of the game's trade screen, tariff added -------------------------

    fun commodityPrice(market: MarketAPI, sub: SubmarketAPI, commodityId: String, quantity: Float): Float =
        Economy.price(market, commodityId, quantity, selling = false) * (1f + tariff(sub))

    fun itemUnitPrice(stack: CargoStackAPI, sub: SubmarketAPI): Float {
        val settings = Global.getSettings()
        val mult = if (stack.isWeaponStack || stack.isFighterWingStack) {
            settings.getFloat("shipWeaponBuyPriceMult")
        } else {
            settings.getFloat("nonEconItemBuyPriceMult")
        }
        return stack.baseValuePerUnit * mult * (1f + tariff(sub))
    }

    fun shipPrice(member: FleetMemberAPI, sub: SubmarketAPI): Float = member.baseBuyValue * (1f + tariff(sub))

    private fun tariff(sub: SubmarketAPI): Float =
        if (sub.blackMarket) BlackMarketTariff.withTransponder(sub.market) else sub.tariff.coerceIn(0f, 1f)

    // --- names and search ------------------------------------------------------------------------

    fun shipName(member: FleetMemberAPI): String = member.hullSpec.hullNameWithDashClass

    private fun tabOf(stack: CargoStackAPI): CatalogTab = when {
        stack.isWeaponStack -> CatalogTab.WEAPONS
        stack.isFighterWingStack -> CatalogTab.FIGHTERS
        stack.isSpecialStack -> CatalogTab.ITEMS
        else -> CatalogTab.COMMODITIES
    }

    private fun searchText(stack: CargoStackAPI): String {
        val words = arrayListOf(stack.displayName, CargoRules.keyOf(stack)?.id.orEmpty())
        stack.weaponSpecIfWeapon?.let { spec ->
            words += listOf(spec.manufacturer.orEmpty(), spec.size.displayName, spec.type.displayName, spec.primaryRoleStr.orEmpty())
            words += Text.get("proc.weaponSize.${spec.size.name}")
            words += Text.get("proc.weaponType.${spec.type.name}")
        }
        stack.fighterWingSpecIfWing?.let { spec ->
            words += listOf(spec.wingName.orEmpty(), spec.roleDesc.orEmpty(), spec.variant?.hullSpec?.manufacturer.orEmpty())
        }
        stack.hullModSpecIfHullMod?.let { spec -> words += listOf(spec.displayName.orEmpty(), spec.manufacturer.orEmpty()) }
        stack.specialDataIfSpecial?.data?.let { words += it }
        return words.joinToString(" ").lowercase()
    }

    private fun searchText(member: FleetMemberAPI): String {
        val hull = member.hullSpec
        val words = listOf(
            hull.hullNameWithDashClass, hull.nameWithDesignationWithDashClass, hull.hullId, hull.baseHullId,
            hull.manufacturer.orEmpty(), hull.hullSize.name, Text.get("proc.hullSize.${hull.hullSize.name}"),
            member.variant.displayName.orEmpty(), member.shipName.orEmpty(),
        )
        return words.joinToString(" ").lowercase()
    }

    private fun sampleCargo(key: CargoKey): CargoAPI {
        val cargo = Global.getFactory().createCargo(true)
        cargo.addItems(CargoRules.itemType(key.kind), CargoRules.itemData(key), 1f)
        return cargo
    }

    /** The room one unit takes: cargo space, tank space for fuel, berths for crew and marines. */
    fun unitRoom(key: CargoKey): CargoRoom = CargoRules.load(mapOf(key to 1f))

    /** Where [market] is, for travel estimates. */
    fun entity(marketId: String): SectorEntityToken? = Markets.byId(marketId)?.primaryEntity
}
