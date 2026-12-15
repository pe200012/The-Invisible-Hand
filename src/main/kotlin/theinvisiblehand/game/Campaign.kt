package theinvisiblehand.game

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.CampaignFleetAPI
import com.fs.starfarer.api.campaign.FactionAPI
import com.fs.starfarer.api.campaign.econ.MarketAPI
import com.fs.starfarer.api.impl.campaign.ids.MemFlags
import com.fs.starfarer.api.impl.campaign.ids.Submarkets
import com.fs.starfarer.api.impl.campaign.intel.BaseIntelPlugin
import com.fs.starfarer.api.util.Misc
import theinvisiblehand.core.autotrade.Treasury
import theinvisiblehand.core.time.GameClock

/** The campaign clock. */
object CampaignClock : GameClock {
    override fun now(): Long = Global.getSector().clock.timestamp

    override fun daysSince(timestamp: Long): Float = Global.getSector().clock.getElapsedDaysSince(timestamp)
}

/**
 * Ending intel entries. [BaseIntelPlugin] counts its ending delay down only while the entry runs as a sector
 * script; the sector drops the script, and the intel manager the entry, once it has ended.
 */
object IntelEnding {
    /** Shows [intel] as ended for the usual three days, then removes it. */
    fun afterDelay(intel: BaseIntelPlugin) {
        intel.endAfterDelay()
        countDown(intel)
    }

    /** Restarts the countdown of [type] entries saved while ending without one, as builds before v2.1.0 left them. */
    fun resume(type: Class<out BaseIntelPlugin>) {
        for (intel in Global.getSector().intelManager.getIntel(type)) {
            if (intel is BaseIntelPlugin && intel.isEnding && !intel.isEnded) countDown(intel)
        }
    }

    private fun countDown(intel: BaseIntelPlugin) {
        val sector = Global.getSector()
        if (intel !in sector.scripts) sector.addScript(intel)
    }
}

/** The player fleet's credits. */
object PlayerTreasury : Treasury {
    private fun wallet() = Global.getSector().playerFleet.cargo.credits

    override fun credits(): Float = wallet().get()

    override fun withdraw(amount: Float): Boolean {
        val wallet = wallet()
        if (amount > wallet.get()) return false
        wallet.subtract(amount)
        return true
    }

    override fun deposit(amount: Float) {
        wallet().add(amount)
    }
}

object Fleets {
    /** Finds a fleet in any location; null once it despawned or died. */
    fun byId(id: String?): CampaignFleetAPI? {
        if (id.isNullOrEmpty()) return null
        val sector = Global.getSector()
        (sector.getEntityById(id) as? CampaignFleetAPI)?.let { return it.takeIf { f -> f.isAlive } }
        for (location in sector.allLocations) {
            for (fleet in location.fleets) {
                if (fleet.id == id) return fleet.takeIf { it.isAlive }
            }
        }
        return null
    }

    private const val SAFETY_REASON = "tih_auto_trade_safety"

    /**
     * Keeps trade and dispatch fleets out of fights: they neither pursue nor get pursued.
     * The same flags v1 set, under the same reason, so v1 fleets are cleaned up by [clearSafetyFlags].
     */
    fun applySafetyFlags(fleet: CampaignFleetAPI) {
        val mem = fleet.memoryWithoutUpdate
        Misc.setFlagWithReason(mem, MemFlags.MEMORY_KEY_MAKE_NON_HOSTILE, SAFETY_REASON, true, -1f)
        Misc.setFlagWithReason(mem, MemFlags.FLEET_IGNORES_OTHER_FLEETS, SAFETY_REASON, true, -1f)
        Misc.setFlagWithReason(mem, MemFlags.FLEET_IGNORED_BY_OTHER_FLEETS, SAFETY_REASON, true, -1f)
        mem.set(MemFlags.FLEET_BUSY, true)
    }

    fun clearSafetyFlags(fleet: CampaignFleetAPI) {
        val mem = fleet.memoryWithoutUpdate
        Misc.setFlagWithReason(mem, MemFlags.MEMORY_KEY_MAKE_NON_HOSTILE, SAFETY_REASON, false, 0f)
        Misc.setFlagWithReason(mem, MemFlags.FLEET_IGNORES_OTHER_FLEETS, SAFETY_REASON, false, 0f)
        Misc.setFlagWithReason(mem, MemFlags.FLEET_IGNORED_BY_OTHER_FLEETS, SAFETY_REASON, false, 0f)
        mem.unset(MemFlags.FLEET_BUSY)
    }
}

object Markets {
    /** Markets [faction] can trade at: visible, with an open market and a location, not hostile. */
    fun tradeable(faction: FactionAPI): List<MarketAPI> =
        Global.getSector().economy.marketsCopy.filter { isTradeable(it, faction) }

    fun isTradeable(market: MarketAPI?, faction: FactionAPI): Boolean =
        market != null &&
            !market.isHidden &&
            market.primaryEntity != null &&
            market.hasSubmarket(Submarkets.SUBMARKET_OPEN) &&
            !faction.isHostileTo(market.faction)

    fun byId(id: String?): MarketAPI? = id?.let { Global.getSector().economy.getMarket(it) }

    fun nearest(fleet: CampaignFleetAPI, candidates: List<MarketAPI> = tradeable(fleet.faction)): MarketAPI? =
        candidates.minByOrNull { Misc.getDistanceLY(fleet, it.primaryEntity) }

    /**
     * The tariff at [market]'s open market. The game's price functions leave it out; its trade screen
     * adds it to purchases and takes it from sales.
     */
    fun tariff(market: MarketAPI): Float =
        (market.getSubmarket(Submarkets.SUBMARKET_OPEN)?.tariff ?: market.tariff.modifiedValue).coerceIn(0f, 1f)

    /** The cost of buying [quantity] of [commodityId] at [market]'s open market, tariff included when [withTariff]. */
    fun buyPrice(market: MarketAPI, commodityId: String, quantity: Float, withTariff: Boolean): Float =
        market.getSupplyPrice(commodityId, quantity.toDouble(), true) * (1f + if (withTariff) tariff(market) else 0f)

    /** The proceeds of selling [quantity] of [commodityId] at [market]'s open market, after tariff when [withTariff]. */
    fun sellPrice(market: MarketAPI, commodityId: String, quantity: Float, withTariff: Boolean): Float =
        market.getDemandPrice(commodityId, quantity.toDouble(), true) * (1f - if (withTariff) tariff(market) else 0f)
}
