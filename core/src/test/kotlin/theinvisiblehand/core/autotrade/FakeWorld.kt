package theinvisiblehand.core.autotrade

import theinvisiblehand.core.settings.TIHSettings
import theinvisiblehand.core.time.GameClock
import theinvisiblehand.core.trade.CommodityInfo
import theinvisiblehand.core.trade.CommodityQuote
import theinvisiblehand.core.trade.FleetLogistics
import theinvisiblehand.core.trade.MarketView
import theinvisiblehand.core.trade.PriceModel
import theinvisiblehand.core.trade.TravelModel
import theinvisiblehand.core.trade.UnitCosts
import kotlin.math.sqrt

/** A small deterministic sector for driving agents without the game. Prices are linear in quantity. */
class FakeWorld(var settings: TIHSettings = TIHSettings.DEFAULTS) : GameClock, TradeMarkets, Ledger {

    class Market(
        val id: String,
        val system: String,
        val x: Float,
        val y: Float,
        val size: Int = 6,
    ) {
        val quotes = HashMap<String, CommodityQuote>()
        var accessible = true
    }

    // --- clock ---------------------------------------------------------------------------------
    var nowMs: Long = 0L

    override fun now(): Long = nowMs

    override fun daysSince(timestamp: Long): Float = (nowMs - timestamp) / DAY_MS.toFloat()

    fun advanceDays(days: Float) {
        nowMs += (days * DAY_MS).toLong()
    }

    // --- ledger: one month that never ends ----------------------------------------------------
    var wallet: Float = 1_000_000f
    val booked = ArrayList<Booking>()

    /** [net]: what the booking adds to the month's result. */
    data class Booking(val fleetId: String, val kind: String, val net: Float, val blackMarketSales: Float = 0f)

    override fun credits(): Float = wallet + booked.sumOf { it.net.toDouble() }.toFloat()

    override fun bookSale(fleetId: String, revenue: Float, cost: Float, blackMarketSales: Float) {
        booked += Booking(fleetId, "sale", revenue - cost, blackMarketSales)
    }

    override fun bookOffload(fleetId: String, revenue: Float, blackMarketSales: Float) {
        booked += Booking(fleetId, "offload", revenue, blackMarketSales)
    }

    override fun bookUnsold(fleetId: String, cost: Float) {
        booked += Booking(fleetId, "unsold", -cost)
    }

    override fun deposit(amount: Float) {
        wallet += amount
    }

    // --- markets -------------------------------------------------------------------------------
    val markets = LinkedHashMap<String, Market>()
    val commodityInfo = linkedMapOf(
        "food" to CommodityInfo("food", 1f, storedAsFuel = false),
        "metals" to CommodityInfo("metals", 1f, storedAsFuel = false),
        "fuel" to CommodityInfo("fuel", 0f, storedAsFuel = true),
    )
    val trades = ArrayList<CommodityTrade>()
    var onRefresh: (String) -> Unit = {}
    var snapshotInvalidations = 0
    var priceModel: PriceModel? = null

    fun market(id: String, system: String = "sys_$id", x: Float, y: Float = 0f, size: Int = 6): Market =
        Market(id, system, x, y, size).also { markets[id] = it }

    fun quote(
        marketId: String,
        commodity: String,
        buy: Float,
        sell: Float,
        excess: Int = 0,
        deficit: Int = 0,
        supplied: Boolean = false,
        demanded: Boolean = false,
        blackMarket: Boolean = false,
        shelf: Int = 10_000,
    ) {
        markets.getValue(marketId).quotes[commodity] = CommodityQuote(buy, sell, excess, deficit, supplied, demanded, blackMarket, shelf)
    }

    override fun snapshot(): List<MarketView> = markets.values.filter { it.accessible }.map {
        MarketView(it.id, it.id.uppercase(), it.size, it.system, it.x, it.y, disrupted = false, quotes = HashMap(it.quotes))
    }

    override fun invalidateSnapshot() {
        snapshotInvalidations++
    }

    override fun commodities(): Collection<CommodityInfo> = commodityInfo.values

    override fun unitCosts(): UnitCosts = UnitCosts(supplies = 100f, fuel = 25f)

