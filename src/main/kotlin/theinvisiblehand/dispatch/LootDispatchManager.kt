package theinvisiblehand.dispatch

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.CampaignEventListener
import com.fs.starfarer.api.campaign.CampaignFleetAPI
import com.fs.starfarer.api.campaign.CargoAPI
import com.fs.starfarer.api.campaign.FactionAPI
import com.fs.starfarer.api.campaign.SectorEntityToken
import com.fs.starfarer.api.campaign.econ.MarketAPI
import com.fs.starfarer.api.impl.campaign.fleets.FleetFactoryV3
import com.fs.starfarer.api.impl.campaign.fleets.FleetParamsV3
import com.fs.starfarer.api.impl.campaign.ids.Commodities
import com.fs.starfarer.api.impl.campaign.ids.FleetTypes
import com.fs.starfarer.api.impl.campaign.ids.Submarkets
import com.fs.starfarer.api.campaign.SpecialItemData
import com.fs.starfarer.api.impl.campaign.fleets.RouteLocationCalculator
import com.fs.starfarer.api.impl.campaign.intel.BaseIntelPlugin
import com.fs.starfarer.api.impl.campaign.intel.MessageIntel
import com.fs.starfarer.api.util.Misc
import java.io.Serializable
import kotlin.math.max
import kotlin.math.min

class LootDispatchManager private constructor() {
    companion object {
        private const val PERSIST_KEY = "tih_loot_dispatch_manager"
        internal const val MEM_KEY_DISPATCH_ID = "\$tih_loot_dispatch_id"
        internal const val MEM_KEY_SCRIPT_INSTANCE = "\$tih_loot_dispatch_script"

        fun get(): LootDispatchManager {
            val data = Global.getSector().persistentData
            val existing = data[PERSIST_KEY] as? LootDispatchManager
            if (existing != null) return existing

            val created = LootDispatchManager()
            data[PERSIST_KEY] = created
            return created
        }

        fun requestDispatchFromPlayer(sourceFleet: CampaignFleetAPI = Global.getSector().playerFleet): DispatchRequestResult {
            return get().requestDispatchFromPlayerInternal(sourceFleet)
        }

        fun activeDispatchCount(): Int = get().records().size
        fun restoreAfterLoad() = get().restoreAfterLoad()
        internal fun listMarketChoicesForDispatch(
            dispatchId: String,
            limit: Int = 12,
            useSourceFleetCargo: Boolean = false,
            selectionSpec: LootDispatchCargoSelectionSpec? = null
        ): List<MarketChoice> = get().listMarketChoicesForDispatchInternal(dispatchId, limit, useSourceFleetCargo, selectionSpec)

        internal fun buildCommodityPickerCargo(
            dispatchId: String,
            useSourceFleetCargo: Boolean = true
        ): CargoAPI = get().buildCommodityPickerCargoInternal(dispatchId, useSourceFleetCargo)

        internal fun buildCargoSelectionSpec(cargo: CargoAPI): LootDispatchCargoSelectionSpec = get().buildCargoSelectionSpecInternal(cargo)
        internal fun transferSellableLootFromSource(
            dispatchId: String,
            selectionSpec: LootDispatchCargoSelectionSpec? = null
        ): TransferResult = get().transferSellableLootFromSourceInternal(dispatchId, selectionSpec)

        internal fun launchDispatchToMarket(dispatchId: String, marketId: String): Boolean = get().launchDispatchToMarketInternal(dispatchId, marketId)
        internal fun findBestMarketChoiceForDispatch(
            dispatchId: String,
            useSourceFleetCargo: Boolean,
            selectionSpec: LootDispatchCargoSelectionSpec
        ): MarketChoice? = get().findBestMarketChoiceForDispatchInternal(dispatchId, useSourceFleetCargo, selectionSpec)
        internal fun findMarketChoiceForDispatchTarget(
            dispatchId: String,
            marketId: String,
            useSourceFleetCargo: Boolean,
            selectionSpec: LootDispatchCargoSelectionSpec
        ): MarketChoice? = get().findMarketChoiceForDispatchTargetInternal(dispatchId, marketId, useSourceFleetCargo, selectionSpec)
        internal fun dismissDispatch(dispatchId: String, returnTransferredCargo: Boolean, reason: String) =
            get().dismissDispatchInternal(dispatchId, returnTransferredCargo, reason)
        internal fun findMarketById(marketId: String?): MarketAPI? = get().findMarketByIdInternal(marketId)
        internal fun pickFallbackMarketForCurrentCargo(sourceFleet: CampaignFleetAPI): MarketAPI? = get().pickFallbackMarketForCurrentCargoInternal(sourceFleet)
        internal fun getRecord(dispatchId: String): DispatchRecord? = get().records()[dispatchId]
        internal fun findFleetById(fleetId: String?): CampaignFleetAPI? = get().findFleetByIdInternal(fleetId)
        internal fun updateStage(dispatchId: String, stage: DispatchStage, reason: String) = get().updateStage(dispatchId, stage, reason)
        internal fun updateTargetMarket(dispatchId: String, marketId: String) = get().updateTargetMarket(dispatchId, marketId)
        internal fun failDispatch(dispatchId: String, reason: String) = get().failDispatch(dispatchId, reason)
        internal fun completeDispatch(dispatchId: String, reason: String = "Completed") = get().completeDispatch(dispatchId, reason)
        internal fun executeSaleAtMarket(dispatchId: String, dispatchFleet: CampaignFleetAPI, market: MarketAPI): SellExecutionResult =
            get().executeSaleAtMarket(dispatchId, dispatchFleet, market)
        internal fun mergeAllCargo(from: CargoAPI, to: CargoAPI) = get().mergeAllCargo(from, to)
    }

