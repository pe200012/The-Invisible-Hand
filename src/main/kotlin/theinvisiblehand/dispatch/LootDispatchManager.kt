package theinvisiblehand.dispatch

import com.fs.starfarer.api.EveryFrameScript
import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.CampaignEventListener.FleetDespawnReason
import com.fs.starfarer.api.campaign.CampaignFleetAPI
import com.fs.starfarer.api.campaign.FleetAssignment
import com.fs.starfarer.api.campaign.SectorEntityToken
import com.fs.starfarer.api.impl.campaign.fleets.FleetFactoryV3
import com.fs.starfarer.api.impl.campaign.fleets.FleetParamsV3
import com.fs.starfarer.api.impl.campaign.ids.Factions
import com.fs.starfarer.api.impl.campaign.ids.FleetTypes
import com.fs.starfarer.api.impl.campaign.intel.MessageIntel
import com.fs.starfarer.api.util.IntervalUtil
import com.fs.starfarer.api.util.Misc
import theinvisiblehand.config.ModSettings
import theinvisiblehand.core.dispatch.DispatchMode
import theinvisiblehand.core.dispatch.DispatchRecord
import theinvisiblehand.core.dispatch.DispatchStage
import theinvisiblehand.core.dispatch.ManifestLine
import theinvisiblehand.core.dispatch.singleGoodsName
import theinvisiblehand.core.time.daysSinceOrInfinity
import theinvisiblehand.game.CampaignClock
import theinvisiblehand.game.CargoRules
import theinvisiblehand.game.Fleets
import theinvisiblehand.game.Markets
import theinvisiblehand.text.Text
import java.io.Serializable

/**
 * Spawns and drives loot dispatch fleets. One instance lives in the sector's persistent data and runs
 * as a sector script. Saved: never rename or move this class.
 */
class LootDispatchManager private constructor() : EveryFrameScript, Serializable {

    enum class RequestResult { REQUESTED, LIMIT_REACHED }

    private var records: LinkedHashMap<String, DispatchRecord> = LinkedHashMap()

    @Transient
    private var interval: IntervalUtil? = null

    fun activeCount(): Int = records.size

    fun record(id: String): DispatchRecord? = records[id]

    fun request(): RequestResult {
        if (records.size >= ModSettings.current.dispatch.maxActive) return RequestResult.LIMIT_REACHED
        val id = "tih_dispatch_${Misc.genUID()}"
        records[id] = DispatchRecord(id, CampaignClock.now())
        return RequestResult.REQUESTED
    }

    override fun advance(amount: Float) {
        val tick = interval ?: IntervalUtil(TICK_MIN_DAYS, TICK_MAX_DAYS).also { interval = it }
        tick.advance(Misc.getDays(amount))
        if (!tick.intervalElapsed()) return
        val player = Global.getSector().playerFleet ?: return

        for (record in records.values.toList()) {
            try {
                step(record, player)
            } catch (e: RuntimeException) {
                log.error("Loot dispatch ${record.id} failed in ${record.stage}", e)
                finish(record, notifyKey = "dispatch.notify.failed")
            }
        }
    }

    override fun isDone(): Boolean = false

    override fun runWhilePaused(): Boolean = false

    private fun step(record: DispatchRecord, player: CampaignFleetAPI) {
        if (record.stage == DispatchStage.PENDING_SPAWN) {
            if (CampaignClock.daysSince(record.requestedAt) >= SPAWN_DELAY_DAYS) spawn(record, player)
            return
        }
        val fleet = Fleets.byId(record.fleetId)
        if (fleet == null) {
            // Destroyed or despawned; whatever it carried is gone.
            finish(record, notifyKey = if (record.manifestUnits() > 0) "dispatch.notify.lost" else null)
            return
        }
        Fleets.applySafetyFlags(fleet)
        when (record.stage) {
            DispatchStage.PENDING_SPAWN -> Unit
            DispatchStage.INTERCEPTING -> intercept(record, fleet, player)
            DispatchStage.AWAITING_ORDERS -> awaitOrders(record, fleet, player)
            DispatchStage.TRAVELING -> travel(record, fleet)
            DispatchStage.RETURNING -> returnCargo(record, fleet, player)
            DispatchStage.STANDING_DOWN -> standDown(record, fleet, player)
        }
    }

    // --- stages --------------------------------------------------------------------------------