    override fun prices(): PriceModel = priceModel ?: object : PriceModel {
        override fun buyTotal(marketId: String, commodityId: String, quantity: Int): Float =
            (markets[marketId]?.quotes?.get(commodityId)?.unitBuyPrice ?: 0f) * quantity

        override fun sellTotal(marketId: String, commodityId: String, quantity: Int): Float =
            (markets[marketId]?.quotes?.get(commodityId)?.unitSellPrice ?: 0f) * quantity
    }

    override fun travelFor(fleet: TradeFleet): TravelModel {
        val f = fleet as FakeFleet
        return object : TravelModel {
            override fun daysFromFleet(marketId: String) = ly(f.x, f.y, markets.getValue(marketId)) * DAYS_PER_LY
            override fun lyFromFleet(marketId: String) = ly(f.x, f.y, markets.getValue(marketId))
            override fun days(fromMarketId: String, toMarketId: String) = ly(fromMarketId, toMarketId) * DAYS_PER_LY
            override fun ly(fromMarketId: String, toMarketId: String): Float {
                val a = markets.getValue(fromMarketId)
                return ly(a.x, a.y, markets.getValue(toMarketId))
            }
        }
    }

    override fun isAccessible(marketId: String): Boolean = markets[marketId]?.accessible == true

    override fun refresh(marketId: String, commodities: List<String>, allowBlackMarkets: Boolean) = onRefresh(marketId)

    override fun liveQuote(marketId: String, commodityId: String, allowBlackMarkets: Boolean): CommodityQuote? =
        markets[marketId]?.quotes?.get(commodityId)?.takeIf { !it.blackMarket || allowBlackMarkets }

    override fun nearestAccessible(fleet: TradeFleet): String? {
        val f = fleet as FakeFleet
        return markets.values.filter { it.accessible }.minByOrNull { ly(f.x, f.y, it) }?.id
    }

    override fun marketName(marketId: String): String = marketId.uppercase()

    /** Legacy test world defaults to Extended Mode so existing tight-budget tests see zero route insurance. */
    var extendedMode: Boolean = true

    override fun isExtendedMode(): Boolean = extendedMode

    override fun trade(fleet: TradeFleet, trades: List<CommodityTrade>): Boolean {
        for (trade in trades) {
            val quote = markets.getValue(trade.marketId).quotes.getValue(trade.commodityId)
            if (!trade.sale && trade.quantity > quote.shelf) return false
        }
        for (trade in trades) {
            val quote = markets.getValue(trade.marketId).quotes.getValue(trade.commodityId)
            if (trade.sale) {
                fleet.removeCargo(trade.commodityId, trade.quantity)
                quote.shelf += trade.quantity.toInt()
            } else {
                fleet.addCargo(trade.commodityId, trade.quantity)
                quote.shelf -= trade.quantity.toInt()
            }
        }
        this.trades += trades
        return true
    }

    override fun offload(fleet: TradeFleet, marketId: String, allowBlackMarkets: Boolean): List<CommodityTrade> {
        val cargo = (fleet as FakeFleet).looseCargo
        return cargo.mapNotNull { (id, units) ->
            val quote = liveQuote(marketId, id, allowBlackMarkets) ?: return@mapNotNull null
            CommodityTrade(marketId, id, units, units * quote.unitSellPrice, sale = true, blackMarket = quote.blackMarket)
        }.also {
            trades += it
            cargo.clear()
        }
    }

    private fun ly(x: Float, y: Float, m: Market): Float {
        val dx = x - m.x
        val dy = y - m.y
        return sqrt(dx * dx + dy * dy)
    }

    companion object {
        const val DAY_MS = 10_000L
        const val DAYS_PER_LY = 2f
    }
}