    data class DispatchRequestResult(
        val success: Boolean,
        val message: String
    )

    data class TransferResult(
        val success: Boolean,
        val movedStacks: Int,
        val movedUnits: Int,
        val message: String
    )

    data class MarketChoice(
        val marketId: String,
        val marketName: String,
        val estimatedRevenue: Float,
        val estimatedProfit: Float,
        val estimatedDays: Float,
        val score: Float
    )

    data class SellExecutionResult(
        val totalRevenue: Float,
        val soldUnits: Int,
        val hasRemainingCargo: Boolean,
        val soldGoodsLabel: String = ""
    )

    private enum class SelectionKind {
        COMMODITY,
        WEAPON,
        FIGHTER,
        SPECIAL
    }

    internal enum class DispatchStage {
        PENDING_SPAWN,
        INTERCEPT_PLAYER,
        WAITING_TRANSFER,
        TRAVEL_TO_SELL,
        SELLING,
        RETURN_TO_PLAYER,
        MERGE_BACK,
        STANDING_DOWN,
        DONE,
        FAILED
    }

    private data class SellableSelection(
        val key: LootDispatchCargoKey,
        val kind: SelectionKind,
        val quantity: Float,
        val commodityId: String? = null,
        val weaponId: String? = null,
        val fighterId: String? = null,
        val specialData: SpecialItemData? = null,
        val baseValuePerUnit: Float = 0f
    )