    private fun spawn(record: DispatchRecord, player: CampaignFleetAPI) {
        val location = player.containingLocation
        val fleet = createFleet(player)
        if (fleet == null || location == null) {
            finish(record, notifyKey = "dispatch.notify.spawnFailed")
            return
        }
        location.addEntity(fleet)
        fleet.setLocation(player.location.x + SPAWN_OFFSET, player.location.y + SPAWN_OFFSET)
        fleet.memoryWithoutUpdate.set(MEM_DISPATCH_ID, record.id)
        Fleets.applySafetyFlags(fleet)
        record.fleetId = fleet.id
        record.stage = DispatchStage.INTERCEPTING
    }

    private fun intercept(record: DispatchRecord, fleet: CampaignFleetAPI, player: CampaignFleetAPI) {
        order(fleet, FleetAssignment.INTERCEPT, player, Text.format("dispatch.activity.intercepting", player.name))
        if (Misc.getDistance(fleet.location, player.location) <= MEET_DISTANCE && fleet.containingLocation === player.containingLocation) {
            record.stage = DispatchStage.AWAITING_ORDERS
        }
    }

    private fun awaitOrders(record: DispatchRecord, fleet: CampaignFleetAPI, player: CampaignFleetAPI) {
        val near = fleet.containingLocation === player.containingLocation &&
            Misc.getDistance(fleet.location, player.location) <= FOLLOW_DISTANCE
        if (!near) {
            order(fleet, FleetAssignment.INTERCEPT, player, Text.format("dispatch.activity.intercepting", player.name))
            return
        }
        order(fleet, FleetAssignment.ORBIT_PASSIVE, player, Text.get("dispatch.activity.awaiting"))
        val ui = Global.getSector().campaignUI
        if (ui.currentInteractionDialog != null || ui.isShowingDialog || ui.isShowingMenu) return
        if (Misc.getDistance(fleet.location, player.location) > HAIL_DISTANCE) return
        if (CampaignClock.daysSinceOrInfinity(record.lastPromptAt) < PROMPT_COOLDOWN_DAYS) return
        record.lastPromptAt = CampaignClock.now()
        ui.showInteractionDialog(LootDispatchDialog(record.id), fleet)
    }

    private fun travel(record: DispatchRecord, fleet: CampaignFleetAPI) {
        if (record.mode == DispatchMode.STORE) return storeTrip(record, fleet)
        val faction = Global.getSector().playerFaction
        var market = Markets.byId(record.targetMarketId)?.takeIf { Markets.isTradeable(it, faction) }
        if (market == null) {
            val fallback = DispatchPricing.rankMarkets(fleet, record.manifest.associate { it.key to it.quantity }).firstOrNull()
            market = Markets.byId(fallback?.marketId)
            if (market == null) {
                record.stage = DispatchStage.RETURNING
                return
            }
            record.targetMarketId = market.id
        }
        val entity = market.primaryEntity
        order(fleet, FleetAssignment.GO_TO_LOCATION, entity, Text.format("dispatch.activity.traveling", market.name))
        if (Misc.getDistance(fleet.location, entity.location) > ARRIVAL_DISTANCE || fleet.containingLocation !== entity.containingLocation) return

        val sale = DispatchPricing.sell(fleet, market, record.manifest)
        if (sale.units > 0) {
            record.recordSale(sale.revenue, sale.units, singleGoodsName(sale.goodsNames))
            notify("dispatch.notify.soldTitle") {
                Text.line(this, "dispatch.notify.market", listOf(market.name to (market.textColorForFactionOrPlanet ?: hl())))
                Text.line(this, "dispatch.notify.sold", listOf(record.unitsSold to hl(), goodsLabel(record) to hl()))
                Text.line(this, "dispatch.notify.credited", listOf(Text.credits(record.revenue) to Misc.getPositiveHighlightColor()))
            }
        }
        record.manifest.removeAll { it.quantity <= 0f }
        record.stage = if (record.manifest.isEmpty()) DispatchStage.STANDING_DOWN else DispatchStage.RETURNING
    }