/** A fleet that reaches any destination at the next [FakeWorld] step. */
class FakeFleet(
    override val id: String,
    private val world: FakeWorld,
    var x: Float,
    var y: Float = 0f,
    var cargoCapacity: Float = 1_000f,
    var fuelCapacity: Float = 0f,
) : TradeFleet {
    override val name: String = "Fleet $id"
    val cargo = HashMap<String, Float>()

    /** Non-trade cargo waiting to be offloaded. */
    val looseCargo = HashMap<String, Float>()
    var destination: String? = null
    var heldAt: String? = null
    var lastActivity: Activity? = null

    /** A stuck fleet never reaches its destination. */
    var stuck: Boolean = false

    var idleMarket: String? = null

    val location: String? get() = world.markets.values.firstOrNull { it.x == x && it.y == y }?.id

    override fun logistics(): FleetLogistics {
        val used = cargo.filterKeys { world.commodityInfo[it]?.storedAsFuel != true }.values.sum() + looseCargo.values.sum()
        val fuel = cargo.filterKeys { world.commodityInfo[it]?.storedAsFuel == true }.values.sum()
        return FleetLogistics(cargoCapacity - used, fuelCapacity - fuel, fuelPerLy = 2f)
    }

    override fun quantityOf(commodityId: String): Float = cargo[commodityId] ?: 0f

    override fun addCargo(commodityId: String, quantity: Float) {
        cargo.merge(commodityId, quantity) { a, b -> a + b }
    }

    override fun removeCargo(commodityId: String, quantity: Float) {
        val left = quantityOf(commodityId) - quantity
        if (left <= 0f) cargo.remove(commodityId) else cargo[commodityId] = left
    }

    override fun hasCargoToOffload(): Boolean = looseCargo.isNotEmpty()

    override fun cargoFull(): Boolean = logistics().cargoSpaceLeft <= 0f

    override fun isAt(marketId: String): Boolean = location == marketId

    override fun systemId(): String? = location?.let { world.markets.getValue(it).system }

    override fun hyperspacePositionLy(): Pair<Float, Float> = x to y

    override fun travelTo(marketId: String, activity: Activity) {
        destination = marketId
        heldAt = null
        lastActivity = activity
    }

    override fun hold(marketId: String?, activity: Activity) {
        destination = null
        heldAt = marketId
        lastActivity = activity
    }

    override fun idleMarketId(): String? = idleMarket

    /** Moves the fleet to its destination. */
    fun arrive() {
        if (stuck) return
        val target = destination ?: return
        val m = world.markets.getValue(target)
        x = m.x
        y = m.y
    }
}

/** Runs agents against a [FakeWorld] the way the game-side manager does. */
class Simulation(val world: FakeWorld) {
    val agents = LinkedHashMap<String, Pair<AutoTradeAgent, FakeFleet>>()
    val events = ArrayList<Pair<String, AgentEvent>>()

    /** Fleets whose agents are told to wind down, as when a procurement order waits for them. */
    val windingDown = HashSet<String>()

    /** Fleets away on another order (dispatch, procurement, transfer) whose agents are skipped. */
    val paused = HashSet<String>()
    val blackMarkets = HashSet<String>()

    val coordinator = TradeCoordinator(
        agents = { agents.values.map { it.first } },
        clock = world,
        settings = { world.settings },
        ledger = world,
        canPlan = { it !in paused && it !in windingDown },
    )

    private fun context(fleetId: String) = AgentContext(
        world, world.settings, world, world, coordinator, { f, e -> events += f.id to e }, windDown = fleetId in windingDown,
        allowBlackMarkets = fleetId in blackMarkets,
    )

    fun add(fleet: FakeFleet, phase: AgentPhase = AgentPhase.EVALUATING, staging: String? = null): AutoTradeAgent =
        add(fleet, AutoTradeAgent(fleet.id, phase, world.now(), staging))

    fun add(fleet: FakeFleet, agent: AutoTradeAgent): AutoTradeAgent {
        agents[fleet.id] = agent to fleet
        return agent
    }

    /** One manager tick: fleets finish their moves, half a day passes, every agent ticks. */
    fun step(days: Float = 0.5f) {
        agents.values.forEach { if (it.first.fleetId !in paused) it.second.arrive() }
        world.advanceDays(days)
        for (agent in coordinator.inPlanningOrder()) {
            if (agent.fleetId in paused) continue
            agent.tick(agents.getValue(agent.fleetId).second, context(agent.fleetId))
        }
    }

    fun run(steps: Int) = repeat(steps) { step() }

    inline fun <reified T : AgentEvent> eventsOf(fleetId: String? = null): List<T> =
        events.filter { fleetId == null || it.first == fleetId }.map { it.second }.filterIsInstance<T>()
}
