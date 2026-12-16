package theinvisiblehand.procurement

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.CampaignFleetAPI
import com.fs.starfarer.api.campaign.CampaignUIAPI.CoreUITradeMode
import com.fs.starfarer.api.campaign.CargoAPI
import com.fs.starfarer.api.campaign.CargoStackAPI
import com.fs.starfarer.api.campaign.CoreUIAPI
import com.fs.starfarer.api.campaign.SectorEntityToken
import com.fs.starfarer.api.campaign.SubmarketPlugin.TransferAction
import com.fs.starfarer.api.campaign.econ.MarketAPI
import com.fs.starfarer.api.campaign.econ.SubmarketAPI
import com.fs.starfarer.api.campaign.listeners.ListenerUtil
import com.fs.starfarer.api.fleet.FleetMemberAPI
import com.fs.starfarer.api.impl.campaign.DModManager
import com.fs.starfarer.api.impl.campaign.fleets.RouteLocationCalculator
import com.fs.starfarer.api.impl.campaign.submarkets.MilitarySubmarketPlugin
import com.fs.starfarer.api.impl.campaign.submarkets.OpenMarketPlugin
import com.fs.starfarer.api.ui.HintPanelAPI
import theinvisiblehand.core.dispatch.CargoKey
import theinvisiblehand.core.dispatch.CargoKind
import theinvisiblehand.core.dispatch.CargoRoom
import theinvisiblehand.core.procurement.CatalogEntry
import theinvisiblehand.core.procurement.CatalogTab
import theinvisiblehand.core.procurement.Offer
import theinvisiblehand.core.procurement.OrderLine
import theinvisiblehand.core.procurement.PurchasePlanner
import theinvisiblehand.game.CargoRules
import theinvisiblehand.game.Markets
import theinvisiblehand.text.Text

/** Goods of one kind on sale somewhere: what the window shows and the planner buys from. */
class GoodsListing(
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
)

/** Everything the player's task groups may buy, read when the procurement window opens. Not saved. */
class StockListing(
    val entries: List<CatalogEntry>,
    val goods: Map<String, GoodsListing>,
    val ships: Map<String, ShipListing>,
    /** Days from the task group to each market. */
    val daysTo: Map<String, Float>,
)

/**
 * Reads what markets sell, with the prices the player would pay there. Only open and military markets
 * count, each as far as it would open to the player with the transponder on; black markets never do.
 */
object Stock {
    private val playerFaction get() = Global.getSector().playerFaction
    private val log = Global.getLogger(Stock::class.java)

    /**
     * The trade screen a submarket's isEnabled check expects, as the player would see it with the
     * transponder on. It has no hint panel, so a check that asks for one counts as closed. A plain object:
     * the game forbids reflection, java.lang.reflect.Proxy included, to mod code.
     */
    private val openTradeScreen = object : CoreUIAPI {
        override fun getTradeMode(): CoreUITradeMode = CoreUITradeMode.OPEN

        override fun getHintPanel(): HintPanelAPI = throw UnsupportedOperationException("no hint panel")
    }

    /** Markets an order may buy at. */
    fun markets(): List<MarketAPI> = Markets.tradeable(playerFaction)

    /** The submarkets of [market] an order may buy at. */
    fun submarkets(market: MarketAPI): List<SubmarketAPI> = market.submarketsCopy.filter { sub ->
        val plugin = sub.plugin
        when {
            plugin.isBlackMarket || plugin.isHidden || plugin.isFreeTransfer -> false
            plugin !is OpenMarketPlugin && plugin !is MilitarySubmarketPlugin -> false
            else -> try {
                plugin.isEnabled(openTradeScreen)
            } catch (e: RuntimeException) {
                false
            }
        }
    }

    /**
     * Brings the stock of [market] up to date, as the game does when the player opens its trade screen;
     * weapons and ships are restocked only once their interval has passed.
     */
    fun refresh(market: MarketAPI) {
        for (sub in submarkets(market)) {
            // Some mods' listeners assume the player is docked; one failing must not cost the others their stock.
            try {
                sub.plugin.updateCargoPrePlayerInteraction()
                ListenerUtil.reportSubmarketCargoAndShipsUpdated(sub)
            } catch (e: RuntimeException) {
                log.warn("Could not refresh ${sub.specId} at ${market.id}", e)
            }
        }
    }

