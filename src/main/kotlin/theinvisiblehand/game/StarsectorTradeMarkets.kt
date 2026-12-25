package theinvisiblehand.game

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.CampaignFleetAPI
import com.fs.starfarer.api.campaign.CampaignUIAPI.CoreUITradeMode
import com.fs.starfarer.api.campaign.CargoAPI
import com.fs.starfarer.api.campaign.FactionAPI
import com.fs.starfarer.api.campaign.PlayerMarketTransaction
import com.fs.starfarer.api.campaign.SectorEntityToken
import com.fs.starfarer.api.campaign.SubmarketPlugin
import com.fs.starfarer.api.campaign.SubmarketPlugin.TransferAction
import com.fs.starfarer.api.campaign.econ.CommodityOnMarketAPI
import com.fs.starfarer.api.campaign.econ.MarketAPI
import com.fs.starfarer.api.campaign.econ.SubmarketAPI
import com.fs.starfarer.api.impl.campaign.fleets.RouteLocationCalculator
import com.fs.starfarer.api.impl.campaign.ids.Commodities
import com.fs.starfarer.api.impl.campaign.ids.Conditions
import com.fs.starfarer.api.impl.campaign.ids.Submarkets
import com.fs.starfarer.api.impl.campaign.intel.MessageIntel
import com.fs.starfarer.api.impl.campaign.submarkets.BaseSubmarketPlugin
import com.fs.starfarer.api.impl.campaign.submarkets.BlackMarketPlugin
import com.fs.starfarer.api.util.Misc
import theinvisiblehand.autotrade.TradeNotifications
import theinvisiblehand.config.ModSettings
import theinvisiblehand.core.autotrade.CommodityTrade
import theinvisiblehand.core.autotrade.OffloadResult
import theinvisiblehand.core.autotrade.TradeFleet
import theinvisiblehand.core.autotrade.TradeMarkets
import theinvisiblehand.core.autotrade.TradeSubmitResult
import theinvisiblehand.core.time.NEVER
import theinvisiblehand.core.time.daysSinceOrInfinity
import theinvisiblehand.core.trade.CommodityInfo
import theinvisiblehand.core.trade.CommodityQuote
import theinvisiblehand.core.trade.MarketView
import theinvisiblehand.core.trade.PriceModel
import theinvisiblehand.core.trade.TravelModel
import theinvisiblehand.core.trade.TravelScale
import theinvisiblehand.core.trade.UnitCosts
import theinvisiblehand.logistics.Logistics
import theinvisiblehand.text.Text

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
        it.plugin is BlackMarketPlugin && !it.plugin.isHidden && !it.plugin.isFreeTransfer &&
            runCatching { theinvisiblehand.procurement.Stock.isPluginEnabled(it.plugin) }.getOrDefault(false)
    }

    private fun openMarket(market: MarketAPI): SubmarketAPI? = market.getSubmarket(Submarkets.SUBMARKET_OPEN)?.takeIf {
        !it.plugin.isHidden && !it.plugin.isFreeTransfer &&
            runCatching { theinvisiblehand.procurement.Stock.isPluginEnabled(it.plugin) }.getOrDefault(false)
    }

    private fun venue(market: MarketAPI, black: Boolean): SubmarketAPI? =
        if (black) blackMarket(market) else openMarket(market)

    override fun refresh(marketId: String, commodities: List<String>, allowBlackMarkets: Boolean) {
        val market = Markets.byId(marketId)?.takeIf { Markets.isTradeable(it, faction) && it.primaryEntity?.isExpired == false } ?: return
        if (commodities.any { !market.isIllegal(it) }) openMarket(market)?.let {
            TradeBooks.refresh(it)
            updateShelf(it)
        }
        if (allowBlackMarkets && commodities.any { market.isIllegal(it) }) blackMarket(market)?.let {
            TradeBooks.refresh(it)
            updateShelf(it)
        }
    }

    override fun liveQuote(marketId: String, commodityId: String, allowBlackMarkets: Boolean): CommodityQuote? =
        liveQuoteFor(marketId, commodityId, allowBlackMarkets, forSale = false)

    override fun liveQuoteFor(marketId: String, commodityId: String, allowBlackMarkets: Boolean, forSale: Boolean): CommodityQuote? =
        Markets.byId(marketId)?.let { quote(it, commodityId, allowBlackMarkets, estimate = false, forSale = forSale) }

    private fun sampleCommodityStack(commodityId: String): com.fs.starfarer.api.campaign.CargoStackAPI? {
        val cargo = Global.getFactory().createCargo(true)
        cargo.addCommodity(commodityId, 1f)
        return cargo.stacksCopy.firstOrNull { !it.isNull }
    }

    private fun isLegalOnSub(sub: SubmarketAPI, commodityId: String, forSale: Boolean): Boolean {
        val sample = sampleCommodityStack(commodityId) ?: return false
        val action = if (forSale) TransferAction.PLAYER_SELL else TransferAction.PLAYER_BUY
        return try {
            !sub.plugin.isIllegalOnSubmarket(sample, action)
        } catch (e: RuntimeException) {
            false
        }
    }

    private fun quote(
        market: MarketAPI,
        id: String,
        allowBlackMarkets: Boolean,
        estimate: Boolean,
        forSale: Boolean = false,
    ): CommodityQuote? {
        if (!Markets.isTradeable(market, faction) || market.hasCondition(Conditions.BLOCKADED)) return null
        val black = market.isIllegal(id)
        if (black && !allowBlackMarkets) return null
        val sub = venue(market, black) ?: return null
        if (!isLegalOnSub(sub, id, forSale) && (!estimate || !isLegalOnSub(sub, id, !forSale))) return null
        val data = market.getCommodityData(id)
        val stock = Economy.stock(data)
        val current = sub.cargo.getCommodityQuantity(id)
        return CommodityQuote(
            unitBuyPrice = Markets.buyPrice(market, id, 1f, payTariffs(), black),
            unitSellPrice = Markets.sellPrice(market, id, 1f, payTariffs(), black),
            excess = stock.excess,
            deficit = stock.deficit,
            supplied = stock.supplied,
            demanded = stock.demanded,
            blackMarket = black,
            shelf = if (estimate) {
                estimatedShelf(sub.plugin, data, current, ShelfAvailability.multiplier(sub, id))
            } else current.toInt(),
        )
    }

    override fun nearestAccessible(fleet: TradeFleet): String? =
        Markets.nearest((fleet as StarsectorTradeFleet).fleet)?.id

    override fun marketName(marketId: String): String = Markets.byId(marketId)?.name ?: marketId

    override fun isExtendedMode(): Boolean = BalancePolicy.unshieldedFleets()

    override fun marketDisrupted(marketId: String): Boolean = FleetEscort.isDisrupted(Markets.byId(marketId))

    override fun marketHostileThreat(marketId: String): Boolean =
        FleetEscort.hasKnownHostileThreat(Markets.byId(marketId), faction)

    override fun isBlockaded(marketId: String): Boolean =
        Markets.byId(marketId)?.hasCondition(Conditions.BLOCKADED) == true

    override fun chargeInsurance(fleet: TradeFleet, amount: Long): Boolean {
        if (BalancePolicy.unshieldedFleets() || amount <= 0L) return true
        val ok = PlayerTreasury.withdrawCredits(amount)
        if (!ok) {
            log.warn("Insurance surcharge skipped (insufficient credits) for ${fleet.name}[${fleet.id}] amount=$amount")
        }
        return ok
    }

    override fun trade(fleet: TradeFleet, trades: List<CommodityTrade>): Boolean =
        tradeResult(fleet, trades, txId = 0L) == TradeSubmitResult.COMMITTED

    override fun tradeResult(
        fleet: TradeFleet,
        trades: List<CommodityTrade>,
        txId: Long,
        prepayAmount: Float,
        onCommitted: () -> Unit,
    ): TradeSubmitResult = tradeResultWithKey(fleet, trades, txId, txKey = "", prepayAmount = prepayAmount, onCommitted = onCommitted)

    override fun tradeResultWithKey(
        fleet: TradeFleet,
        trades: List<CommodityTrade>,
        txId: Long,
        txKey: String,
        prepayAmount: Float,
        onCommitted: () -> Unit,
    ): TradeSubmitResult = submitTrades(
        fleet = fleet,
        trades = trades,
        txId = txId,
        txKey = txKey,
        prepayAmount = prepayAmount,
        origin = if (trades.any { !it.sale }) TradeOrigin.AUTO_BUY else TradeOrigin.AUTO_SELL,
        onCommitted = onCommitted,
    )

    private fun resolveTxKey(fleet: TradeFleet, txId: Long, txKey: String): String = when {
        txKey.isNotBlank() -> txKey
        txId > 0L -> "${fleet.id}:legacy:$txId"
        else -> "${fleet.id}:local:${++localTxSeq}"
    }

    private fun submitTrades(
        fleet: TradeFleet,
        trades: List<CommodityTrade>,
        txId: Long,
        txKey: String = "",
        prepayAmount: Float,
        origin: TradeOrigin,
        onCommitted: () -> Unit,
    ): TradeSubmitResult {
        if (trades.isEmpty()) {
            onCommitted()
            return TradeSubmitResult.COMMITTED
        }
        if (!prepayAmount.isFinite() || prepayAmount < 0f) {
            log.warn("Trade rejected (invalid prepay amount=$prepayAmount) for ${fleet.name} [${fleet.id}]")
            return TradeSubmitResult.REJECTED
        }
        val key = resolveTxKey(fleet, txId, txKey)
        if (key in inFlightTxKeys) {
            log.warn("Trade rejected (re-entrant tx=$key) for ${fleet.name} [${fleet.id}]")
            return TradeSubmitResult.REJECTED
        }
        committedTxResults[key]?.let { prior ->
            log.info("Trade deduplicated (tx=$key returning prior=$prior) for ${fleet.name} [${fleet.id}]")
            return prior
        }
        val marketId = trades.first().marketId
        if (trades.any { it.marketId != marketId }) {
            log.warn("Trade rejected (mixed markets) for ${fleet.name} [${fleet.id}] ${diagTag(marketId)}")
            return TradeSubmitResult.REJECTED
        }
        if (trades.any { !it.quantity.isFinite() || it.quantity <= 0f || !it.credits.isFinite() || it.credits < 0f }) {
            log.warn("Trade rejected (invalid amount or price) for ${fleet.name} [${fleet.id}] ${diagTag(marketId)}")
            return TradeSubmitResult.REJECTED
        }
        val market = Markets.byId(marketId) ?: return TradeSubmitResult.REJECTED
        if (!Markets.isTradeable(market, faction) || market.hasCondition(Conditions.BLOCKADED) || market.primaryEntity?.isExpired != false) {
            log.warn("Trade rejected (market unreachable or blockaded) for ${fleet.name} [${fleet.id}] ${diagTag(marketId)}")
            return TradeSubmitResult.REJECTED
        }
        if (!fleet.isAt(marketId)) {
            log.warn("Trade rejected (fleet not at market) for ${fleet.name} [${fleet.id}] ${diagTag(marketId)}")
            return TradeSubmitResult.REJECTED
        }
        val campaignFleet = (fleet as? StarsectorTradeFleet)?.fleet
        if (campaignFleet != null) {
            if (campaignFleet.battle != null || CombatReconciler.get().isFrozen(fleet.id)) {
                log.warn("Trade rejected (fleet in battle or frozen pending reconciliation) for ${fleet.name} [${fleet.id}] ${diagTag(marketId)}")
                return TradeSubmitResult.REJECTED
            }
            if (Logistics.isDispatched(fleet.id) || Logistics.holds(fleet.id)) {
                log.warn("Trade rejected (carrier ownership held elsewhere) for ${fleet.name} [${fleet.id}] ${diagTag(marketId)}")
                return TradeSubmitResult.REJECTED
            }
        }
        inFlightTxKeys.add(key)
        try {
            val receipts = ArrayList<PlayerMarketTransaction>()
            for ((black, lines) in trades.groupBy { it.blackMarket }) {
                val sub = venue(market, black) ?: run {
                    log.warn("Trade rejected (channel disabled/missing black=$black) for ${fleet.name} [${fleet.id}] ${diagTag(marketId)}")
                    return TradeSubmitResult.REJECTED
                }
                val transaction = PlayerMarketTransaction(market, sub, CoreUITradeMode.OPEN)
                for (line in lines) {
                    val cargo = if (line.sale) transaction.sold else transaction.bought
                    cargo.addCommodity(line.commodityId, line.quantity)
                    transaction.creditValue += if (line.sale) line.credits else -line.credits
                }
                receipts += transaction
            }
            // Aggregate validation across every venue: stock, legality and net hold/tank space.
            val boughtTotals = HashMap<String, Float>()
            val soldTotals = HashMap<String, Float>()
            for (receipt in receipts) {
                val venueName = if (receipt.submarket.plugin is BlackMarketPlugin) "black" else "open"
                for (stack in receipt.bought.stacksCopy) {
                    if (receipt.submarket.cargo.getCommodityQuantity(stack.commodityId) < stack.size) {
                        log.warn("Trade rejected (insufficient shelf stock venue=$venueName item=${stack.commodityId}) ${diagTag(marketId)}")
                        return TradeSubmitResult.REJECTED
                    }
                    val legal = try {
                        !receipt.submarket.plugin.isIllegalOnSubmarket(stack, TransferAction.PLAYER_BUY)
                    } catch (e: RuntimeException) {
                        false
                    }
                    if (!legal) {
                        log.warn("Trade rejected (illegal buy venue=$venueName item=${stack.commodityId}) ${diagTag(marketId)}")
                        return TradeSubmitResult.REJECTED
                    }
                    boughtTotals.merge(stack.commodityId, stack.size) { a, b -> a + b }
                }
                for (stack in receipt.sold.stacksCopy) {
                    val legal = try {
                        !receipt.submarket.plugin.isIllegalOnSubmarket(stack, TransferAction.PLAYER_SELL)
                    } catch (e: RuntimeException) {
                        false
                    }
                    if (!legal) {
                        log.warn("Trade rejected (illegal sell venue=$venueName item=${stack.commodityId}) ${diagTag(marketId)}")
                        return TradeSubmitResult.REJECTED
                    }
                    soldTotals.merge(stack.commodityId, stack.size) { a, b -> a + b }
                }
            }
            for ((id, qty) in soldTotals) {
                if (fleet.quantityOf(id) < qty) return TradeSubmitResult.REJECTED
            }
            if (campaignFleet != null) {
                val fleetCargo = Fleets.cargo(campaignFleet)
                val economy = Global.getSector().economy
                var deltaCargo = 0f
                var deltaFuel = 0f
                for ((id, qty) in boughtTotals) {
                    val spec = economy.getCommoditySpec(id) ?: return TradeSubmitResult.REJECTED
                    if (spec.isFuel) deltaFuel += qty else deltaCargo += qty * spec.cargoSpace
                }
                for ((id, qty) in soldTotals) {
                    val spec = economy.getCommoditySpec(id) ?: continue
                    if (spec.isFuel) deltaFuel -= qty else deltaCargo -= qty * spec.cargoSpace
                }
                if (deltaCargo > fleetCargo.spaceLeft + 0.05f || deltaFuel > (fleetCargo.maxFuel - fleetCargo.fuel) + 0.05f) {
                    log.warn("Trade rejected (insufficient hold/tank space) for ${fleet.name} [${fleet.id}] ${diagTag(marketId)}")
                    return TradeSubmitResult.REJECTED
                }
            }
            val prepayLong = Math.round(prepayAmount.toDouble())
            val outcome = executeAtomicCommit(
                prepayCredits = prepayLong,
                withdraw = { amt -> PlayerTreasury.withdrawCredits(amt) },
                refund = { amt -> PlayerTreasury.depositCredits(amt) },
                moveCargo = { recordToFleet, recordToShelf ->
                    for (receipt in receipts) {
                        val shelf = receipt.submarket.cargo
                        for (stack in receipt.bought.stacksCopy) {
                            val id = stack.commodityId
                            val beforeShelf = shelf.getCommodityQuantity(id)
                            shelf.removeCommodity(id, stack.size)
                            val removed = (beforeShelf - shelf.getCommodityQuantity(id)).coerceAtLeast(0f)
                            if (removed + 1e-3f < stack.size) {
                                if (removed > 0f) shelf.addCommodity(id, removed)
                                return@executeAtomicCommit false
                            }
                            val beforeFleet = fleet.quantityOf(id)
                            val added = try {
                                fleet.addCargo(id, removed)
                                (fleet.quantityOf(id) - beforeFleet).coerceAtLeast(0f)
                            } catch (t: Throwable) {
                                shelf.addCommodity(id, removed)
                                throw t
                            }
                            if (added > 0f) recordToFleet(shelf, id, added)
                            if (added + 1e-3f < removed) {
                                shelf.addCommodity(id, removed - added)
                                return@executeAtomicCommit false
                            }
                        }
                        for (stack in receipt.sold.stacksCopy) {
                            val id = stack.commodityId
                            val beforeFleet = fleet.quantityOf(id)
                            fleet.removeCargo(id, stack.size)
                            val removed = (beforeFleet - fleet.quantityOf(id)).coerceAtLeast(0f)
                            if (removed + 1e-3f < stack.size) {
                                if (removed > 0f) fleet.addCargo(id, removed)
                                return@executeAtomicCommit false
                            }
                            val beforeShelf = shelf.getCommodityQuantity(id)
                            val added = try {
                                shelf.addCommodity(id, removed)
                                (shelf.getCommodityQuantity(id) - beforeShelf).coerceAtLeast(0f)
                            } catch (t: Throwable) {
                                fleet.addCargo(id, removed)
                                throw t
                            }
                            if (added > 0f) recordToShelf(shelf, id, added)
                            if (added + 1e-3f < removed) {
                                fleet.addCargo(id, removed - added)
                                return@executeAtomicCommit false
                            }
                        }
                        shelf.removeEmptyStacks()
                    }
                    true
                },
                rollbackToFleet = { shelf, id, amount ->
                    val before = fleet.quantityOf(id)
                    fleet.removeCargo(id, amount)
                    val taken = (before - fleet.quantityOf(id)).coerceAtLeast(0f)
                    if (taken > 0f) shelf.addCommodity(id, taken)
                },
                rollbackToShelf = { shelf, id, amount ->
                    val before = shelf.getCommodityQuantity(id)
                    shelf.removeCommodity(id, amount)
                    val taken = (before - shelf.getCommodityQuantity(id)).coerceAtLeast(0f)
                    if (taken > 0f) fleet.addCargo(id, taken)
                },
                onCommitted = onCommitted,
                onError = { t -> log.error("Trade tx=$key rolled back after failure for ${fleet.name}[${fleet.id}] ${diagTag(marketId)}", t) },
            )
            if (!outcome) {
                return TradeSubmitResult.REJECTED
            }
            // Internal settlement, phase advance and commit marker are now atomic before external reports run.
            committedTxResults[key] = TradeSubmitResult.COMMITTED
            var unknown = false
            receipts.forEach { receipt ->
                val result = TradeBooks.report(receipt, origin)
                if (BalancePolicy.rareIntelGating() && result != TradeBooks.ReportResult.PLUGIN_FAILED) {
                    // Only capture the exact submarket this fleet physically traded at; never unlock military/black markets.
                    runCatching { theinvisiblehand.procurement.ProcurementManager.get().recordFleetDock(market, receipt.submarket) }
                }
                val venueName = if (receipt.submarket.plugin is BlackMarketPlugin) "black" else "open"
                val net = Math.round(receipt.creditValue)
                if (result == TradeBooks.ReportResult.PLUGIN_FAILED) {
                    unknown = true
                    log.error("Trade external report unknown ${diagTag(marketId)} tx=$key fleet=${fleet.name}[${fleet.id}] venue=$venueName origin=$origin net=$net")
                } else {
                    log.info("Trade committed ${diagTag(marketId)} tx=$key fleet=${fleet.name}[${fleet.id}] venue=$venueName origin=$origin net=$net")
                }
            }
            if (unknown) {
                committedTxResults[key] = TradeSubmitResult.EXTERNAL_UNKNOWN
                return TradeSubmitResult.EXTERNAL_UNKNOWN
            }
            return TradeSubmitResult.COMMITTED
        } finally {
            inFlightTxKeys.remove(key)
        }
    }

    override fun offload(fleet: TradeFleet, marketId: String, allowBlackMarkets: Boolean): List<CommodityTrade> =
        offloadResult(fleet, marketId, allowBlackMarkets, txId = 0L).sales

    override fun offloadResult(
        fleet: TradeFleet,
        marketId: String,
        allowBlackMarkets: Boolean,
        txId: Long,
    ): OffloadResult = offloadResultWithKey(fleet, marketId, allowBlackMarkets, txId)

    override fun offloadResultWithKey(
        fleet: TradeFleet,
        marketId: String,
        allowBlackMarkets: Boolean,
        txId: Long,
        txKey: String,
        trackedFuelLots: Map<String, Int>,
        onCommitted: (OffloadResult) -> Unit,
    ): OffloadResult {
        val market = Markets.byId(marketId) ?: return OffloadResult(emptyList(), TradeSubmitResult.REJECTED)
        if (!Markets.isTradeable(market, faction) || market.hasCondition(Conditions.BLOCKADED) ||
            market.primaryEntity?.isExpired != false || !fleet.isAt(marketId)
        ) {
            log.warn("Offload skipped (not at accessible/unblockaded market) ${diagTag(marketId)} fleet=${fleet.name}[${fleet.id}]")
            return OffloadResult(emptyList(), TradeSubmitResult.REJECTED)
        }
        val campaignFleet = (fleet as StarsectorTradeFleet).fleet
        val cargo = campaignFleet.cargo
        val storage = storageNear(campaignFleet, market)
        val sales = ArrayList<CommodityTrade>()
        val toStore = ArrayList<Pair<String, Float>>()
        val keptSummaries = ArrayList<String>()
        val loose = cargo.stacksCopy.filter(CargoRules::isLooseCommodity)
        val candidateIds = (loose.mapNotNull { it.commodityId } + trackedFuelLots.keys).distinct()
        refresh(marketId, candidateIds, allowBlackMarkets)
        val carrierEpoch = theinvisiblehand.autotrade.AutoTradeManager.get().agent(fleet.id)?.carrierEpoch
        for (stack in loose) {
            val id = stack.commodityId ?: continue
            // Exclude quarantined post-battle enemy loot so auto-offload never washes it into free trade cash.
            val quarantined = CombatReconciler.get().quarantinedQuantity(fleet.id, id, carrierEpoch)
            val quantity = (stack.size - quarantined).coerceAtLeast(0f)
            if (quantity <= 0f) {
                if (quarantined > 0f) keptSummaries += "$id:${stack.size.toInt()}"
                continue
            }
            val black = market.isIllegal(id)
            val sub = if (black && !allowBlackMarkets) null else venue(market, black)
            val legalToSell = sub != null && try {
                !sub.plugin.isIllegalOnSubmarket(stack, TransferAction.PLAYER_SELL)
            } catch (e: RuntimeException) {
                false
            }
            val price = if (legalToSell) Markets.sellPrice(market, id, quantity, payTariffs(), black) else 0f
            if (!legalToSell || price <= 0f) {
                if (storage != null) {
                    toStore += id to quantity
                } else {
                    keptSummaries += "$id:${quantity.toInt()}"
                }
                continue
            }
            sales += CommodityTrade(marketId, id, quantity, Math.round(price).toFloat(), sale = true, blackMarket = black)
        }
        // Only offload fuel quantities explicitly tracked in LotLedger (never drain the fleet's own travel fuel).
        for ((fuelId, lotQty) in trackedFuelLots) {
            if (lotQty <= 0) continue
            val aboard = cargo.getCommodityQuantity(fuelId)
            val quarantined = CombatReconciler.get().quarantinedQuantity(fleet.id, fuelId, carrierEpoch)
            val sellableQty = minOf(lotQty.toFloat(), (aboard - quarantined).coerceAtLeast(0f))
            if (sellableQty <= 0f) continue
            val black = market.isIllegal(fuelId)
            val sub = if (black && !allowBlackMarkets) null else venue(market, black)
            val legalToSell = sub != null && isLegalOnSub(sub, fuelId, forSale = true)
            val price = if (legalToSell) Markets.sellPrice(market, fuelId, sellableQty, payTariffs(), black) else 0f
            if (!legalToSell || price <= 0f) {
                if (storage != null) toStore += fuelId to sellableQty else keptSummaries += "$fuelId:${sellableQty.toInt()}"
                continue
            }
            sales += CommodityTrade(marketId, fuelId, sellableQty, Math.round(price).toFloat(), sale = true, blackMarket = black)
        }
        val storedList = ArrayList<Pair<String, Float>>()
        if (storage != null) {
            for ((id, quantity) in toStore) {
                val moved = CargoRules.move(
                    from = cargo,
                    to = storage,
                    key = theinvisiblehand.core.dispatch.CargoKey(theinvisiblehand.core.dispatch.CargoKind.COMMODITY, id),
                    quantity = minOf(quantity, cargo.getCommodityQuantity(id)),
                )
                if (moved > 0f) storedList += id to moved
            }
            CargoRules.moveItems(cargo, storage)
        } else {
            for (stack in cargo.stacksCopy) {
                if (CargoRules.isItem(stack)) keptSummaries += "${CargoRules.keyOf(stack)?.id ?: stack.displayName}:${stack.size.toInt()}"
            }
        }
        cargo.removeEmptyStacks()
        var committedResult: OffloadResult? = null
        val submitResult = if (sales.isNotEmpty()) {
            submitTrades(fleet, sales, txId = txId, txKey = txKey, prepayAmount = 0f, origin = TradeOrigin.AUTO_OFFLOAD) {
                val res = OffloadResult(sales, TradeSubmitResult.COMMITTED, storedList)
                onCommitted(res)
                committedResult = res
            }
        } else {
            val res = OffloadResult(emptyList(), TradeSubmitResult.COMMITTED, storedList)
            onCommitted(res)
            committedResult = res
            TradeSubmitResult.COMMITTED
        }
        val finalResult = if (submitResult == TradeSubmitResult.REJECTED) {
            // Even when sales failed, any cargo already moved into local authorized storage must exit LotLedger.
            if (storedList.isNotEmpty() && committedResult == null) {
                onCommitted(OffloadResult(emptyList(), TradeSubmitResult.REJECTED, storedList))
            }
            OffloadResult(emptyList(), TradeSubmitResult.REJECTED, storedList)
        } else {
            (committedResult ?: OffloadResult(sales, submitResult, storedList)).copy(submitResult = submitResult)
        }
        if (storedList.isNotEmpty()) {
            log.info("Offload stored ${storedList.size} commodity stack(s) locally ${diagTag(marketId)} fleet=${fleet.name}[${fleet.id}]")
        }
        if (keptSummaries.isNotEmpty()) {
            log.info("Offload kept ${keptSummaries.size} stack(s) aboard (no local storage access) ${diagTag(marketId)} fleet=${fleet.name}[${fleet.id}] items=$keptSummaries")
            notifyOffloadKept(fleet.id, fleet.name, market, keptSummaries)
        } else {
            lastOffloadKeptKey.remove(fleet.id)
        }
        return finalResult
    }

    private fun notifyOffloadKept(fleetId: String, fleetName: String, market: MarketAPI, keptSummaries: List<String>) {
        val signature = "${market.id}|${keptSummaries.sorted().joinToString(",")}"
        if (lastOffloadKeptKey[fleetId] == signature) return
        lastOffloadKeptKey[fleetId] = signature
        if (!ModSettings.current.notifications.offload) return
        val message = MessageIntel(Text.get("notify.offloadKeptTitle"), Misc.getBasePlayerColor())
        Text.line(
            message,
            "notify.offloadKept",
            listOf(fleetName to Misc.getHighlightColor(), market.name to (market.textColorForFactionOrPlanet ?: Misc.getHighlightColor()), keptSummaries.size to Misc.getHighlightColor()),
        )
        message.icon = TradeNotifications.ICON
        message.sound = "ui_intel_log_update"
        Text.notify(message, null)
    }

    // --- snapshot ------------------------------------------------------------------------------

    private fun buildSnapshot(): List<MarketView> {
        val commodities = tradeableCommodities().map { it.id }
        val unitsPerLy = Misc.getUnitsPerLightYear()
        return Markets.tradeable(faction)
            .filterNot { it.hasCondition(Conditions.BLOCKADED) }
            .map { market ->
                val quotes = HashMap<String, CommodityQuote>(commodities.size)
                for (id in commodities) {
                    quotes[id] = quote(market, id, allowBlackMarkets = true, estimate = true, forSale = false) ?: continue
                }
                val hyper = market.locationInHyperspace
                MarketView(
                    id = market.id,
                    name = market.name,
                    size = market.size,
                    systemId = market.starSystem?.id,
                    hyperX = hyper.x / unitsPerLy,
                    hyperY = hyper.y / unitsPerLy,
                    disrupted = market.hasCondition(TRADE_DISRUPTION_CONDITION),
                    quotes = quotes,
                )
            }
    }

    /** Only returns storage at [market] itself when the player is authorised to use it; never teleports across systems. */
    private fun storageNear(fleet: CampaignFleetAPI, market: MarketAPI): CargoAPI? =
        localAuthorizedStorage(
            hasStorage = market.hasSubmarket(Submarkets.SUBMARKET_STORAGE),
            playerHasAccess = Misc.playerHasStorageAccess(market),
            sameLocation = fleet.containingLocation != null && fleet.containingLocation === market.primaryEntity?.containingLocation,
        )?.let { market.getSubmarket(Submarkets.SUBMARKET_STORAGE).cargo }

    /** Player prices for whole quantities, read live. */
    private object LivePrices : PriceModel {
        override fun buyTotal(marketId: String, commodityId: String, quantity: Int): Float =
            Markets.byId(marketId)?.let { Markets.buyPrice(it, commodityId, quantity.toFloat(), payTariffs(), it.isIllegal(commodityId)) } ?: Float.MAX_VALUE

        override fun sellTotal(marketId: String, commodityId: String, quantity: Int): Float =
            Markets.byId(marketId)?.let { Markets.sellPrice(it, commodityId, quantity.toFloat(), payTariffs(), it.isIllegal(commodityId)) } ?: 0f
    }

    /** Travel estimates from one fleet; market-to-market values are shared through [TravelCache]. */
    private class FleetTravel(private val fleet: CampaignFleetAPI) : TravelModel {
        private val timeScale = TravelTime.scale(fleet)
        private val fromFleetDays = HashMap<String, Float>()
        private val fromFleetLy = HashMap<String, Float>()

        override fun daysFromFleet(marketId: String) = fromFleetDays.getOrPut(marketId) {
            entity(marketId)?.let { RouteLocationCalculator.getTravelDays(fleet, it) * timeScale } ?: UNREACHABLE
        }

        override fun lyFromFleet(marketId: String) = fromFleetLy.getOrPut(marketId) {
            entity(marketId)?.let { Misc.getDistanceLY(fleet, it) } ?: UNREACHABLE
        }

        override fun days(fromMarketId: String, toMarketId: String) =
            TravelScale.apply(TravelCache.days(fromMarketId, toMarketId), timeScale, UNREACHABLE)

        override fun ly(fromMarketId: String, toMarketId: String) = TravelCache.ly(fromMarketId, toMarketId)
    }

    companion object {
        private const val TRADE_DISRUPTION_CONDITION = "event_trade_disruption"
        internal const val UNREACHABLE = 1e6f
        private const val MAX_TX_HISTORY = 512
        private val log = Global.getLogger(StarsectorTradeMarkets::class.java)
        private val byFaction = HashMap<String, StarsectorTradeMarkets>()
        private val lastOffloadKeptKey = HashMap<String, String>()
        private val inFlightTxKeys = HashSet<String>()
        private val committedTxResults = object : LinkedHashMap<String, TradeSubmitResult>(MAX_TX_HISTORY, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, TradeSubmitResult>?): Boolean = size > MAX_TX_HISTORY
        }
        private var localTxSeq: Long = 0L

        /**
         * Pure atomic commit helper shared by [submitTrades] and unit tests (C01).
         * Guarantees reverse-order compensation of every moved line and full refund of [prepayCredits]
         * if physical movement or [onCommitted] fails before completion.
         */
        internal fun <T> executeAtomicCommit(
            prepayCredits: Long,
            withdraw: (Long) -> Boolean,
            refund: (Long) -> Unit,
            moveCargo: (recordToFleet: (T, String, Float) -> Unit, recordToShelf: (T, String, Float) -> Unit) -> Boolean,
            rollbackToFleet: (T, String, Float) -> Unit,
            rollbackToShelf: (T, String, Float) -> Unit,
            onCommitted: () -> Unit,
            onError: (Throwable) -> Unit = {},
        ): Boolean {
            var withdrawn = false
            val movedToFleet = ArrayList<Triple<T, String, Float>>()
            val movedToShelf = ArrayList<Triple<T, String, Float>>()
            fun rollbackAll() {
                for ((shelf, id, amount) in movedToFleet.asReversed()) runCatching { rollbackToFleet(shelf, id, amount) }
                for ((shelf, id, amount) in movedToShelf.asReversed()) runCatching { rollbackToShelf(shelf, id, amount) }
                if (withdrawn && prepayCredits > 0L) {
                    runCatching { refund(prepayCredits) }
                    withdrawn = false
                }
            }
            if (prepayCredits > 0L) {
                if (!withdraw(prepayCredits)) return false
                withdrawn = true
            }
            return try {
                val moved = moveCargo(
                    { shelf, id, amount -> movedToFleet += Triple(shelf, id, amount) },
                    { shelf, id, amount -> movedToShelf += Triple(shelf, id, amount) },
                )
                if (!moved) {
                    rollbackAll()
                    return false
                }
                onCommitted()
                true
            } catch (e: RuntimeException) {
                rollbackAll()
                onError(e)
                false
            } catch (e: Error) {
                rollbackAll()
                onError(e)
                throw e
            }
        }

        /** Diagnostic context shared by trade, offload, dispatch and procurement logs. */
        internal fun diagTag(marketId: String): String {
            val date = Global.getSector()?.clock?.dateString ?: "?"
            val backend = if (Economy.usesLtv) "ltv" else "vanilla"
            return listOf("date=$date", "mode=${GameMode.modeName()}", "econ=$backend", "market=$marketId").joinToString(" ")
        }

        internal fun localAuthorizedStorage(
            hasStorage: Boolean,
            playerHasAccess: Boolean,
            sameLocation: Boolean,
        ): Unit? = if (hasStorage && playerHasAccess && sameLocation) Unit else null

        internal fun estimatedCommodityShelf(market: MarketAPI, sub: SubmarketAPI, commodityId: String, current: Float): Int {
            val data = market.getCommodityData(commodityId) ?: return current.toInt()
            return estimatedShelf(sub.plugin, data, current, ShelfAvailability.multiplier(sub, commodityId))
        }

        // Opening a market resets its restock clock even when less than one unit has accrued.
        internal fun estimatedShelf(
            plugin: SubmarketPlugin,
            data: CommodityOnMarketAPI,
            current: Float,
            availability: Float,
            nonEcon: Boolean = data.isNonEcon,
            meta: Boolean = data.commodity?.isMeta == true,
        ): Int {
            if (nonEcon || meta) return current.toInt()
            if (plugin !is BaseSubmarketPlugin || plugin.sinceLastCargoUpdate <= 0f) return current.toInt()
            val limit = plugin.getStockpileLimit(data) * availability
            val days = plugin.sinceLastCargoUpdate
            return when {
                current > limit -> {
                    val decay = (current - limit) * (2f / 30f) * days * availability
                    if (decay >= 1f) maxOf(limit, current - decay).toInt() else current.toInt()
                }
                plugin.shouldHaveCommodity(data) -> {
                    val add = (limit / 30f) * plugin.getStockpilingAddRateMult(data) * days
                    val projected = current + add
                    if (projected < 1f) current.toInt() else minOf(limit, projected).toInt()
                }
                else -> current.toInt()
            }
        }

        // Completed buys no longer reserve stock. Patch every faction's snapshot before the next group plans.
        internal fun updateShelf(sub: SubmarketAPI) {
            val black = sub.plugin is BlackMarketPlugin
            if (!black && sub.specId != Submarkets.SUBMARKET_OPEN) return
            for (markets in byFaction.values) {
                val view = markets.snapshot?.firstOrNull { it.id == sub.market.id } ?: continue
                for ((id, quote) in view.quotes) {
                    if (quote.blackMarket == black) quote.shelf = sub.cargo.getCommodityQuantity(id).toInt()
                }
            }
        }

        private fun payTariffs() = ModSettings.current.behavior.payTariffs

        fun forFaction(faction: FactionAPI): StarsectorTradeMarkets = byFaction.getOrPut(faction.id) { StarsectorTradeMarkets(faction.id) }

        /** Drops every cache, e.g. after loading a save or changing settings. */
        fun resetCaches() {
            byFaction.clear()
            lastOffloadKeptKey.clear()
            inFlightTxKeys.clear()
            committedTxResults.clear()
            TravelCache.clear()
            TradeBooks.resetWarnings()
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
