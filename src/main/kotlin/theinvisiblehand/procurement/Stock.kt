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
import com.fs.starfarer.api.util.Misc
import theinvisiblehand.config.ModSettings
import theinvisiblehand.core.dispatch.CargoKey
import theinvisiblehand.core.dispatch.CargoKind
import theinvisiblehand.core.dispatch.CargoRoom
import theinvisiblehand.core.procurement.CatalogEntry
import theinvisiblehand.core.procurement.CatalogTab
import theinvisiblehand.core.procurement.ChannelSnapshot
import theinvisiblehand.core.procurement.IntelSource
import theinvisiblehand.core.procurement.Offer
import theinvisiblehand.core.procurement.OrderLine
import theinvisiblehand.core.procurement.PortIntelStore
import theinvisiblehand.core.procurement.PurchasePlanner
import theinvisiblehand.core.procurement.RareQuote
import theinvisiblehand.game.BlackMarketTariff
import theinvisiblehand.game.CampaignClock
import theinvisiblehand.game.CargoRules
import theinvisiblehand.game.Economy
import theinvisiblehand.game.GameMode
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
    /** Snapshot timestamp (ms) when read from Extended Mode intel; -1 for live stock. */
    val seenAt: Long = -1L,
    /** True when the newest backing snapshot is older than `procurement.intelFreshDays`. */
    val stale: Boolean = false,
    val intelSource: IntelSource? = null,
)