    /** Refreshes every market and lists what they sell; days are measured from [fleet]. */
    fun scan(fleet: CampaignFleetAPI): StockListing {
        val daysTo = HashMap<String, Float>()
        val goodsOffers = LinkedHashMap<CargoKey, MutableList<Offer>>()
        val samples = HashMap<CargoKey, CargoStackAPI>()
        val ships = LinkedHashMap<String, ShipListing>()
        val started = System.nanoTime()
        for (market in markets()) {
            refresh(market)
            daysTo[market.id] = RouteLocationCalculator.getTravelDays(fleet, market.primaryEntity)
            for (sub in submarkets(market)) {
                val cargo = sub.cargo
                for (stack in cargo.stacksCopy) {
                    val key = CargoRules.keyOf(stack) ?: continue
                    if (stack.size < 1f || !mayBuy(sub, stack)) continue
                    val price = if (key.kind == CargoKind.COMMODITY) commodityPrice(market, sub, key.id, 1f) else itemUnitPrice(stack, sub)
                    goodsOffers.getOrPut(key) { ArrayList() } += Offer(market.id, sub.specId, OrderLine.goodsLineId(key), stack.size.toInt(), price)
                    samples.putIfAbsent(key, stack)
                }
                for (member in cargo.mothballedShips?.membersListCopy.orEmpty()) {
                    if (sub.plugin.isIllegalOnSubmarket(member, TransferAction.PLAYER_BUY)) continue
                    ships[OrderLine.shipLineId(member.id)] = ShipListing(
                        member, market.id, market.name, sub.specId, shipPrice(member, sub), DModManager.getNumDMods(member.variant),
                    )
                }
            }
        }
        val goods = LinkedHashMap<String, GoodsListing>()
        val entries = ArrayList<CatalogEntry>()
        for ((key, offers) in goodsOffers) {
            val stack = samples.getValue(key)
            val listing = GoodsListing(key, sampleCargo(key), stack.displayName, unitRoom(key), offers)
            val lineId = OrderLine.goodsLineId(key)
            goods[lineId] = listing
            entries += CatalogEntry(
                lineId, tabOf(stack), listing.name, searchText(stack),
                offers.minOf { it.unitPrice }, offers.sumOf { it.available }, offers.map { it.marketId }.distinct().size,
                offers.minOf { daysTo.getValue(it.marketId) },
            )
        }
        for ((lineId, ship) in ships) {
            entries += CatalogEntry(
                lineId, CatalogTab.SHIPS, shipName(ship.member), searchText(ship.member),
                ship.price, 1, 1, daysTo.getValue(ship.marketId),
            )
        }
        log.info("Scanned ${daysTo.size} markets in ${(System.nanoTime() - started) / 1_000_000} ms")
        return StockListing(entries, goods, ships, daysTo)
    }

    /**
     * What every market offers of the open lines now. Commodity prices are taken at the quantity a market
     * would sell: what is still wanted, as far as it fits into [room]. A ship line is offered its own ship
     * while that is listed, otherwise the cheapest ship of the same base hull at each submarket.
     */
    fun offers(lines: Collection<OrderLine>, room: CargoRoom, markets: Collection<MarketAPI> = markets()): List<Offer> {
        val open = lines.filter { it.open > 0 }
        if (open.isEmpty()) return emptyList()
        val fits = open.associate { line -> line.id to (line.key?.let { PurchasePlanner.unitsFitting(room, unitRoom(it)) } ?: Int.MAX_VALUE) }
        // Ships another line picked are not anyone's replacement.
        val picked = lines.filter { it.isShip }.map { it.itemId }.toSet()
        val listed = open.filter { it.isShip && listedShip(it) != null }.map { it.id }.toSet()
        val out = ArrayList<Offer>()
        for (market in markets) {
            for (sub in submarkets(market)) {
                for (line in open) {
                    val offer = when {
                        !line.isShip -> goodsOffer(market, sub, line, fits.getValue(line.id))
                        line.id in listed -> listedOffer(market, sub, line)
                        else -> replacement(market, sub, line, picked)?.let { (_, price) -> Offer(market.id, sub.specId, line.id, 1, price) }
                    }
                    offer?.let { out += it }
                }
            }
        }
        return out
    }

