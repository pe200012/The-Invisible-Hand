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
import com.fs.starfarer.api.combat.ShipHullSpecAPI.ShipTypeHints
import com.fs.starfarer.api.combat.WeaponAPI.AIHints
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
import theinvisiblehand.core.procurement.Catalog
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

/**
 * Static rare-item specification sourced strictly from `Global.getSettings()` without touching any
 * market, submarket, price, or stock (M22). Used to create wishes when zero snapshots exist.
 */
data class StaticWishSpec(
    val lineId: String,
    val tab: CatalogTab,
    /** Null for ship hull wishes. */
    val kind: CargoKind?,
    val specIdOrBaseHull: String,
    val data: String?,
    val name: String,
    val searchText: String,
    val spriteName: String?,
)

/** One ship on sale (or remembered as a pure snapshot DTO in Extended Mode, with [member] null). */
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
    val hullId: String = member?.hullSpec?.hullId ?: baseHullId,
    val spriteName: String? = member?.hullSpec?.spriteName,
    val hullSizeName: String? = member?.hullSpec?.hullSize?.name,
    val searchTextOverride: String? = null,
)

/**
 * The legal catalog plus a combined catalog whose black-market stock is refreshed and read only
 * when the player first checks the Black markets box. Automatically invalidates cached catalogs
 * whenever intel version or permission digest changes (M19).
 */