    internal data class DispatchRecord(
        var dispatchId: String,
        var sourceFleetId: String,
        var dispatchFleetId: String = "",
        var targetMarketId: String = "",
        var stage: DispatchStage = DispatchStage.PENDING_SPAWN,
        var stageReason: String = "Pending spawn",
        var updatedTimestamp: Long = 0L,
        var totalRevenueEarned: Float = 0f,
        var totalUnitsSold: Int = 0,
        var soldGoodsLabel: String = "",
        var launchNotificationSent: Boolean = false,
        var saleNotificationSent: Boolean = false
    ) : Serializable {
        companion object {
            private const val serialVersionUID = 1L
        }

        fun recordSaleResult(result: SellExecutionResult) {
            totalRevenueEarned += result.totalRevenue
            totalUnitsSold += result.soldUnits
            soldGoodsLabel = when {
                soldGoodsLabel.isBlank() -> result.soldGoodsLabel
                result.soldGoodsLabel.isBlank() -> soldGoodsLabel
                soldGoodsLabel == result.soldGoodsLabel -> soldGoodsLabel
                else -> "mixed"
            }
        }

        fun markCompletedAtMarket(marketName: String, timestamp: Long) {
            stage = DispatchStage.DONE
            stageReason = "Finished selling at $marketName"
            updatedTimestamp = timestamp
        }

        fun markStandingDown(reason: String, timestamp: Long) {
            stage = DispatchStage.STANDING_DOWN
            stageReason = reason
            updatedTimestamp = timestamp
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun records(): MutableMap<String, DispatchRecord> {
        val data = Global.getSector().persistentData
        val existing = data["${PERSIST_KEY}_records"] as? MutableMap<String, DispatchRecord>
        if (existing != null) return existing
        val created = LinkedHashMap<String, DispatchRecord>()
        data["${PERSIST_KEY}_records"] = created
        return created
    }

    private fun requestDispatchFromPlayerInternal(sourceFleet: CampaignFleetAPI?): DispatchRequestResult {
        if (sourceFleet == null) {
            return DispatchRequestResult(false, "Source fleet not found")
        }
        val dispatchId = "tih_dispatch_${Global.getSector().clock.timestamp}_${(Math.random() * 100000).toInt()}"
        records()[dispatchId] = DispatchRecord(
            dispatchId = dispatchId,
            sourceFleetId = sourceFleet.id,
            updatedTimestamp = Global.getSector().clock.timestamp
        )
        scheduleSpawn(dispatchId, sourceFleet.id, 0.1f)
        return DispatchRequestResult(true, "Loot dispatch requested")
    }

    private fun scheduleSpawn(dispatchId: String, sourceFleetId: String, delayDays: Float) {
        Global.getSector().addTransientScript(object : com.fs.starfarer.api.EveryFrameScript {
            private var elapsed = 0f
            override fun isDone(): Boolean = elapsed >= delayDays
            override fun runWhilePaused(): Boolean = false
            override fun advance(amount: Float) {
                elapsed += Global.getSector().clock.convertToDays(amount)
                if (elapsed >= delayDays) {
                    spawnDispatchFromPending(dispatchId)
                }
            }
        })
    }

    private fun spawnDispatchFromPending(dispatchId: String) {
        val record = records()[dispatchId] ?: return
        val sourceFleet = findFleetByIdInternal(record.sourceFleetId) ?: return
        val dispatchFleet = createDispatchFleet(sourceFleet) ?: return
        sourceFleet.containingLocation?.addEntity(dispatchFleet)
        dispatchFleet.setLocation(sourceFleet.location.x + 100f, sourceFleet.location.y + 100f)
        dispatchFleet.memoryWithoutUpdate.set(MEM_KEY_DISPATCH_ID, dispatchId)
        dispatchFleet.addScript(LootDispatchFleetScript(dispatchId))

        record.dispatchFleetId = dispatchFleet.id
        record.stage = DispatchStage.INTERCEPT_PLAYER
        record.stageReason = "Dispatch fleet spawned"
        record.updatedTimestamp = Global.getSector().clock.timestamp

        Global.getLogger(this::class.java).info(
            "Dispatch $dispatchId spawned as ${dispatchFleet.name} near ${sourceFleet.name}"
        )
    }

    internal fun updateStage(dispatchId: String, stage: DispatchStage, reason: String) {
        val record = records()[dispatchId] ?: return
        record.stage = stage
        record.stageReason = reason
        record.updatedTimestamp = Global.getSector().clock.timestamp
    }

    internal fun updateTargetMarket(dispatchId: String, marketId: String) {
        val record = records()[dispatchId] ?: return
        record.targetMarketId = marketId
        record.updatedTimestamp = Global.getSector().clock.timestamp
    }

    private fun launchDispatchToMarketInternal(dispatchId: String, marketId: String): Boolean {
        val market = findMarketByIdInternal(marketId) ?: return false
        if (market.primaryEntity == null) return false

        val record = records()[dispatchId] ?: return false
        record.targetMarketId = market.id
        record.stage = DispatchStage.TRAVEL_TO_SELL
        record.stageReason = "Player selected destination ${market.name}"
        record.updatedTimestamp = Global.getSector().clock.timestamp

        if (!record.launchNotificationSent) {
            val marketColor = market.textColorForFactionOrPlanet ?: Misc.getHighlightColor()
            sendNotification(
                LootDispatchNotificationFormatter.createLaunchContent(
                    destinationMarketName = market.name,
                    destinationMarketColor = marketColor
                )
            )
            record.launchNotificationSent = true
        }
        return true
    }

    private fun dismissDispatchInternal(dispatchId: String, returnTransferredCargo: Boolean, reason: String) {
        val record = records()[dispatchId] ?: return
        val fleet = findFleetByIdInternal(record.dispatchFleetId)
        if (returnTransferredCargo && fleet != null && !fleet.cargo.isEmpty) {
            val recipient = findFleetByIdInternal(record.sourceFleetId) ?: Global.getSector().playerFleet
            if (recipient != null) {
                mergeAllCargo(fleet.cargo, recipient.cargo)
            }
        }
        record.markStandingDown(reason, Global.getSector().clock.timestamp)
    }

    private fun transferSellableLootFromSourceInternal(
        dispatchId: String,
        selectionSpec: LootDispatchCargoSelectionSpec? = null
    ): TransferResult {
        val record = records()[dispatchId]
            ?: return TransferResult(false, 0, 0, "Dispatch record missing")
        val sourceFleet = findFleetByIdInternal(record.sourceFleetId)
            ?: return TransferResult(false, 0, 0, "Source fleet not found")
        val dispatchFleet = findFleetByIdInternal(record.dispatchFleetId)
            ?: return TransferResult(false, 0, 0, "Dispatch fleet not found")

        val selections = collectSellableSelections(sourceFleet.cargo, selectionSpec)
        if (selections.isEmpty()) {
            return TransferResult(false, 0, 0, "No sellable loot available to transfer")
        }

        var movedStacks = 0
        var movedUnits = 0
        for (selection in selections) {
            val movedQty = transferSelection(selection, sourceFleet.cargo, dispatchFleet.cargo)
            if (movedQty > 0f) {
                movedStacks += 1
                movedUnits += movedQty.toInt()
            }
        }

        sourceFleet.cargo.removeEmptyStacks()
        dispatchFleet.cargo.removeEmptyStacks()

        if (movedStacks <= 0) {
            return TransferResult(false, 0, 0, "Could not move any loot")
        }

        val recordToUpdate = records()[dispatchId] ?: return TransferResult(true, movedStacks, movedUnits, "Transferred $movedUnits units across $movedStacks stacks")
        recordToUpdate.stage = DispatchStage.WAITING_TRANSFER
        recordToUpdate.stageReason = "Loot transferred; waiting for destination"
        recordToUpdate.updatedTimestamp = Global.getSector().clock.timestamp

        return TransferResult(true, movedStacks, movedUnits, "Transferred $movedUnits units across $movedStacks stacks")
    }

    private fun listMarketChoicesForDispatchInternal(
        dispatchId: String,
        limit: Int = 12,
        useSourceFleetCargo: Boolean = false,
        selectionSpec: LootDispatchCargoSelectionSpec? = null
    ): List<MarketChoice> {
        val record = records()[dispatchId] ?: return emptyList()
        val evaluationFleet = if (useSourceFleetCargo) {
            findFleetByIdInternal(record.sourceFleetId)
        } else {
            findFleetByIdInternal(record.dispatchFleetId)
        } ?: return emptyList()

        val selections = collectSellableSelections(evaluationFleet.cargo, selectionSpec)
        if (selections.isEmpty()) return emptyList()

        return evaluateMarketChoices(evaluationFleet, selections)
            .sortedByDescending { it.score }
            .take(limit.coerceAtLeast(1))
    }

    private fun findBestMarketChoiceForDispatchInternal(
        dispatchId: String,
        useSourceFleetCargo: Boolean,
        selectionSpec: LootDispatchCargoSelectionSpec
    ): MarketChoice? {
        return listMarketChoicesForDispatchInternal(
            dispatchId = dispatchId,
            limit = 1,
            useSourceFleetCargo = useSourceFleetCargo,
            selectionSpec = selectionSpec
        ).firstOrNull()
    }

    private fun findMarketChoiceForDispatchTargetInternal(
        dispatchId: String,
        marketId: String,
        useSourceFleetCargo: Boolean,
        selectionSpec: LootDispatchCargoSelectionSpec
    ): MarketChoice? {
        val record = records()[dispatchId] ?: return null
        val evaluationFleet = if (useSourceFleetCargo) {
            findFleetByIdInternal(record.sourceFleetId)
        } else {
            findFleetByIdInternal(record.dispatchFleetId)
        } ?: return null

        val selections = collectSellableSelections(evaluationFleet.cargo, selectionSpec)
        if (selections.isEmpty()) return null

        return evaluateMarketChoices(evaluationFleet, selections)
            .firstOrNull { it.marketId == marketId }
    }

    private fun buildCommodityPickerCargoInternal(
        dispatchId: String,
        useSourceFleetCargo: Boolean = true
    ): CargoAPI {
        val empty = Global.getFactory().createCargo(false)
        val record = records()[dispatchId] ?: return empty
        val fleet = if (useSourceFleetCargo) {
            findFleetByIdInternal(record.sourceFleetId)
        } else {
            findFleetByIdInternal(record.dispatchFleetId)
        } ?: return empty

        val copy = fleet.cargo.createCopy()

        for (stack in copy.stacksCopy) {
            if (stack.isCommodityStack) {
                val commodityId = stack.commodityId ?: continue
                if (!LootDispatchSellableCargoRules.isSellableCommodity(commodityId)) {
                    copy.removeCommodity(commodityId, stack.size)
                }
            }
        }

        copy.removeEmptyStacks()
        copy.sort()
        return copy
    }

    private fun buildCargoSelectionSpecInternal(cargo: CargoAPI): LootDispatchCargoSelectionSpec {
        val quantities = LinkedHashMap<LootDispatchCargoKey, Float>()
        for (selection in collectSellableSelections(cargo)) {
            quantities[selection.key] = selection.quantity
        }
        return LootDispatchCargoSelectionSpec(quantities)
    }

    fun completeDispatch(dispatchId: String, reason: String = "Completed") {
        val record = records().remove(dispatchId) ?: return
        val fleet = findFleetByIdInternal(record.dispatchFleetId)
        if (fleet != null) {
            fleet.memoryWithoutUpdate.unset(MEM_KEY_SCRIPT_INSTANCE)
            fleet.memoryWithoutUpdate.unset(MEM_KEY_DISPATCH_ID)
            safelyDespawnDispatchFleet(fleet)
        }
        Global.getLogger(this::class.java).info("Dispatch $dispatchId completed: $reason")
    }

    fun failDispatch(dispatchId: String, reason: String) {
        val record = records()[dispatchId] ?: return
        updateStage(dispatchId, DispatchStage.FAILED, reason)

        val fleet = findFleetByIdInternal(record.dispatchFleetId)
        if (fleet != null) {
            val source = findFleetByIdInternal(record.sourceFleetId) ?: Global.getSector().playerFleet
            if (source != null) {
                mergeAllCargo(fleet.cargo, source.cargo)
            }
        }
        completeDispatch(dispatchId, "Failed: $reason")
    }

    private fun restoreAfterLoad() {
        val logger = Global.getLogger(this::class.java)
        val toRemove = mutableListOf<String>()

        for ((dispatchId, record) in records().toMap()) {
            if (record.stage == DispatchStage.DONE || record.stage == DispatchStage.FAILED) {
                toRemove += dispatchId
                continue
            }

            if (record.stage == DispatchStage.PENDING_SPAWN || record.dispatchFleetId.isBlank()) {
                scheduleSpawn(dispatchId, record.sourceFleetId, 0.2f)
                continue
            }

            val fleet = findFleetByIdInternal(record.dispatchFleetId)
            if (fleet == null) {
                logger.warn("Dispatch record $dispatchId has no fleet, removing stale record")
                toRemove += dispatchId
                continue
            }

            fleet.memoryWithoutUpdate.unset(MEM_KEY_SCRIPT_INSTANCE)
            if (fleet.memoryWithoutUpdate.getString(MEM_KEY_DISPATCH_ID).isNullOrBlank()) {
                fleet.memoryWithoutUpdate.set(MEM_KEY_DISPATCH_ID, dispatchId)
            }
            fleet.addScript(LootDispatchFleetScript(dispatchId))
        }

        for (id in toRemove) {
            records().remove(id)
        }
    }

    private fun findFleetByIdInternal(fleetId: String?): CampaignFleetAPI? {
        if (fleetId.isNullOrBlank()) return null
        val sector = Global.getSector()
        for (location in sector.allLocations) {
            for (fleet in location.fleets) {
                if (fleet.id == fleetId) return fleet
            }
        }
        return null
    }

    private fun findMarketByIdInternal(marketId: String?): MarketAPI? {
        if (marketId.isNullOrBlank()) return null
        return Global.getSector().economy.getMarket(marketId)
    }

    private fun pickFallbackMarketForCurrentCargoInternal(sourceFleet: CampaignFleetAPI): MarketAPI? {
        val selections = collectSellableSelections(sourceFleet.cargo)
        if (selections.isEmpty()) return findNearestAccessibleMarket(sourceFleet)

        return evaluateMarketChoices(sourceFleet, selections)
            .maxByOrNull { it.score }
            ?.let { findMarketByIdInternal(it.marketId) }
            ?: findNearestAccessibleMarket(sourceFleet)
    }

    fun executeSaleAtMarket(dispatchId: String, dispatchFleet: CampaignFleetAPI, market: MarketAPI): SellExecutionResult {
        val cargo = dispatchFleet.cargo
        val stacks = cargo.stacksCopy
        val record = records()[dispatchId]

        var totalRevenue = 0f
        var soldUnits = 0
        val soldGoodsNames = LinkedHashSet<String>()

        val tariffMultiplier = (1f - market.tariff.modifiedValue).coerceIn(0.1f, 1f)

        for (stack in stacks) {
            if (stack.isCommodityStack) {
                val commodityId = stack.commodityId ?: continue
                if (!LootDispatchSellableCargoRules.isSellableCommodity(commodityId)) continue

                val qty = stack.size
                if (qty <= 0f) continue

                val sellPrice = market.getDemandPrice(commodityId, qty.toDouble(), true)
                if (sellPrice > 0f) {
                    totalRevenue += sellPrice
                    soldUnits += qty.toInt()
                    soldGoodsNames += Misc.ucFirst(stack.displayName)
                    cargo.removeCommodity(commodityId, qty)
                }
                continue
            }

            if (stack.isWeaponStack) {
                val weaponId = stack.data as? String ?: continue
                if (!LootDispatchSellableCargoRules.isSellableWeapon(weaponId)) continue
                val qty = stack.size
                if (qty <= 0f) continue
                val sellValue = stack.baseValuePerUnit * qty * tariffMultiplier
                if (sellValue > 0f) {
                    totalRevenue += sellValue
                    soldUnits += qty.toInt()
                    soldGoodsNames += Misc.ucFirst(stack.displayName)
                    cargo.removeItems(stack.type, stack.data, qty)
                }
                continue
            }

            if (stack.isFighterWingStack) {
                val fighterId = stack.data as? String ?: continue
                if (!LootDispatchSellableCargoRules.isSellableFighter(fighterId)) continue
                val qty = stack.size
                if (qty <= 0f) continue
                val sellValue = stack.baseValuePerUnit * qty * tariffMultiplier
                if (sellValue > 0f) {
                    totalRevenue += sellValue
                    soldUnits += qty.toInt()
                    soldGoodsNames += Misc.ucFirst(stack.displayName)
                    cargo.removeItems(stack.type, stack.data, qty)
                }
                continue
            }

            if (stack.isSpecialStack) {
                val specialData = stack.data as? SpecialItemData ?: continue
                if (!LootDispatchSellableCargoRules.isSellableSpecialItem(specialData.id, specialData.data)) continue
                val qty = stack.size
                if (qty <= 0f) continue
                val sellValue = stack.baseValuePerUnit * qty * tariffMultiplier
                if (sellValue > 0f) {
                    totalRevenue += sellValue
                    soldUnits += qty.toInt()
                    cargo.removeItems(stack.type, stack.data, qty)
                }
            }
        }

        cargo.removeEmptyStacks()

        val creditRecipient = record?.sourceFleetId?.let { findFleetByIdInternal(it) } ?: Global.getSector().playerFleet
        if (creditRecipient != null && totalRevenue > 0f) {
            creditRecipient.cargo.credits.add(totalRevenue)
        }
        if (creditRecipient != null && !cargo.isEmpty) {
            mergeAllCargo(cargo, creditRecipient.cargo)
        }
        cargo.removeEmptyStacks()

        val result = SellExecutionResult(
            totalRevenue = totalRevenue,
            soldUnits = soldUnits,
            hasRemainingCargo = !cargo.isEmpty,
            soldGoodsLabel = LootDispatchNotificationFormatter.summarizeSoldGoodsName(soldGoodsNames)
        )
        if (record != null) {
            record.recordSaleResult(result)
            if (!record.saleNotificationSent) {
                val creditedAmount = Misc.getDGSCredits(record.totalRevenueEarned)
                val marketColor = market.textColorForFactionOrPlanet ?: Misc.getHighlightColor()
                sendNotification(
                    LootDispatchNotificationFormatter.createSaleCompletedContent(
                        marketName = market.name,
                        marketColor = marketColor,
                        soldUnits = record.totalUnitsSold,
                        soldGoodsLabel = record.soldGoodsLabel.ifBlank { "mixed" },
                        soldGoodsColor = Misc.getHighlightColor(),
                        creditedAmount = creditedAmount,
                        creditedAmountColor = Misc.getPositiveHighlightColor()
                    )
                )
                record.saleNotificationSent = true
            }
        }
        return result
    }

    private fun mergeAllCargo(from: CargoAPI, to: CargoAPI) {
        for (stack in from.stacksCopy) {
            when {
                stack.isCommodityStack -> to.addCommodity(stack.commodityId, stack.size)
                stack.isWeaponStack -> to.addWeapons(stack.data as String, stack.size.toInt())
                stack.isFighterWingStack -> to.addFighters(stack.data as String, stack.size.toInt())
                stack.isSpecialStack -> to.addSpecial(stack.data as SpecialItemData, stack.size)
            }
        }
        from.clear()
    }

    private fun collectSellableSelections(
        cargo: CargoAPI,
        selectionSpec: LootDispatchCargoSelectionSpec? = null
    ): List<SellableSelection> {
        val selections = mutableListOf<SellableSelection>()

        for (stack in cargo.stacksCopy) {
            if (stack.isCommodityStack) {
                val commodityId = stack.commodityId ?: continue
                val key = LootDispatchCargoKey.Commodity(commodityId)
                val availableQty = stack.size
                if (availableQty <= 0f) continue
                if (!LootDispatchSellableCargoRules.isSellableCommodity(commodityId)) continue
                val qty = selectionSpec?.selectedQuantityFor(key, availableQty) ?: availableQty
                if (qty <= 0f) continue
                selections += SellableSelection(key, SelectionKind.COMMODITY, qty, commodityId = commodityId, baseValuePerUnit = stack.baseValuePerUnit.toFloat())
                continue
            }
            if (stack.isWeaponStack) {
                val weaponId = stack.data as? String ?: continue
                val key = LootDispatchCargoKey.Weapon(weaponId)
                val availableQty = stack.size.toFloat()
                if (availableQty <= 0f) continue
                val qty = selectionSpec?.selectedQuantityFor(key, availableQty) ?: availableQty
                if (qty <= 0f) continue
                selections += SellableSelection(key, SelectionKind.WEAPON, qty, weaponId = weaponId, baseValuePerUnit = stack.baseValuePerUnit.toFloat())
                continue
            }
            if (stack.isFighterWingStack) {
                val fighterId = stack.data as? String ?: continue
                val key = LootDispatchCargoKey.Fighter(fighterId)
                val availableQty = stack.size.toFloat()
                if (availableQty <= 0f) continue
                val qty = selectionSpec?.selectedQuantityFor(key, availableQty) ?: availableQty
                if (qty <= 0f) continue
                selections += SellableSelection(key, SelectionKind.FIGHTER, qty, fighterId = fighterId, baseValuePerUnit = stack.baseValuePerUnit.toFloat())
                continue
            }
            if (stack.isSpecialStack) {
                val specialData = stack.data as? SpecialItemData ?: continue
                val key = LootDispatchCargoKey.Special(specialData.id, specialData.data)
                val availableQty = stack.size
                if (availableQty <= 0f) continue
                val qty = selectionSpec?.selectedQuantityFor(key, availableQty) ?: availableQty
                if (qty <= 0f) continue
                selections += SellableSelection(key, SelectionKind.SPECIAL, qty, specialData = specialData, baseValuePerUnit = stack.baseValuePerUnit.toFloat())
            }
        }
        return selections
    }

    private fun addSelectionToCargo(selection: SellableSelection, cargo: CargoAPI) {
        when (selection.kind) {
            SelectionKind.COMMODITY -> cargo.addCommodity(selection.commodityId ?: return, selection.quantity)
            SelectionKind.WEAPON -> cargo.addWeapons(selection.weaponId ?: return, selection.quantity.toInt())
            SelectionKind.FIGHTER -> cargo.addFighters(selection.fighterId ?: return, selection.quantity.toInt())
            SelectionKind.SPECIAL -> cargo.addSpecial(selection.specialData ?: return, selection.quantity)
        }
    }

    private fun transferSelection(selection: SellableSelection, from: CargoAPI, to: CargoAPI): Float {
        return when (selection.kind) {
            SelectionKind.COMMODITY -> {
                val commodityId = selection.commodityId ?: return 0f
                val available = from.getCommodityQuantity(commodityId)
                val qty = min(selection.quantity, available)
                if (qty <= 0f) return 0f
                from.removeCommodity(commodityId, qty)
                to.addCommodity(commodityId, qty)
                qty
            }
            SelectionKind.WEAPON -> {
                val id = selection.weaponId ?: return 0f
                val qty = min(selection.quantity.toInt(), from.getNumWeapons(id))
                if (qty <= 0) return 0f
                from.removeWeapons(id, qty)
                to.addWeapons(id, qty)
                qty.toFloat()
            }
            SelectionKind.FIGHTER -> {
                val id = selection.fighterId ?: return 0f
                val qty = min(selection.quantity.toInt(), from.getNumFighters(id))
                if (qty <= 0) return 0f
                from.removeFighters(id, qty)
                to.addFighters(id, qty)
                qty.toFloat()
            }
            SelectionKind.SPECIAL -> {
                val specialData = selection.specialData ?: return 0f
                val qty = selection.quantity
                if (qty <= 0f) return 0f
                from.removeItems(CargoAPI.CargoItemType.SPECIAL, specialData, qty)
                to.addSpecial(specialData, qty)
                qty
            }
        }
    }

    private fun evaluateMarketChoices(
        sourceFleet: CampaignFleetAPI,
        selections: List<SellableSelection>
    ): List<MarketChoice> {
        val economy = Global.getSector().economy
        val candidates = economy.marketsCopy.filter { market ->
            !market.isHidden &&
                sourceFleet.faction?.isHostileTo(market.faction) != true &&
                market.hasSubmarket(Submarkets.SUBMARKET_OPEN) &&
                market.primaryEntity != null
        }
        if (candidates.isEmpty()) return emptyList()

        val supplyCostPerDay = sourceFleet.logistics.totalSuppliesPerDay
        val supplyBasePrice = economy.getCommoditySpec(Commodities.SUPPLIES)?.basePrice ?: 30f
        val fuelCostPerLY = sourceFleet.logistics.fuelCostPerLightYear
        val fuelBasePrice = economy.getCommoditySpec(Commodities.FUEL)?.basePrice ?: 25f

        val choices = ArrayList<MarketChoice>(candidates.size)
        for (market in candidates) {
            val entity = market.primaryEntity ?: continue
            val days = max(RouteLocationCalculator.getTravelDays(sourceFleet, entity), 1f)
            val distLY = Misc.getDistanceLY(sourceFleet, entity)
            val travelCost = (supplyCostPerDay * days * supplyBasePrice) + (fuelCostPerLY * distLY * fuelBasePrice)
            val estimatedSell = estimateSellRevenue(market, selections)
            val estimatedProfit = estimatedSell - travelCost
            val score = estimatedProfit
            choices += MarketChoice(market.id, market.name, estimatedSell, estimatedProfit, days, score)
        }
        return choices
    }

    private fun estimateSellRevenue(market: MarketAPI, selections: List<SellableSelection>): Float {
        var total = 0f
        val tariffMultiplier = (1f - market.tariff.modifiedValue).coerceIn(0.1f, 1f)
        for (selection in selections) {
            when (selection.kind) {
                SelectionKind.COMMODITY -> {
                    val commodityId = selection.commodityId ?: continue
                    total += market.getDemandPrice(commodityId, selection.quantity.toDouble(), true)
                }
                SelectionKind.WEAPON, SelectionKind.FIGHTER, SelectionKind.SPECIAL -> {
                    total += selection.baseValuePerUnit * selection.quantity * tariffMultiplier
                }
            }
        }
        return total
    }

    private fun createDispatchFleet(sourceFleet: CampaignFleetAPI): CampaignFleetAPI? {
        val params = FleetParamsV3(
            sourceFleet.location,
            sourceFleet.faction.id,
            null,
            FleetTypes.TRADE_SMALL,
            0f,
            40f,
            10f,
            0f,
            0f,
            0f,
            0f
        )
        val fleet = FleetFactoryV3.createFleet(params) ?: return null
        fleet.name = "${sourceFleet.name} - Loot Dispatch"
        fleet.isNoFactionInName = true
        fleet.setAIMode(true)
        fleet.setNoAutoDespawn(true)
        return fleet
    }

    private fun findNearestAccessibleMarket(sourceFleet: CampaignFleetAPI): MarketAPI? {
        val markets = Global.getSector().economy.marketsCopy.filter { market ->
            !market.isHidden &&
                sourceFleet.faction?.isHostileTo(market.faction) != true &&
                market.hasSubmarket(Submarkets.SUBMARKET_OPEN) &&
                market.primaryEntity != null
        }
        return markets.minByOrNull { market -> Misc.getDistanceLY(sourceFleet, market.primaryEntity) }
    }

    private fun safelyDespawnDispatchFleet(fleet: CampaignFleetAPI) {
        try {
            Global.getSector().reportFleetDespawned(fleet, CampaignEventListener.FleetDespawnReason.OTHER, null)
        } catch (_: Throwable) {
        }
        val location = fleet.containingLocation
        if (location != null) {
            location.removeEntity(fleet)
        } else {
            fleet.despawn(CampaignEventListener.FleetDespawnReason.OTHER, 0f)
        }
    }

    private fun sendNotification(content: LootDispatchNotificationContent) {
        val intel = MessageIntel(content.title, Misc.getBasePlayerColor())
        for (line in content.lines) {
            if (line.highlights.isNotEmpty()) {
                intel.addLine(
                    BaseIntelPlugin.BULLET + line.format,
                    Misc.getTextColor(),
                    line.highlights.toTypedArray(),
                    *line.highlightColors.toTypedArray()
                )
            } else {
                intel.addLine(BaseIntelPlugin.BULLET + line.format, Misc.getTextColor())
            }
        }
        intel.icon = LootDispatchNotificationFormatter.ICON_PATH
        intel.sound = "ui_intel_log_update"
        Global.getSector().campaignUI.addMessage(intel)
    }
}