    /** The ship [line] names, where it is listed, while the player may buy it there. */
    fun listedShip(line: OrderLine): Pair<SubmarketAPI, FleetMemberAPI>? {
        val market = Markets.byId(line.marketId) ?: return null
        for (sub in submarkets(market)) {
            val member = ship(sub, line.itemId) ?: continue
            return if (sub.plugin.isIllegalOnSubmarket(member, TransferAction.PLAYER_BUY)) null else sub to member
        }
        return null
    }

    private fun listedOffer(market: MarketAPI, sub: SubmarketAPI, line: OrderLine): Offer? {
        if (line.marketId != market.id) return null
        val member = ship(sub, line.itemId) ?: return null
        if (sub.plugin.isIllegalOnSubmarket(member, TransferAction.PLAYER_BUY)) return null
        return Offer(market.id, sub.specId, line.id, 1, shipPrice(member, sub))
    }

    /** The cheapest ship of [line]'s base hull at [sub] the player may buy, and its price; ships in [picked] excluded. */
    fun replacement(market: MarketAPI, sub: SubmarketAPI, line: OrderLine, picked: Set<String>): Pair<FleetMemberAPI, Float>? =
        sub.cargo.mothballedShips?.membersListCopy.orEmpty()
            .filter { it.hullSpec.baseHullId == line.data && it.id !in picked && !sub.plugin.isIllegalOnSubmarket(it, TransferAction.PLAYER_BUY) }
            .map { it to shipPrice(it, sub) }
            .minByOrNull { it.second }

    private fun goodsOffer(market: MarketAPI, sub: SubmarketAPI, line: OrderLine, fits: Int): Offer? {
        val key = line.key ?: return null
        val stack = stack(sub.cargo, key) ?: return null
        if (stack.size < 1f || !mayBuy(sub, stack)) return null
        val available = stack.size.toInt()
        val price = if (key.kind == CargoKind.COMMODITY) {
            val quantity = minOf(available, line.open, fits).coerceAtLeast(1)
            commodityPrice(market, sub, key.id, quantity.toFloat()) / quantity
        } else {
            itemUnitPrice(stack, sub)
        }
        return Offer(market.id, sub.specId, line.id, available, price)
    }

    /** The price of [quantity] units of the goods of [stack] at [sub], tariff included. */
    fun price(market: MarketAPI, sub: SubmarketAPI, stack: CargoStackAPI, quantity: Int): Float =
        if (stack.isCommodityStack) commodityPrice(market, sub, stack.commodityId, quantity.toFloat()) else itemUnitPrice(stack, sub) * quantity

    fun ship(sub: SubmarketAPI, memberId: String): FleetMemberAPI? =
        sub.cargo.mothballedShips?.membersListCopy?.firstOrNull { it.id == memberId }

    fun stack(cargo: CargoAPI, key: CargoKey): CargoStackAPI? =
        cargo.stacksCopy.firstOrNull { !it.isNull && CargoRules.keyOf(it) == key }

    fun mayBuy(sub: SubmarketAPI, stack: CargoStackAPI): Boolean =
        if (stack.isCommodityStack) {
            !sub.plugin.isIllegalOnSubmarket(stack.commodityId, TransferAction.PLAYER_BUY)
        } else {
            !sub.plugin.isIllegalOnSubmarket(stack, TransferAction.PLAYER_BUY)
        }

    // --- prices: the formulas of the game's trade screen, tariff added -------------------------

    fun commodityPrice(market: MarketAPI, sub: SubmarketAPI, commodityId: String, quantity: Float): Float =
        market.getSupplyPrice(commodityId, quantity.toDouble(), true) * (1f + tariff(sub))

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

    private fun tariff(sub: SubmarketAPI): Float = sub.tariff.coerceIn(0f, 1f)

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