class StockListing(
    private var legal: StockCatalog,
    private var withBlackMarkets: () -> StockCatalog,
    val intelVersion: Int = 0,
    val accessDigest: String = "",
    private val freshnessCheck: (() -> Pair<Int, String>)? = null,
    private val rebuild: (() -> StockListing)? = null,
) {
    private var all: StockCatalog? = null
    private var activeVersion: Int = intelVersion
    private var activeDigest: String = accessDigest

    fun catalog(allowBlackMarkets: Boolean): StockCatalog {
        val check = freshnessCheck
        val redo = rebuild
        if (check != null && redo != null) {
            val (curVer, curDigest) = check()
            if (curVer != activeVersion || curDigest != activeDigest) {
                val fresh = redo()
                legal = fresh.legal
                withBlackMarkets = fresh.withBlackMarkets
                all = null
                activeVersion = fresh.activeVersion
                activeDigest = fresh.activeDigest
            }
        }
        return if (allowBlackMarkets) {
            all ?: withBlackMarkets().also { all = it }
        } else {
            legal
        }
    }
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
    /** String value shared by 0.98a and 0.98.5a (`Items.MODSPEC` constant only exists on 0.98.5a). */
    private const val MODSPEC_ITEM_ID = "modspec"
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
     * Pure pre-read gate deciding whether rare stock in `(marketId, submarketId)` may be read.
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
        currentSubmarketFactionId: String? = currentFactionId,
        currentRepOrdinal: Int = -1,
        isMilitary: Boolean = false,
    ): Boolean {
        if (!extendedMode) return true
        return portIntel.validSnapshot(
            marketId = marketId,
            submarketId = submarketId,
            currentFactionId = currentFactionId,
            currentCommissionFactionId = currentCommissionFactionId,
            hostile = hostile,
            enabled = enabled,
            currentSubmarketFactionId = currentSubmarketFactionId,
            currentRepOrdinal = currentRepOrdinal,
            isMilitary = isMilitary,
        ) != null
    }

    /**
     * Actively scans and removes every invalid or unauthorized snapshot in [portIntel], even for
     * markets or submarkets currently filtered out by [submarkets]. Never refreshes stock (M19).
     */
    fun pruneAllInvalidIntel(portIntel: PortIntelStore = ProcurementManager.get().portIntel()): Int {
        var removed = 0
        for (snap in portIntel.all().toList()) {
            val market = Markets.byId(snap.marketId)
            val sub = market?.getSubmarket(snap.submarketId)
            if (market == null || sub == null || !Markets.isTradeable(market, playerFaction)) {
                if (portIntel.invalidate(snap.marketId, snap.submarketId)) removed++
                continue
            }
            if (validSnapshot(market, sub, portIntel) == null) removed++
        }
        return removed
    }

    /**
     * Builds a deterministic digest of live access permissions across tradeable markets and their
     * submarkets without ever calling [refreshIfDue] or reading shelf cargo (M19).
     */
    fun accessDigest(allowBlackMarkets: Boolean): String {
        val commission = Misc.getCommissionFactionId().orEmpty()
        val sb = StringBuilder()
        sb.append(if (GameMode.isExtended()) "ext" else "std")
        sb.append('|').append(if (allowBlackMarkets) "bm1" else "bm0")
        sb.append('|').append(commission)
        for (market in markets().sortedBy { it.id }) {
            val hostileMarket = playerFaction.isHostileTo(market.faction)
            sb.append(';').append(market.id).append(':').append(market.factionId).append(':').append(if (hostileMarket) 1 else 0)
            for (sub in market.submarketsCopy.sortedBy { it.specId }) {
                val plugin = sub.plugin
                if (plugin.isHidden || plugin.isFreeTransfer) continue
                val isBm = plugin is BlackMarketPlugin
                if (plugin.isBlackMarket && (!isBm || !allowBlackMarkets)) continue
                if (!isBm && plugin !is OpenMarketPlugin && plugin !is MilitarySubmarketPlugin) continue
                val subFaction = sub.faction ?: market.faction
                val repOrd = subFaction?.getRelationshipLevel(playerFaction)?.ordinal ?: -1
                val hostileSub = subFaction != null && playerFaction.isHostileTo(subFaction)
                val enabled = isPluginEnabled(plugin)
                sb.append(',').append(sub.specId)
                    .append('=').append(subFaction?.id.orEmpty())
                    .append(':').append(repOrd)
                    .append(':').append(if (hostileSub) 1 else 0)
                    .append(':').append(if (enabled) 1 else 0)
            }
        }
        return sb.toString()
    }

    /**
     * Validates and returns the live-authorized snapshot for `(market, sub)`, checking submarket
     * faction, standing level, commission and per-quote military authorization without refreshing
     * shelves or reading live cargo (M19).
     */
    fun validSnapshot(market: MarketAPI, sub: SubmarketAPI, portIntel: PortIntelStore = ProcurementManager.get().portIntel()): ChannelSnapshot? {
        val subFaction = sub.faction ?: market.faction
        val subFactionId = subFaction?.id ?: market.factionId
        val commission = Misc.getCommissionFactionId()
        val hostile = playerFaction.isHostileTo(market.faction) || (subFaction != null && playerFaction.isHostileTo(subFaction))
        val isMilitary = sub.plugin is MilitarySubmarketPlugin
        val enabled = !sub.plugin.isHidden && !sub.plugin.isFreeTransfer && isPluginEnabled(sub.plugin)
        val currentRepOrdinal = subFaction?.getRelationshipLevel(playerFaction)?.ordinal ?: -1
        val snap = portIntel.validSnapshot(
            marketId = market.id,
            submarketId = sub.specId,
            currentFactionId = market.factionId,
            currentCommissionFactionId = commission,
            hostile = hostile,
            enabled = enabled,
            currentSubmarketFactionId = subFactionId,
            currentRepOrdinal = currentRepOrdinal,
            isMilitary = isMilitary,
        ) ?: return null
        if (isMilitary) {
            portIntel.retainQuotes(market.id, sub.specId) { quote ->
                isMilitaryQuoteStillAllowed(sub, quote, subFactionId, commission, currentRepOrdinal)
            }
        }
        return snap
    }

    private fun isMilitaryQuoteStillAllowed(
        sub: SubmarketAPI,
        quote: RareQuote,
        subFactionId: String,
        commissionFactionId: String?,
        currentRepOrdinal: Int,
    ): Boolean {
        if (quote.requiresCommission && commissionFactionId != subFactionId) return false
        if (quote.hasRequiredRep && quote.requiredRepOrdinal >= 0 && currentRepOrdinal >= 0 && currentRepOrdinal < quote.requiredRepOrdinal) {
            return false
        }
        if (!quote.isShip) {
            val kind = quote.kind ?: return false
            val sample = sampleCargo(CargoKey(kind, quote.itemId, quote.data)).stacksCopy.firstOrNull() ?: return false
            return mayBuy(sub, sample)
        }
        return true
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
        val subFaction = sub.faction ?: market.faction
        val subFactionId = subFaction?.id ?: market.factionId
        val hostile = playerFaction.isHostileTo(market.faction) || (subFaction != null && playerFaction.isHostileTo(subFaction))
        if (!allowed || hostile) return null
        val isMilitary = plugin is MilitarySubmarketPlugin
        val hadCommission = Misc.getCommissionFactionId() == subFactionId
        val repOrdinal = subFaction?.getRelationshipLevel(playerFaction)?.ordinal ?: -1
        val hasRep = repOrdinal >= 0
        val commissionRequired = isMilitary && hadCommission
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
                hasRequiredRep = isMilitary && hasRep,
                requiredRepOrdinal = if (isMilitary && hasRep) repOrdinal else -1,
                requiresCommission = commissionRequired,
            )
        }
        for (member in cargo.mothballedShips?.membersListCopy.orEmpty()) {
            if (plugin.isIllegalOnSubmarket(member, TransferAction.PLAYER_BUY)) continue
            val hull = member.hullSpec
            quotes += RareQuote(
                lineId = OrderLine.shipLineId(member.id),
                kind = null,
                itemId = member.id,
                data = hull.baseHullId,
                name = shipName(member),
                searchText = searchText(member),
                quantity = 1,
                unitPrice = shipPrice(member, sub),
                dMods = DModManager.getNumDMods(member.variant),
                fuelPerLy = member.fuelUse,
                blackMarket = sub.blackMarket,
                marketName = market.name,
                tabName = CatalogTab.SHIPS.name,
                hullId = hull.hullId,
                spriteName = hull.spriteName,
                hullSizeName = hull.hullSize.name,
                hasRequiredRep = isMilitary && hasRep,
                requiredRepOrdinal = if (isMilitary && hasRep) repOrdinal else -1,
                requiresCommission = commissionRequired,
            )
        }
        return ChannelSnapshot(
            marketId = market.id,
            submarketId = sub.specId,
            seenAt = now,
            source = source,
            factionId = market.factionId,
            requiresCommission = commissionRequired,
            blackMarket = sub.blackMarket,
            quotes = quotes,
            submarketFactionId = subFactionId,
            hadCommission = hadCommission,
            hasCapturedRep = hasRep,
            capturedRepOrdinal = if (hasRep) repOrdinal else -1,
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
        val extended = GameMode.isExtended()
        val portIntel = if (extended) ProcurementManager.get().portIntel() else null
        if (extended && portIntel != null) pruneAllInvalidIntel(portIntel)
        val markets = markets()
        val scale = TravelTime.scale(fleet)
        val daysTo = markets.associate { it.id to RouteLocationCalculator.getTravelDays(fleet, it.primaryEntity) * scale }
        val intelVer = portIntel?.version ?: 0
        val digest = accessDigest(allowBlackMarkets = true)
        val locked = ProcurementManager.get().lockedShipMemberIds()
        val legal = catalog(markets, daysTo, legal = null, extendedMode = extended, portIntel = portIntel, lockedMemberIds = locked)
        return StockListing(
            legal = legal,
            withBlackMarkets = {
                if (extended && portIntel != null) pruneAllInvalidIntel(portIntel)
                val freshLocked = ProcurementManager.get().lockedShipMemberIds()
                catalog(markets, daysTo, legal = legal, extendedMode = extended, portIntel = portIntel, lockedMemberIds = freshLocked)
            },
            intelVersion = intelVer,
            accessDigest = digest,
            freshnessCheck = {
                if (extended && portIntel != null) pruneAllInvalidIntel(portIntel)
                (portIntel?.version ?: 0) to accessDigest(allowBlackMarkets = true)
            },
            rebuild = { scan(fleet) },
        )
    }

    private fun catalog(
        markets: List<MarketAPI>,
        daysTo: Map<String, Float>,
        legal: StockCatalog? = null,
        extendedMode: Boolean = false,
        portIntel: PortIntelStore? = null,
        lockedMemberIds: Set<String> = emptySet(),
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
                                marketId = market.id,
                                submarketId = sub.specId,
                                lineId = quote.lineId,
                                available = quote.quantity,
                                unitPrice = quote.unitPrice,
                                blackMarket = quote.blackMarket,
                                seenAt = snap.seenAt,
                                stale = stale,
                                intelSource = snap.source,
                                marketName = quote.marketName,
                            )
                            val prev = rareMeta[key]
                            if (prev == null || snap.seenAt > prev.first) {
                                rareMeta[key] = Triple(snap.seenAt, stale, snap.source)
                            }
                        } else {
                            // Never read live mothballedShips for remote catalog views (M18).
                            // Exclude ships locked by any active procurement/transfer order or tow hold (M21).
                            if (quote.itemId in lockedMemberIds) continue
                            ships[quote.lineId] = ShipListing(
                                member = null,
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
                                hullId = quote.hullId ?: quote.data.orEmpty(),
                                spriteName = quote.spriteName,
                                hullSizeName = quote.hullSizeName,
                                searchTextOverride = quote.searchText,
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
                            marketName = market.name,
                        )
                        samples.putIfAbsent(key, stack)
                    } else {
                        if (stack.size < 1f || !mayBuy(sub, stack)) continue
                        val price = itemUnitPrice(stack, sub)
                        goodsOffers.getOrPut(key) { ArrayList() } += Offer(
                            market.id, sub.specId, OrderLine.goodsLineId(key), stack.size.toInt(), price, sub.blackMarket,
                            marketName = market.name,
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
                            marketName = market.name,
                        )
                        samples.putIfAbsent(key, sample)
                    }
                }
                for (member in cargo.mothballedShips?.membersListCopy.orEmpty()) {
                    if (member.id in lockedMemberIds) continue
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
            // Always recompute lowest price, fresh vs stale counts, and price source across merged offers (m05).
            val summary = Catalog.summarizeOffers(offers, daysTo) ?: continue
            val best = summary.bestOffer
            entries[lineId] = CatalogEntry(
                lineId = lineId,
                tab = tabOf(sampleStack),
                name = listing.name,
                searchText = searchText(sampleStack),
                unitPrice = best.unitPrice,
                stock = summary.totalStock,
                markets = summary.markets,
                days = summary.minDays,
                freshStock = summary.freshStock,
                staleStock = summary.staleStock,
                priceSeenAt = best.seenAt,
                priceStale = best.stale,
                priceBlackMarket = best.blackMarket,
                priceMarketId = best.marketId,
                priceMarketName = best.marketName ?: Markets.byId(best.marketId)?.name ?: best.marketId,
            )
        }
        val mergedShips = LinkedHashMap<String, ShipListing>()
        for ((lineId, ship) in legal?.ships.orEmpty()) {
            if (ship.memberId !in lockedMemberIds) mergedShips[lineId] = ship
        }
        for ((lineId, ship) in ships) {
            mergedShips[lineId] = ship
            val shipText = ship.searchTextOverride ?: ship.member?.let { searchText(it) } ?: "${ship.name} ${ship.baseHullId}".lowercase()
            entries[lineId] = CatalogEntry(
                lineId = lineId,
                tab = CatalogTab.SHIPS,
                name = ship.name,
                searchText = shipText,
                unitPrice = ship.price,
                stock = 1,
                markets = 1,
                days = daysTo.getValue(ship.marketId),
                freshStock = if (ship.stale) 0 else 1,
                staleStock = if (ship.stale) 1 else 0,
                priceSeenAt = ship.seenAt,
                priceStale = ship.stale,
                priceBlackMarket = ship.blackMarket,
                priceMarketId = ship.marketId,
                priceMarketName = ship.marketName,
            )
        }
        log.info("Scanned ${daysTo.size} markets (extended=$extendedMode) in ${(System.nanoTime() - started) / 1_000_000} ms")
        return StockCatalog(entries.values.toList(), goods, mergedShips, daysTo)
    }

    /**
     * Builds the static rare-item wish catalog directly from `Global.getSettings()` specs without
     * touching any market, submarket, cargo, price, or stock (M22).
     */
    fun staticWishSpecs(): List<StaticWishSpec> {
        val settings = Global.getSettings()
        val out = ArrayList<StaticWishSpec>()
        val seenHulls = HashSet<String>()
        for (hull in settings.allShipHullSpecs) {
            if (!isStaticHullAllowed(hull.hullId, hull.baseHullId, hull.baseValue, hull.hints, hull.isDHull, hull.isDefaultDHull)) continue
            if (!seenHulls.add(hull.baseHullId)) continue
            val name = hull.hullNameWithDashClass
            val text = listOf(name, hull.hullId, hull.baseHullId, hull.manufacturer.orEmpty(), hull.hullSize.name, Text.get("proc.hullSize.${hull.hullSize.name}")).joinToString(" ").lowercase()
            out += StaticWishSpec(
                lineId = "ws:ship:${hull.baseHullId}",
                tab = CatalogTab.SHIPS,
                kind = null,
                specIdOrBaseHull = hull.baseHullId,
                data = null,
                name = name,
                searchText = text,
                spriteName = hull.spriteName,
            )
        }
        for (weapon in settings.allWeaponSpecs) {
            if (weapon.weaponId.isNullOrBlank() || weapon.baseValue <= 0f) continue
            if (AIHints.SYSTEM in weapon.aiHints || weapon.hasTag("no_drop") || weapon.hasTag("hidden")) continue
            val key = CargoKey(CargoKind.WEAPON, weapon.weaponId, null)
            val text = listOf(weapon.weaponName, weapon.weaponId, weapon.manufacturer.orEmpty(), weapon.size.displayName, weapon.type.displayName, Text.get("proc.weaponSize.${weapon.size.name}"), Text.get("proc.weaponType.${weapon.type.name}")).joinToString(" ").lowercase()
            out += StaticWishSpec(
                lineId = OrderLine.goodsLineId(key),
                tab = CatalogTab.WEAPONS,
                kind = CargoKind.WEAPON,
                specIdOrBaseHull = weapon.weaponId,
                data = null,
                name = weapon.weaponName,
                searchText = text,
                spriteName = null,
            )
        }
        for (wing in settings.allFighterWingSpecs) {
            if (wing.id.isNullOrBlank() || wing.baseValue <= 0f) continue
            if (wing.hasTag("no_drop") || wing.hasTag("hidden")) continue
            val key = CargoKey(CargoKind.FIGHTER, wing.id, null)
            val text = listOf(wing.wingName, wing.id, wing.roleDesc.orEmpty()).joinToString(" ").lowercase()
            out += StaticWishSpec(
                lineId = OrderLine.goodsLineId(key),
                tab = CatalogTab.FIGHTERS,
                kind = CargoKind.FIGHTER,
                specIdOrBaseHull = wing.id,
                data = null,
                name = wing.wingName,
                searchText = text,
                spriteName = null,
            )
        }
        for (mod in settings.allHullModSpecs) {
            if (mod.id.isNullOrBlank() || mod.isHidden || mod.isHiddenEverywhere || mod.baseValue <= 0f) continue
            val key = CargoKey(CargoKind.SPECIAL, MODSPEC_ITEM_ID, mod.id)
            val text = listOf(mod.displayName, mod.id, mod.manufacturer.orEmpty()).joinToString(" ").lowercase()
            out += StaticWishSpec(
                lineId = OrderLine.goodsLineId(key),
                tab = CatalogTab.ITEMS,
                kind = CargoKind.SPECIAL,
                specIdOrBaseHull = MODSPEC_ITEM_ID,
                data = mod.id,
                name = mod.displayName,
                searchText = text,
                spriteName = null,
            )
        }
        for (spec in settings.allSpecialItemSpecs) {
            if (spec.id.isNullOrBlank() || spec.id == MODSPEC_ITEM_ID) continue
            if (spec.hasTag("no_drop") || spec.hasTag("hidden") || spec.name.isNullOrBlank()) continue
            val key = CargoKey(CargoKind.SPECIAL, spec.id, null)
            val text = listOf(spec.name, spec.id, spec.manufacturer.orEmpty()).joinToString(" ").lowercase()
            out += StaticWishSpec(
                lineId = OrderLine.goodsLineId(key),
                tab = CatalogTab.ITEMS,
                kind = CargoKind.SPECIAL,
                specIdOrBaseHull = spec.id,
                data = null,
                name = spec.name,
                searchText = text,
                spriteName = null,
            )
        }
        return out.sortedWith(compareBy({ it.tab.ordinal }, { it.name.lowercase() }))
    }

    internal fun isStaticHullAllowed(
        hullId: String?,
        baseHullId: String?,
        baseValue: Float,
        hints: Set<ShipTypeHints>,
        isDHull: Boolean,
        isDefaultDHull: Boolean,
    ): Boolean {
        if (hullId.isNullOrBlank() || baseHullId.isNullOrBlank()) return false
        if (baseValue <= 0f || isDHull || isDefaultDHull) return false
        if (hullId.endsWith("_default")) return false
        if (ShipTypeHints.UNBOARDABLE in hints || ShipTypeHints.STATION in hints || ShipTypeHints.MODULE in hints || ShipTypeHints.HIDE_IN_CODEX in hints) {
            return false
        }
        return true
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
                marketName = market.name,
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
                    marketName = market.name,
                )
                samples.putIfAbsent(key, sample)
            }
        }
    }

    /**
     * What every market offers of the open lines now. Under Extended Mode, rare lines (ships, weapons,
     * fighters, special items/hullmods) are served STRICTLY from valid channel snapshots so unknown
     * markets never leak presence, counts, lowest price, or replacement ships (M18/M21).
     */
    fun offers(
        lines: Collection<OrderLine>,
        room: CargoRoom,
        allowBlackMarkets: Boolean,
        extendedMode: Boolean = GameMode.isExtended(),
        portIntel: PortIntelStore? = if (extendedMode) ProcurementManager.get().portIntel() else null,
        lockedMemberIds: Set<String> = emptySet(),
    ): List<Offer> {
        val open = lines.filter { it.open > 0 }
        if (open.isEmpty()) return emptyList()
        val fits = open.associate { line -> line.id to (line.key?.let { PurchasePlanner.unitsFitting(room, unitRoom(it)) } ?: Int.MAX_VALUE) }
        val picked = lines.filter { it.isShip }.map { it.itemId }.toSet() + lockedMemberIds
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
                out += rareOffersFromSnapshots(openRare, picked, lockedMemberIds, allowBlackMarkets, portIntel)
            }
            return out
        }
        val listed = open.filter {
            it.isShip && it.itemId !in lockedMemberIds &&
                listedShip(it, allowBlackMarkets, extendedMode = false, portIntel = null, dockedAtMarketId = it.marketId) != null
        }.map { it.id }.toSet()
        val replacementsByHull = open.filter { it.isShip && it.id !in listed }.groupingBy { it.data }.eachCount()
        for (market in markets()) {
            for (sub in submarkets(market, allowBlackMarkets)) {
                for (line in open) {
                    when {
                        !line.isShip -> goodsOffer(market, sub, line, fits.getValue(line.id))?.let { out += it }
                        line.id in listed -> listedOffer(market, sub, line, lockedMemberIds)?.let { out += it }
                        else -> {
                            val limit = replacementsByHull[line.data] ?: 1
                            for ((member, price) in replacements(sub, line, picked, limit, extendedMode = false, portIntel = null, dockedAtMarketId = market.id)) {
                                out += Offer(
                                    market.id, sub.specId, line.id, 1, price, sub.blackMarket,
                                    replacement = true, exclusiveId = member.id, marketName = market.name,
                                )
                            }
                        }
                    }
                }
            }
        }
        return out
    }

    /** Builds offers for rare goods and ships purely from live-authorized [PortIntelStore] snapshots (M18/M21). */
    private fun rareOffersFromSnapshots(
        openRare: List<OrderLine>,
        picked: Set<String>,
        lockedMemberIds: Set<String>,
        allowBlackMarkets: Boolean,
        portIntel: PortIntelStore,
    ): List<Offer> {
        val now = CampaignClock.now()
        val freshDays = ModSettings.current.procurement.intelFreshDays
        val validSnaps = ArrayList<ChannelSnapshot>()
        for (market in markets()) {
            for (sub in submarkets(market, allowBlackMarkets)) {
                val snap = validSnapshot(market, sub, portIntel) ?: continue
                validSnaps += snap
            }
        }
        val listed = openRare.filter { line ->
            line.isShip && line.itemId !in lockedMemberIds && validSnaps.any { s ->
                s.marketId == line.marketId && s.quotes.any { it.isShip && it.itemId == line.itemId && line.allowsShipDMods(it.dMods) }
            }
        }.map { it.id }.toSet()
        val replacementsByHull = openRare.filter { it.isShip && it.id !in listed }.groupingBy { it.data }.eachCount()
        val out = ArrayList<Offer>()
        for (snap in validSnaps) {
            val stale = !snap.isFresh(now, freshDays)
            for (line in openRare) {
                if (!line.isShip) {
                    val key = line.key ?: continue
                    val q = snap.quotes.firstOrNull { !it.isShip && it.kind == key.kind && it.itemId == key.id && it.data == key.data } ?: continue
                    if (q.quantity < 1) continue
                    out += Offer(
                        snap.marketId, snap.submarketId, line.id, q.quantity, q.unitPrice, snap.blackMarket,
                        seenAt = snap.seenAt, stale = stale, intelSource = snap.source, marketName = q.marketName,
                    )
                } else if (line.id in listed) {
                    if (snap.marketId != line.marketId) continue
                    val q = snap.quotes.firstOrNull { it.isShip && it.itemId == line.itemId && line.allowsShipDMods(it.dMods) } ?: continue
                    out += Offer(
                        snap.marketId, snap.submarketId, line.id, 1, q.unitPrice, snap.blackMarket,
                        exclusiveId = q.itemId, seenAt = snap.seenAt, stale = stale, intelSource = snap.source, marketName = q.marketName,
                    )
                } else {
                    val limit = replacementsByHull[line.data] ?: 1
                    val reps = snap.quotes
                        .filter { it.isShip && it.data == line.data && it.itemId !in picked && line.allowsShipDMods(it.dMods) }
                        .sortedBy { it.unitPrice }
                        .take(limit)
                    for (q in reps) {
                        out += Offer(
                            snap.marketId, snap.submarketId, line.id, 1, q.unitPrice, snap.blackMarket,
                            replacement = true, exclusiveId = q.itemId, seenAt = snap.seenAt, stale = stale, intelSource = snap.source, marketName = q.marketName,
                        )
                    }
                }
            }
        }
        return out
    }

    /** Pure snapshot lookup for remote planning in Extended Mode — never touches live mothballed ships (M18). */
    fun hasListedShipInSnapshot(
        line: OrderLine,
        allowBlackMarkets: Boolean,
        portIntel: PortIntelStore = ProcurementManager.get().portIntel(),
        lockedMemberIds: Set<String> = emptySet(),
    ): Boolean {
        if (!line.isShip || line.itemId in lockedMemberIds) return false
        val market = Markets.byId(line.marketId) ?: return false
        for (sub in submarkets(market, allowBlackMarkets)) {
            val snap = validSnapshot(market, sub, portIntel) ?: continue
            if (snap.quotes.any { it.isShip && it.itemId == line.itemId && line.allowsShipDMods(it.dMods) }) return true
        }
        return false
    }

    /**
     * Live shelf lookup for a specific listed ship. Under Extended Mode, strictly requires physical
     * docking at [dockedAtMarketId] so remote planning can never peek at live mothballed ships (M18).
     */
    fun listedShip(
        line: OrderLine,
        allowBlackMarkets: Boolean,
        extendedMode: Boolean = GameMode.isExtended(),
        portIntel: PortIntelStore? = if (extendedMode) ProcurementManager.get().portIntel() else null,
        dockedAtMarketId: String? = null,
    ): Pair<SubmarketAPI, FleetMemberAPI>? {
        val market = Markets.byId(line.marketId) ?: return null
        if (extendedMode && dockedAtMarketId != market.id) return null
        for (sub in submarkets(market, allowBlackMarkets)) {
            if (extendedMode && portIntel != null && validSnapshot(market, sub, portIntel) == null) continue
            val member = ship(sub, line.itemId) ?: continue
            if (!line.allowsShipDMods(DModManager.getNumDMods(member.variant))) continue
            return if (sub.plugin.isIllegalOnSubmarket(member, TransferAction.PLAYER_BUY)) null else sub to member
        }
        return null
    }

    private fun listedOffer(market: MarketAPI, sub: SubmarketAPI, line: OrderLine, lockedMemberIds: Set<String>): Offer? {
        if (line.marketId != market.id || line.itemId in lockedMemberIds) return null
        val member = ship(sub, line.itemId) ?: return null
        if (!line.allowsShipDMods(DModManager.getNumDMods(member.variant))) return null
        if (sub.plugin.isIllegalOnSubmarket(member, TransferAction.PLAYER_BUY)) return null
        return Offer(market.id, sub.specId, line.id, 1, shipPrice(member, sub), sub.blackMarket, exclusiveId = member.id, marketName = market.name)
    }

    /**
     * Up to [limit] cheapest ships of [line]'s base hull at [sub] the player may buy, honoring [line]'s
     * maxDMods ceiling (M21). Under Extended Mode, strictly requires physical docking at [dockedAtMarketId]
     * so remote callers cannot enumerate live mothballed ships (M18).
     */
    fun replacements(
        sub: SubmarketAPI,
        line: OrderLine,
        picked: Set<String>,
        limit: Int = Int.MAX_VALUE,
        extendedMode: Boolean = GameMode.isExtended(),
        portIntel: PortIntelStore? = if (extendedMode) ProcurementManager.get().portIntel() else null,
        dockedAtMarketId: String? = null,
    ): List<Pair<FleetMemberAPI, Float>> {
        if (extendedMode && dockedAtMarketId != sub.market.id) return emptyList()
        if (extendedMode && portIntel != null && validSnapshot(sub.market, sub, portIntel) == null) return emptyList()
        return sub.cargo.mothballedShips?.membersListCopy.orEmpty()
            .filter {
                it.hullSpec.baseHullId == line.data &&
                    it.id !in picked &&
                    line.allowsShipDMods(DModManager.getNumDMods(it.variant)) &&
                    !sub.plugin.isIllegalOnSubmarket(it, TransferAction.PLAYER_BUY)
            }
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
        dockedAtMarketId: String? = null,
    ): Pair<FleetMemberAPI, Float>? =
        replacements(sub, line, picked, limit = 1, extendedMode = extendedMode, portIntel = portIntel, dockedAtMarketId = dockedAtMarketId).firstOrNull()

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