/** One ship on sale (or remembered in a valid Extended Mode channel snapshot). */
class ShipListing(
    val member: FleetMemberAPI?,
    val marketId: String,
    val marketName: String,
    val submarketId: String,
    val price: Float,
    val dMods: Int,
    val blackMarket: Boolean,
    val memberId: String = member?.id.orEmpty(),
    val baseHullId: String = member?.hullSpec?.baseHullId.orEmpty(),
    val name: String = member?.let { Stock.shipName(it) }.orEmpty(),
    val fuelPerLy: Float = member?.fuelUse ?: 0f,
    val seenAt: Long = -1L,
    val stale: Boolean = false,
    val intelSource: IntelSource? = null,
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
            isEnabled = { isPluginEnabled(plugin) },
        )
    }

    internal fun isPluginEnabled(plugin: SubmarketPlugin): Boolean = try {
        plugin.isEnabled(openTradeScreen)
    } catch (e: RuntimeException) {
        false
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
     * Pure前置过滤 (pre-read gate) deciding whether rare stock in `(marketId, submarketId)` may be read.
     * Normal mode always permits live reads; Extended Mode requires a valid snapshot whose access rights
     * still match (invalidating stale-permission snapshots immediately).
     */
    internal fun shouldExposeRareSubmarket(
        extendedMode: Boolean,
        marketId: String,
        submarketId: String,
        currentFactionId: String?,
        currentCommissionFactionId: String?,
        hostile: Boolean,
        enabled: Boolean,
        portIntel: PortIntelStore,
    ): Boolean {
        if (!extendedMode) return true
        return portIntel.validSnapshot(
            marketId = marketId,
            submarketId = submarketId,
            currentFactionId = currentFactionId,
            currentCommissionFactionId = currentCommissionFactionId,
            hostile = hostile,
            enabled = enabled,
        ) != null
    }

    /** Validates and returns the live-authorized snapshot for `(market, sub)`, invalidating it immediately on drift. */
    fun validSnapshot(market: MarketAPI, sub: SubmarketAPI, portIntel: PortIntelStore = ProcurementManager.get().portIntel()): ChannelSnapshot? {
        val hostile = playerFaction.isHostileTo(market.faction)
        val enabled = !sub.plugin.isHidden && !sub.plugin.isFreeTransfer && isPluginEnabled(sub.plugin)
        return portIntel.validSnapshot(
            marketId = market.id,
            submarketId = sub.specId,
            currentFactionId = market.factionId,
            currentCommissionFactionId = Misc.getCommissionFactionId(),
            hostile = hostile,
            enabled = enabled,
        )
    }

    /**
     * Captures rare-item quotes from a single `(market, sub)` channel without touching any other submarket
     * on [market]. Never records disallowed or disabled submarkets.
     */
    fun captureChannelSnapshot(
        market: MarketAPI,
        sub: SubmarketAPI,
        source: IntelSource,
        now: Long = CampaignClock.now(),
    ): ChannelSnapshot? {
        val plugin = sub.plugin
        val allowed = isSubmarketAllowed(
            isHidden = plugin.isHidden,
            isFreeTransfer = plugin.isFreeTransfer,
            isBlackMarketPlugin = plugin is BlackMarketPlugin,
            isOtherBlackMarket = plugin.isBlackMarket,
            isOpenOrMilitary = plugin is OpenMarketPlugin || plugin is MilitarySubmarketPlugin,
            allowBlackMarkets = true,
            isEnabled = { isPluginEnabled(plugin) },
        )
        if (!allowed || playerFaction.isHostileTo(market.faction)) return null
        val quotes = ArrayList<RareQuote>()
        val cargo = sub.cargo
        for (stack in cargo.stacksCopy) {
            val key = CargoRules.keyOf(stack) ?: continue
            if (key.kind == CargoKind.COMMODITY) continue
            if (stack.size < 1f || !mayBuy(sub, stack)) continue
            val room = unitRoom(key)
            quotes += RareQuote(
                lineId = OrderLine.goodsLineId(key),
                kind = key.kind,
                itemId = key.id,
                data = key.data,
                name = stack.displayName,
                searchText = searchText(stack),
                quantity = stack.size.toInt(),
                unitPrice = itemUnitPrice(stack, sub),
                dMods = 0,
                fuelPerLy = 0f,
                blackMarket = sub.blackMarket,
                marketName = market.name,
                tabName = tabOf(stack).name,
                cargoSpace = room.cargo,
                fuelSpace = room.fuel,
                personnelSpace = room.personnel,
            )
        }
        for (member in cargo.mothballedShips?.membersListCopy.orEmpty()) {
            if (plugin.isIllegalOnSubmarket(member, TransferAction.PLAYER_BUY)) continue
            quotes += RareQuote(
                lineId = OrderLine.shipLineId(member.id),
                kind = null,
                itemId = member.id,
                data = member.hullSpec.baseHullId,
                name = shipName(member),
                searchText = searchText(member),
                quantity = 1,
                unitPrice = shipPrice(member, sub),
                dMods = DModManager.getNumDMods(member.variant),
                fuelPerLy = member.fuelUse,
                blackMarket = sub.blackMarket,
                marketName = market.name,
                tabName = CatalogTab.SHIPS.name,
            )
        }
        val commissionRequired = plugin is MilitarySubmarketPlugin && Misc.getCommissionFactionId() == market.factionId
        return ChannelSnapshot(
            marketId = market.id,
            submarketId = sub.specId,
            seenAt = now,
            source = source,
            factionId = market.factionId,
            requiresCommission = commissionRequired,
            blackMarket = sub.blackMarket,
            quotes = quotes,
        )
    }

    /**
     * Returns deterministically ordered `(marketId, submarketId)` channels eligible for wishlist polling.
     * Selects channels purely by access rights — never inspects shelves or stock presence.
     */
    fun eligibleWishChannels(allowBlackMarkets: Boolean): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        for (market in markets().sortedBy { it.id }) {
            for (sub in submarkets(market, allowBlackMarkets).sortedBy { it.specId }) {
                out += market.id to sub.specId
            }
        }
        return out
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

    /** Refreshes open and military stock only when due (normal mode) and measures travel from [fleet] once. */
    fun scan(fleet: CampaignFleetAPI): StockListing {
        val markets = markets()
        val scale = TravelTime.scale(fleet)
        val daysTo = markets.associate { it.id to RouteLocationCalculator.getTravelDays(fleet, it.primaryEntity) * scale }
        val extended = GameMode.isExtended()
        val portIntel = if (extended) ProcurementManager.get().portIntel() else null
        val legal = catalog(markets, daysTo, legal = null, extendedMode = extended, portIntel = portIntel)
        return StockListing(legal) { catalog(markets, daysTo, legal = legal, extendedMode = extended, portIntel = portIntel) }
    }

    private fun catalog(
        markets: List<MarketAPI>,
        daysTo: Map<String, Float>,
        legal: StockCatalog? = null,
        extendedMode: Boolean = false,
        portIntel: PortIntelStore? = null,
    ): StockCatalog {
        val black = legal != null
        val goodsOffers = LinkedHashMap<CargoKey, MutableList<Offer>>()
        val samples = HashMap<CargoKey, CargoStackAPI>()
        val rareMeta = HashMap<CargoKey, Triple<Long, Boolean, IntelSource>>()
        val ships = LinkedHashMap<String, ShipListing>()
        val started = System.nanoTime()
        val now = CampaignClock.now()
        val freshDays = ModSettings.current.procurement.intelFreshDays
        for (market in markets) {
            for (sub in submarkets(market, allowBlackMarkets = black)) {
                if (sub.blackMarket != black) continue
                if (extendedMode && portIntel != null) {
                    // Pre-read gate: never call refreshIfDue on unknown markets for rare procurement.
                    // Commodities remain available via shelf estimates; rare items come strictly from valid snapshots.
                    scanCommoditiesNoRefresh(market, sub, goodsOffers, samples)
                    val snap = validSnapshot(market, sub, portIntel) ?: continue
                    val stale = !snap.isFresh(now, freshDays)
                    for (quote in snap.quotes) {
                        if (quote.quantity < 1) continue
                        if (!quote.isShip) {
                            val kind = quote.kind ?: continue
                            val key = CargoKey(kind, quote.itemId, quote.data)
                            goodsOffers.getOrPut(key) { ArrayList() } += Offer(
                                market.id, sub.specId, quote.lineId, quote.quantity, quote.unitPrice, quote.blackMarket,
                            )
                            val prev = rareMeta[key]
                            if (prev == null || snap.seenAt > prev.first) {
                                rareMeta[key] = Triple(snap.seenAt, stale, snap.source)
                            }
                        } else {
                            // Never inspect live mothballedShips of unknown markets; only attach a live icon if
                            // this already-snapshotted ship still sits on the authorized shelf.
                            val liveMember = ship(sub, quote.itemId)
                            ships[quote.lineId] = ShipListing(
                                member = liveMember,
                                marketId = market.id,
                                marketName = quote.marketName,
                                submarketId = sub.specId,
                                price = quote.unitPrice,
                                dMods = quote.dMods,
                                blackMarket = quote.blackMarket,
                                memberId = quote.itemId,
                                baseHullId = quote.data.orEmpty(),
                                name = quote.name,
                                fuelPerLy = quote.fuelPerLy,
                                seenAt = snap.seenAt,
                                stale = stale,
                                intelSource = snap.source,
                            )
                        }
                    }
                    continue
                }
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
            val sampleStack = samples[key] ?: sampleCargo(key).stacksCopy.firstOrNull() ?: continue
            val prior = goods[lineId]
            val meta = rareMeta[key]
            val seenAt = maxOf(prior?.seenAt ?: -1L, meta?.first ?: -1L)
            val intelSource = if (meta != null && (prior == null || meta.first >= prior.seenAt)) meta.third else prior?.intelSource
            val stale = if (seenAt >= 0L) ((now - seenAt).coerceAtLeast(0L).toDouble() / ChannelSnapshot.MS_PER_DAY) > freshDays else false
            val listing = prior?.copy(
                offers = prior.offers + added,
                seenAt = seenAt,
                stale = stale,
                intelSource = intelSource,
            ) ?: GoodsListing(
                key, sampleCargo(key), sampleStack.displayName, unitRoom(key), added,
                seenAt = seenAt, stale = stale, intelSource = intelSource,
            )
            val offers = listing.offers
            goods[lineId] = listing
            val price = entries[lineId]?.unitPrice ?: added.minOf { it.unitPrice }
            entries[lineId] = CatalogEntry(
                lineId, tabOf(sampleStack), listing.name, searchText(sampleStack), price, offers.sumOf { it.available },
                offers.map { it.marketId }.distinct().size, offers.minOf { daysTo.getValue(it.marketId) },
            )
        }
        for ((lineId, ship) in ships) {
            val shipText = if (ship.member != null) searchText(ship.member) else "${ship.name} ${ship.baseHullId}".lowercase()
            entries[lineId] = CatalogEntry(
                lineId, CatalogTab.SHIPS, ship.name, shipText,
                ship.price, 1, 1, daysTo.getValue(ship.marketId),
            )
        }
        log.info("Scanned ${daysTo.size} markets (extended=$extendedMode) in ${(System.nanoTime() - started) / 1_000_000} ms")
        return StockCatalog(entries.values.toList(), goods, legal?.ships.orEmpty() + ships, daysTo)
    }

    /** Reads only bulk commodities without calling [refreshIfDue] or inspecting rare stacks/ships. */
    private fun scanCommoditiesNoRefresh(
        market: MarketAPI,
        sub: SubmarketAPI,
        goodsOffers: MutableMap<CargoKey, MutableList<Offer>>,
        samples: MutableMap<CargoKey, CargoStackAPI>,
    ) {
        val plugin = sub.plugin
        val seenCommodities = HashSet<String>()
        for (stack in sub.cargo.stacksCopy) {
            val key = CargoRules.keyOf(stack) ?: continue
            if (key.kind != CargoKind.COMMODITY) continue
            seenCommodities += key.id
            if (!mayBuy(sub, stack)) continue
            val available = StarsectorTradeMarkets.estimatedCommodityShelf(market, sub, key.id, stack.size)
            if (available < 1) continue
            goodsOffers.getOrPut(key) { ArrayList() } += Offer(
                market.id, sub.specId, OrderLine.goodsLineId(key), available, commodityPrice(market, sub, key.id, 1f), sub.blackMarket,
            )
            samples.putIfAbsent(key, stack)
        }
        if (plugin is BaseSubmarketPlugin) {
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
    }

    /**
     * What every market offers of the open lines now. Under Extended Mode, rare lines (ships, weapons,
     * fighters, special items/hullmods) are served STRICTLY from valid channel snapshots so unknown
     * markets never leak presence, counts, lowest price, or replacement ships.
     */
    fun offers(
        lines: Collection<OrderLine>,
        room: CargoRoom,
        allowBlackMarkets: Boolean,
        extendedMode: Boolean = GameMode.isExtended(),
        portIntel: PortIntelStore? = if (extendedMode) ProcurementManager.get().portIntel() else null,
    ): List<Offer> {
        val open = lines.filter { it.open > 0 }
        if (open.isEmpty()) return emptyList()
        val fits = open.associate { line -> line.id to (line.key?.let { PurchasePlanner.unitsFitting(room, unitRoom(it)) } ?: Int.MAX_VALUE) }
        val picked = lines.filter { it.isShip }.map { it.itemId }.toSet()
        val out = ArrayList<Offer>()
        if (extendedMode && portIntel != null) {
            val openCommodities = open.filter { !it.isShip && it.kind == CargoKind.COMMODITY }
            val openRare = open.filter { it.isShip || it.kind != CargoKind.COMMODITY }
            if (openCommodities.isNotEmpty()) {
                for (market in markets()) {
                    for (sub in submarkets(market, allowBlackMarkets)) {
                        for (line in openCommodities) {
                            goodsOffer(market, sub, line, fits.getValue(line.id))?.let { out += it }
                        }
                    }
                }
            }
            if (openRare.isNotEmpty()) {
                out += rareOffersFromSnapshots(openRare, picked, allowBlackMarkets, portIntel)
            }
            return out
        }
        val listed = open.filter { it.isShip && listedShip(it, allowBlackMarkets, extendedMode = false, portIntel = null) != null }.map { it.id }.toSet()
        val replacementsByHull = open.filter { it.isShip && it.id !in listed }.groupingBy { it.data }.eachCount()
        for (market in markets()) {
            for (sub in submarkets(market, allowBlackMarkets)) {
                for (line in open) {
                    when {
                        !line.isShip -> goodsOffer(market, sub, line, fits.getValue(line.id))?.let { out += it }
                        line.id in listed -> listedOffer(market, sub, line)?.let { out += it }
                        else -> {
                            val limit = replacementsByHull[line.data] ?: 1
                            for ((member, price) in replacements(sub, line, picked, limit, extendedMode = false, portIntel = null)) {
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

    /** Builds offers for rare goods and ships purely from live-authorized [PortIntelStore] snapshots. */
    private fun rareOffersFromSnapshots(
        openRare: List<OrderLine>,
        picked: Set<String>,
        allowBlackMarkets: Boolean,
        portIntel: PortIntelStore,
    ): List<Offer> {
        val validSnaps = ArrayList<ChannelSnapshot>()
        for (market in markets()) {
            for (sub in submarkets(market, allowBlackMarkets)) {
                val snap = validSnapshot(market, sub, portIntel) ?: continue
                validSnaps += snap
            }
        }
        val listed = openRare.filter { line ->
            line.isShip && validSnaps.any { s ->
                s.marketId == line.marketId && s.quotes.any { it.isShip && it.itemId == line.itemId }
            }
        }.map { it.id }.toSet()
        val replacementsByHull = openRare.filter { it.isShip && it.id !in listed }.groupingBy { it.data }.eachCount()
        val out = ArrayList<Offer>()
        for (snap in validSnaps) {
            for (line in openRare) {
                if (!line.isShip) {
                    val key = line.key ?: continue
                    val q = snap.quotes.firstOrNull { !it.isShip && it.kind == key.kind && it.itemId == key.id && it.data == key.data } ?: continue
                    if (q.quantity < 1) continue
                    out += Offer(snap.marketId, snap.submarketId, line.id, q.quantity, q.unitPrice, snap.blackMarket)
                } else if (line.id in listed) {
                    if (snap.marketId != line.marketId) continue
                    val q = snap.quotes.firstOrNull { it.isShip && it.itemId == line.itemId } ?: continue
                    out += Offer(snap.marketId, snap.submarketId, line.id, 1, q.unitPrice, snap.blackMarket, exclusiveId = q.itemId)
                } else {
                    val limit = replacementsByHull[line.data] ?: 1
                    val reps = snap.quotes
                        .filter { it.isShip && it.data == line.data && it.itemId !in picked }
                        .sortedBy { it.unitPrice }
                        .take(limit)
                    for (q in reps) {
                        out += Offer(
                            snap.marketId, snap.submarketId, line.id, 1, q.unitPrice, snap.blackMarket,
                            replacement = true, exclusiveId = q.itemId,
                        )
                    }
                }
            }
        }
        return out
    }

    /** The ship [line] names, where it is listed, while the player may buy it there (and has intel in Extended Mode). */
    fun listedShip(
        line: OrderLine,
        allowBlackMarkets: Boolean,
        extendedMode: Boolean = GameMode.isExtended(),
        portIntel: PortIntelStore? = if (extendedMode) ProcurementManager.get().portIntel() else null,
    ): Pair<SubmarketAPI, FleetMemberAPI>? {
        val market = Markets.byId(line.marketId) ?: return null
        for (sub in submarkets(market, allowBlackMarkets)) {
            if (extendedMode && portIntel != null && validSnapshot(market, sub, portIntel) == null) continue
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

    /** Up to [limit] cheapest ships of [line]'s base hull at [sub] the player may buy; gated by intel in Extended Mode. */
    fun replacements(
        sub: SubmarketAPI,
        line: OrderLine,
        picked: Set<String>,
        limit: Int = Int.MAX_VALUE,
        extendedMode: Boolean = GameMode.isExtended(),
        portIntel: PortIntelStore? = if (extendedMode) ProcurementManager.get().portIntel() else null,
    ): List<Pair<FleetMemberAPI, Float>> {
        if (extendedMode && portIntel != null && validSnapshot(sub.market, sub, portIntel) == null) return emptyList()
        return sub.cargo.mothballedShips?.membersListCopy.orEmpty()
            .filter { it.hullSpec.baseHullId == line.data && it.id !in picked && !sub.plugin.isIllegalOnSubmarket(it, TransferAction.PLAYER_BUY) }
            .map { it to shipPrice(it, sub) }
            .sortedBy { it.second }
            .take(limit)
    }

    /** The cheapest ship of [line]'s base hull at [sub] the player may buy, and its price; ships in [picked] excluded. */
    fun replacement(
        sub: SubmarketAPI,
        line: OrderLine,
        picked: Set<String>,
        extendedMode: Boolean = GameMode.isExtended(),
        portIntel: PortIntelStore? = if (extendedMode) ProcurementManager.get().portIntel() else null,
    ): Pair<FleetMemberAPI, Float>? =
        replacements(sub, line, picked, limit = 1, extendedMode = extendedMode, portIntel = portIntel).firstOrNull()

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
