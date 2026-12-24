package theinvisiblehand.migration

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.CampaignFleetAPI
import theinvisiblehand.TIHTradeCoordinator
import theinvisiblehand.TradeFleetScript
import theinvisiblehand.autotrade.AutoTradeManager
import theinvisiblehand.core.autotrade.AgentPhase
import theinvisiblehand.core.autotrade.AutoTradeAgent
import theinvisiblehand.core.autotrade.PlannedLeg
import theinvisiblehand.core.autotrade.PlannedLot
import theinvisiblehand.core.autotrade.TradeHistoryEntry
import theinvisiblehand.game.CampaignClock
import theinvisiblehand.game.FleetDutyPolicy
import theinvisiblehand.game.NexBridge
import theinvisiblehand.AutoTradeIntel as LegacyIntel

/**
 * Converts v0.1.0 - v1.0.2 state into v2 agents. Runs on every load and does nothing once a save has
 * been migrated, because it only acts on v1 objects and v1 memory keys, which it removes.
 */
object SaveMigrationV1 {
    private val log = Global.getLogger(SaveMigrationV1::class.java)

    private const val COORDINATOR_KEY = "tih_trade_coordinator"

    private object Keys {
        const val STATE = "\$tih_trade_state"
        const val COMMODITY = "\$tih_trade_commodity"
        const val QUANTITY = "\$tih_trade_quantity"
        const val SOURCE = "\$tih_trade_source"
        const val DEST = "\$tih_trade_dest"
        const val EXPECTED_BUY_COST = "\$tih_trade_expected_buy_cost"
        const val BUY_COST = "\$tih_trade_buy_cost"
        const val TOTAL_PROFIT = "\$tih_trade_total_profit"
        const val TRADES_COMPLETED = "\$tih_trades_completed"
        const val INTEL = "\$tih_intel"

        /** Every v1 fleet memory key starts with one of these. `$tih_trading` is kept: v2 uses it too. */
        val PREFIXES = listOf(
            "\$tih_trade_", "\$tih_min_profit_per_day", "\$tih_commodity_blacklist", "\$tih_market_blacklist",
            "\$tih_offloaded", "\$tih_intel", "\$tih_trades_completed", "\$tih_best_route_",
            "\$tih_no_route_notified", "\$tih_no_budget_notified", "\$tih_delay_callback",
        )
    }

    fun run() {
        val sector = Global.getSector()
        if (sector.persistentData.remove(COORDINATOR_KEY) is TIHTradeCoordinator) log.info("Removed v1 trade coordinator")

        var migrated = 0
        for (location in sector.allLocations) {
            for (fleet in location.fleets.toList()) {
                if (migrateFleet(fleet)) migrated++
            }
        }
        val intelManager = sector.intelManager
        for (intel in intelManager.getIntel(LegacyIntel::class.java).toList()) intelManager.removeIntel(intel)
        if (migrated > 0) log.info("Migrated $migrated auto-trading fleets from v1")
    }

    /** Returns true when the fleet was auto-trading under v1 and now has a v2 agent. */
    private fun migrateFleet(fleet: CampaignFleetAPI): Boolean {
        val legacyScripts = fleet.scripts.filterIsInstance<TradeFleetScript>()
        legacyScripts.forEach { fleet.removeScript(it) }

        val mem = fleet.memoryWithoutUpdate
        val hasV1State = legacyScripts.isNotEmpty() || mem.keys.any { key -> Keys.PREFIXES.any { key.startsWith(it) } }
        if (!hasV1State) return false

        val manager = AutoTradeManager.get()
        var adopted = false
        if (mem.getBoolean(AutoTradeManager.MEM_TRADING) && !manager.isTrading(fleet.id)) {
            if (NexBridge.holdsAutoTradeTask(fleet)) {
                manager.adopt(fleet, agentFromMemory(fleet), intel = null)
                adopted = true
            } else {
                mem.unset(AutoTradeManager.MEM_TRADING)
                FleetDutyPolicy.release(fleet, hasOurTaskOrLegacyOwnership = true, clearLegacyBareBusy = true)
            }
        }
        for (key in mem.keys.toList()) {
            if (Keys.PREFIXES.any { key.startsWith(it) }) mem.unset(key)
        }
        return adopted
    }

    private fun agentFromMemory(fleet: CampaignFleetAPI): AutoTradeAgent {
        val mem = fleet.memoryWithoutUpdate
        val leg = legFromMemory(fleet)
        val buyCost = mem.getFloat(Keys.BUY_COST)
        val holdsCargo = leg != null && buyCost > 0f && fleet.cargo.getCommodityQuantity(leg.lots.single().commodityId) > 0f
        val phase = when (mem.getString(Keys.STATE)) {
            "TRAVELING_TO_BUY", "BUYING" -> if (leg != null) AgentPhase.TO_SOURCE else AgentPhase.EVALUATING
            "TRAVELING_TO_SELL", "SELLING" -> if (holdsCargo) AgentPhase.TO_DEST else AgentPhase.EVALUATING
            "EVALUATING" -> AgentPhase.EVALUATING
            else -> AgentPhase.OFFLOADING
        }
        val history = (mem.get(Keys.INTEL) as? LegacyIntel)?.tradeHistory.orEmpty().map {
            TradeHistoryEntry(
                timestamp = it.timestamp,
                commodityId = it.commodityId ?: "",
                sourceName = it.sourceMarketName ?: "",
                destName = it.destMarketName ?: "",
                quantity = it.quantity,
                revenue = 0f,
                profit = it.profit,
            )
        }
        return AutoTradeAgent(fleet.id, phase, CampaignClock.now()).apply {
            restoreFromLegacy(
                legacyLeg = leg.takeIf { phase == AgentPhase.TO_SOURCE || phase == AgentPhase.TO_DEST },
                legacyCargoCost = if (phase == AgentPhase.TO_DEST) buyCost else 0f,
                legacyProfit = mem.getFloat(Keys.TOTAL_PROFIT).toDouble(),
                legacyTrades = mem.getInt(Keys.TRADES_COMPLETED),
                legacyHistory = history,
            )
        }
    }

    private fun legFromMemory(fleet: CampaignFleetAPI): PlannedLeg? {
        val mem = fleet.memoryWithoutUpdate
        val commodity = mem.getString(Keys.COMMODITY) ?: return null
        val source = mem.getString(Keys.SOURCE) ?: return null
        val dest = mem.getString(Keys.DEST) ?: return null
        val quantity = mem.getFloat(Keys.QUANTITY).toInt()
        if (quantity <= 0) return null
        val economy = Global.getSector().economy
        if (economy.getMarket(source) == null || economy.getMarket(dest) == null) return null
        return PlannedLeg(source, dest, listOf(PlannedLot(commodity, quantity, mem.getFloat(Keys.EXPECTED_BUY_COST))), 0f, 0f, 0f)
    }
}
