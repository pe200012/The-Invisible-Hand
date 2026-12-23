package theinvisiblehand.game

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.CampaignFleetAPI
import com.fs.starfarer.api.campaign.CargoAPI
import com.fs.starfarer.api.campaign.FactionAPI
import com.fs.starfarer.api.campaign.FleetAssignment
import com.fs.starfarer.api.campaign.SectorEntityToken
import com.fs.starfarer.api.campaign.econ.MarketAPI
import com.fs.starfarer.api.impl.campaign.ids.MemFlags
import com.fs.starfarer.api.impl.campaign.ids.Submarkets
import com.fs.starfarer.api.impl.campaign.intel.BaseIntelPlugin
import com.fs.starfarer.api.util.Misc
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
object PlayerTreasury {
    private fun wallet() = Global.getSector().playerFleet.cargo.credits

    fun credits(): Float = wallet().get()

    /**
     * Returns false, and leaves the balance unchanged, when [amount] is non-finite, negative, exceeds
     * available credits, or fails to produce an actual wallet deduction (e.g. Float precision loss).
     */
    fun withdraw(amount: Float): Boolean {
        val wallet = wallet()
        return withdrawFrom(amount, read = { wallet.get() }, subtract = { wallet.subtract(it) }, add = { wallet.add(it) })
    }

    internal fun withdrawFrom(
        amount: Float,
        read: () -> Float,
        subtract: (Float) -> Unit,
        add: (Float) -> Unit,
    ): Boolean {
        if (!amount.isFinite() || amount < 0f) return false
        if (amount == 0f) return true
        val before = read()
        if (!before.isFinite() || amount > before) return false
        subtract(amount)
        val after = read()
        if (!after.isFinite()) {
            return false
        }
        val paid = before - after
        val tol = maxOf(0.5f, amount * 1e-4f)
        if (paid <= 0f || kotlin.math.abs(paid - amount) > tol) {
            if (paid > 0f) add(paid)
            return false
        }
        return true
    }

    fun deposit(amount: Float) {
        if (!amount.isFinite() || amount <= 0f) return
        wallet().add(amount)
    }

    /** Takes [amount] even when the player has less; the rest becomes debt, as with the monthly upkeep. */
    fun charge(amount: Float) {
        if (!amount.isFinite() || amount <= 0f) return
        wallet().subtract(amount)
    }
}

object Fleets {
    /**
     * [fleet]'s hold, sized to its ships. Saving drops the empty hold of every fleet but the player's own; the
     * game then rebuilds it with room for 1000 units until the fleet next syncs, and the fleet's AI dumps
     * whatever is loaded beyond that.
     */
    fun cargo(fleet: CampaignFleetAPI): CargoAPI {
        fleet.fleetData.updateCargoCapacities()
        return fleet.cargo
    }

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
    private const val ORDER_DAYS = 999f

    /** Sends [fleet] to [target], or only updates the text when it is already on its way there. */
    fun goTo(fleet: CampaignFleetAPI, target: SectorEntityToken, text: String) {
        val current = fleet.currentAssignment
        if (current != null && current.assignment == FleetAssignment.GO_TO_LOCATION && current.target === target) {
            current.actionText = text
        } else {
            fleet.clearAssignments()
            fleet.addAssignment(FleetAssignment.GO_TO_LOCATION, target, ORDER_DAYS, text)
        }
    }

    /** Measured from the target's edge: a fleet sent to a gas giant stops farther from its centre than [distance]. */
    fun arrived(fleet: CampaignFleetAPI, target: SectorEntityToken, distance: Float): Boolean =
        fleet.containingLocation === target.containingLocation &&
            Misc.getDistance(fleet.location, target.location) <= target.radius + distance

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

    private fun rate(market: MarketAPI, withTariff: Boolean, blackMarket: Boolean): Float = when {
        !withTariff -> 0f
        blackMarket -> BlackMarketTariff.withTransponder(market)
        else -> tariff(market)
    }

    /** Both venues share the supply price. [withTariff] covers the open market tariff or the black market bribe. */
    fun buyPrice(market: MarketAPI, commodityId: String, quantity: Float, withTariff: Boolean, blackMarket: Boolean = false): Float =
        Economy.price(market, commodityId, quantity, selling = false) * (1f + rate(market, withTariff, blackMarket))

    /** Proceeds after the venue's cut and game sell-price multipliers. Loot dispatch always uses the open market. */
    fun sellPrice(market: MarketAPI, commodityId: String, quantity: Float, withTariff: Boolean, blackMarket: Boolean = false): Float {
        val spec = market.getCommodityData(commodityId)?.commodity
        val mult = GameMode.commoditySellPriceMult(spec) * if (spec?.isPersonnel == true) GameMode.personnelSellPriceMult() else 1f
        return Economy.price(market, commodityId, quantity, selling = true) * mult * (1f - rate(market, withTariff, blackMarket))
    }
}