    /** Carries the manifest to the player's storage; brings it back if the storage became unusable. */
    private fun storeTrip(record: DispatchRecord, fleet: CampaignFleetAPI) {
        val market = Markets.byId(record.targetMarketId)?.takeIf { it.primaryEntity != null && Misc.playerHasStorageAccess(it) }
        if (market == null) {
            record.stage = DispatchStage.RETURNING
            return
        }
        val entity = market.primaryEntity
        order(fleet, FleetAssignment.GO_TO_LOCATION, entity, Text.format("dispatch.activity.storing", market.name))
        if (Misc.getDistance(fleet.location, entity.location) > ARRIVAL_DISTANCE || fleet.containingLocation !== entity.containingLocation) return

        val before = record.manifestUnits()
        CargoRules.moveManifest(record.manifest, fleet.cargo, Misc.getStorageCargo(market))
        record.manifest.removeAll { it.quantity <= 0f }
        val stored = before - record.manifestUnits()
        if (stored > 0) {
            notify("dispatch.notify.storedTitle") {
                Text.line(this, "dispatch.notify.stored", listOf(stored to hl(), market.name to (market.textColorForFactionOrPlanet ?: hl())))
            }
        }
        record.stage = if (record.manifest.isEmpty()) DispatchStage.STANDING_DOWN else DispatchStage.RETURNING
    }

    private fun returnCargo(record: DispatchRecord, fleet: CampaignFleetAPI, player: CampaignFleetAPI) {
        order(fleet, FleetAssignment.INTERCEPT, player, Text.format("dispatch.activity.returning", player.name))
        val near = fleet.containingLocation === player.containingLocation &&
            Misc.getDistance(fleet.location, player.location) <= MEET_DISTANCE
        if (!near) return
        val units = record.manifestUnits()
        handBack(record, fleet, player)
        if (units > 0) {
            notify("dispatch.notify.returnedTitle") {
                Text.line(this, "dispatch.notify.returned", listOf(units to hl()))
            }
        }
        record.stage = DispatchStage.STANDING_DOWN
    }

    private fun standDown(record: DispatchRecord, fleet: CampaignFleetAPI, player: CampaignFleetAPI) {
        val sameLocation = fleet.containingLocation === player.containingLocation
        if (!sameLocation || Misc.getDistance(fleet.location, player.location) > DESPAWN_DISTANCE) {
            fleet.despawn(FleetDespawnReason.REACHED_DESTINATION, null)
            finish(record, notifyKey = null)
            return
        }
        val current = fleet.currentAssignment
        if (current?.assignment != FleetAssignment.GO_TO_LOCATION) {
            val away = Misc.getUnitVectorAtDegreeAngle(Misc.getAngleInDegrees(player.location, fleet.location))
            val point: SectorEntityToken = fleet.containingLocation.createToken(
                fleet.location.x + away.x * STAND_DOWN_DISTANCE,
                fleet.location.y + away.y * STAND_DOWN_DISTANCE,
            )
            fleet.clearAssignments()
            fleet.addAssignment(FleetAssignment.GO_TO_LOCATION, point, ORDER_DAYS, Text.get("dispatch.activity.standingDown"))
        }
    }

    // --- dialog actions ------------------------------------------------------------------------

    /** Moves the selected items from the player to the dispatch fleet and records them in the manifest. */
    fun transfer(recordId: String, items: Map<theinvisiblehand.core.dispatch.CargoKey, Float>): Int {
        val record = records[recordId] ?: return 0
        val fleet = Fleets.byId(record.fleetId) ?: return 0
        val player = Global.getSector().playerFleet
        var moved = 0f
        for ((key, quantity) in items) {
            val amount = CargoRules.move(player.cargo, fleet.cargo, key, quantity)
            if (amount <= 0f) continue
            val existing = record.manifest.firstOrNull { it.key == key }
            if (existing != null) existing.quantity += amount
            else record.manifest += ManifestLine(key.kind, key.id, key.data, amount)
            moved += amount
        }
        player.cargo.removeEmptyStacks()
        return moved.toInt()
    }

    /** Sends the fleet off; [tripCost] was already charged and is only reported. */
    fun launch(recordId: String, marketId: String, mode: DispatchMode, tripCost: Float) {
        val record = records[recordId] ?: return
        val market = Markets.byId(marketId) ?: return
        record.targetMarketId = marketId
        record.mode = mode
        record.stage = DispatchStage.TRAVELING
        notify("dispatch.notify.launchedTitle") {
            Text.line(this, "dispatch.notify.destination", listOf(market.name to (market.textColorForFactionOrPlanet ?: hl())))
            Text.line(this, "dispatch.notify.tripCost", listOf(Text.credits(tripCost) to hl()))
        }
    }

    /** The player cancelled from the dialog, before handing over any cargo; the fleet just leaves. */
    fun cancel(recordId: String) {
        records[recordId]?.stage = DispatchStage.STANDING_DOWN
    }

    // --- helpers -------------------------------------------------------------------------------

    private fun handBack(record: DispatchRecord, fleet: CampaignFleetAPI, player: CampaignFleetAPI) {
        CargoRules.moveManifest(record.manifest, fleet.cargo, player.cargo)
        record.manifest.removeAll { it.quantity <= 0f }
    }

    private fun finish(record: DispatchRecord, notifyKey: String?) {
        records.remove(record.id)
        Fleets.byId(record.fleetId)?.let { fleet ->
            if (fleet.isAlive) fleet.despawn(FleetDespawnReason.OTHER, null)
        }
        if (notifyKey != null) notify(notifyKey) {}
    }

    /** Creates an empty-holds freighter group flying for the player. */
    private fun createFleet(player: CampaignFleetAPI): CampaignFleetAPI? {
        val params = FleetParamsV3(
            player.locationInHyperspace, Factions.INDEPENDENT, null, FleetTypes.TRADE_SMALL,
            0f, FREIGHTER_POINTS, TANKER_POINTS, 0f, 0f, 0f, 0f,
        )
        val fleet = FleetFactoryV3.createFleet(params) ?: return null
        if (fleet.fleetData.membersListCopy.isEmpty()) return null
        fleet.setFaction(Factions.PLAYER, true)
        fleet.name = Text.format("dispatch.fleetName", player.name)
        fleet.isNoFactionInName = true
        fleet.setNoAutoDespawn(true)
        // Only the manifest belongs to the player; generated trade goods would otherwise be sold for free.
        fleet.cargo.clear()
        return fleet
    }

    private fun order(fleet: CampaignFleetAPI, type: FleetAssignment, target: SectorEntityToken, text: String) {
        val current = fleet.currentAssignment
        if (current != null && current.assignment == type && current.target === target) {
            current.actionText = text
            return
        }
        fleet.clearAssignments()
        fleet.addAssignment(type, target, ORDER_DAYS, text)
    }

    private fun goodsLabel(record: DispatchRecord): String = record.soldGoodsLabel() ?: Text.get("dispatch.mixedGoods")

    private fun notify(titleKey: String, lines: MessageIntel.() -> Unit) {
        if (!ModSettings.current.notifications.dispatch) return
        val message = MessageIntel(Text.get(titleKey), Misc.getBasePlayerColor())
        message.lines()
        message.icon = ICON
        message.sound = "ui_intel_log_update"
        Text.notify(message, null)
    }

    private fun hl() = Misc.getHighlightColor()

    @Suppress("SENSELESS_COMPARISON")
    private fun readResolve(): Any {
        if (records == null) records = LinkedHashMap()
        return this
    }

    companion object {
        private const val serialVersionUID = 1L
        private const val PERSIST_KEY = "tih_loot_dispatch_manager"
        const val ICON = "graphics/icons/loot-dispatch.png"
        const val MEM_DISPATCH_ID = "\$tih_loot_dispatch_id"

        private const val SPAWN_DELAY_DAYS = 0.1f
        private const val TICK_MIN_DAYS = 0.05f
        private const val TICK_MAX_DAYS = 0.1f
        private const val SPAWN_OFFSET = 150f
        private const val MEET_DISTANCE = 350f
        private const val HAIL_DISTANCE = 1000f
        private const val FOLLOW_DISTANCE = 1200f
        private const val ARRIVAL_DISTANCE = 300f
        private const val DESPAWN_DISTANCE = 1800f
        private const val STAND_DOWN_DISTANCE = 3500f
        private const val PROMPT_COOLDOWN_DAYS = 1.5f
        private const val ORDER_DAYS = 999f
        private const val FREIGHTER_POINTS = 40f
        private const val TANKER_POINTS = 10f
        private val log = Global.getLogger(LootDispatchManager::class.java)

        /** The sector's manager, created on first use. */
        fun get(): LootDispatchManager {
            val data = Global.getSector().persistentData
            return data[PERSIST_KEY] as? LootDispatchManager ?: LootDispatchManager().also { data[PERSIST_KEY] = it }
        }

        /** Makes sure the manager runs; call once per game load. */
        fun install() {
            val sector = Global.getSector()
            if (!sector.hasScript(LootDispatchManager::class.java)) sector.addScript(get())
        }
    }
}
