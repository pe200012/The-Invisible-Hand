package theinvisiblehand.game

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.CampaignFleetAPI
import com.fs.starfarer.api.campaign.CargoAPI
import com.fs.starfarer.api.campaign.FactionAPI
import com.fs.starfarer.api.campaign.FleetAssignment
import com.fs.starfarer.api.campaign.SectorEntityToken
import com.fs.starfarer.api.campaign.econ.MarketAPI
import com.fs.starfarer.api.impl.campaign.ids.Conditions
import com.fs.starfarer.api.impl.campaign.ids.MemFlags
import com.fs.starfarer.api.impl.campaign.ids.Submarkets
import com.fs.starfarer.api.impl.campaign.intel.BaseIntelPlugin
import com.fs.starfarer.api.util.Misc
import theinvisiblehand.autotrade.AutoTradeManager
import theinvisiblehand.core.time.GameClock
import kotlin.math.abs
import kotlin.math.roundToLong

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

/**
 * The player fleet's credits, backed by a signed whole-credit [roundingRemainder] stored on
 * [AutoTradeManager] so Starsector's `float` wallet never under-charges, swallows small refunds,
 * or rejects affordable payments at balances near/above 2^24 or 100,000,000.
 */
object PlayerTreasury {
    private fun wallet() = Global.getSector().playerFleet.cargo.credits

    private fun readRemainder(): Long = runCatching { AutoTradeManager.get().walletRoundingRemainder }.getOrDefault(0L)

    private fun writeRemainder(value: Long) {
        runCatching { AutoTradeManager.get().walletRoundingRemainder = value }
    }

    /** Exact logical player balance in whole credits (`round(rawWallet) + roundingRemainder`). */
    fun creditsLong(): Long {
        val raw = wallet().get()
        if (!raw.isFinite()) return 0L
        return raw.toDouble().roundToLong() + readRemainder()
    }

    fun credits(): Float = creditsLong().toFloat()

    /**
     * Optional withdrawal (forbids overdraft below 0 logical credits). Carries sub-ULP float rounding
     * deltas into the persistent whole-credit remainder instead of silently under-charging or rejecting.
     */
    fun withdraw(amount: Float): Boolean {
        if (!amount.isFinite() || amount < 0f) return false
        if (amount == 0f) return true
        return withdrawCredits(amount.toDouble().roundToLong())
    }

    fun withdrawCredits(amount: Long): Boolean {
        if (amount < 0L) return false
        if (amount == 0L) return true
        val wallet = wallet()
        var rem = readRemainder()
        val ok = applyWithRemainder(
            signedDelta = -amount,
            allowOverdraft = false,
            read = { wallet.get() },
            subtract = { wallet.subtract(it) },
            add = { wallet.add(it) },
            getRemainder = { rem },
            setRemainder = { rem = it },
        )
        if (ok) writeRemainder(rem)
        return ok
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
        if (paid <= 0f || abs(paid - amount) > tol) {
            if (paid > 0f) add(paid)
            return false
        }
        return true
    }

    /**
     * Applies an exact whole-credit [signedDelta] against a `float` wallet while carrying float32
     * quantization error inside `[getRemainder]/[setRemainder]`. Distinguishes real IEEE-754 rounding
     * (`<= max(1f, 1.5 * ulp(before))`) from ignored/broken wallet mutations.
     */
    internal fun applyWithRemainder(
        signedDelta: Long,
        allowOverdraft: Boolean,
        read: () -> Float,
        subtract: (Float) -> Unit,
        add: (Float) -> Unit,
        getRemainder: () -> Long,
        setRemainder: (Long) -> Unit,
    ): Boolean {
        if (signedDelta == 0L) return true
        val before = read()
        if (!before.isFinite()) return false
        val oldRem = getRemainder()
        val logicalBefore = before.toDouble().roundToLong() + oldRem
        if (!allowOverdraft && signedDelta < 0L && logicalBefore + signedDelta < 0L) {
            return false
        }
        val targetNet = signedDelta + oldRem
        val appliedFloat = targetNet.toFloat()
        if (!appliedFloat.isFinite()) return false
        when {
            targetNet > 0L -> add(appliedFloat)
            targetNet < 0L -> subtract(-appliedFloat)
        }
        val after = read()
        if (!after.isFinite()) return false
        val actualRawDelta = (after.toDouble() - before.toDouble()).roundToLong()
        val expectedRawDelta = appliedFloat.toDouble().roundToLong()
        val ulp = maxOf(Math.ulp(before), Math.ulp(after))
        val tol = maxOf(1.0, ulp.toDouble() * 1.5)
        if (abs((actualRawDelta - expectedRawDelta).toDouble()) > tol) {
            // Undo unexpected non-rounding delta (e.g., stub rejected mutation).
            if (actualRawDelta > 0L) subtract(actualRawDelta.toFloat())
            else if (actualRawDelta < 0L) add((-actualRawDelta).toFloat())
            return false
        }
        setRemainder(targetNet - actualRawDelta)
        return true
    }

    fun deposit(amount: Float) {
        if (!amount.isFinite() || amount <= 0f) return
        depositCredits(amount.toDouble().roundToLong())
    }

    fun depositCredits(amount: Long) {
        if (amount <= 0L) return
        val wallet = wallet()
        var rem = readRemainder()
        val ok = applyWithRemainder(
            signedDelta = amount,
            allowOverdraft = true,
            read = { wallet.get() },
            subtract = { wallet.subtract(it) },
            add = { wallet.add(it) },
            getRemainder = { rem },
            setRemainder = { rem = it },
        )
        if (ok) writeRemainder(rem)
    }

    /** Takes [amount] even when the player has less; the rest becomes debt, as with the monthly upkeep. */
    fun charge(amount: Float) {
        if (!amount.isFinite() || amount <= 0f) return
        chargeCredits(amount.toDouble().roundToLong())
    }

    fun chargeCredits(amount: Long) {
        if (amount <= 0L) return
        val wallet = wallet()
        var rem = readRemainder()
        val ok = applyWithRemainder(
            signedDelta = -amount,
            allowOverdraft = true,
            read = { wallet.get() },
            subtract = { wallet.subtract(it) },
            add = { wallet.add(it) },
            getRemainder = { rem },
            setRemainder = { rem = it },
        )
        if (ok) writeRemainder(rem)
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

    private const val ORDER_DAYS = 999f

    /**
     * Sends [fleet] to [target], or only updates the text when it is already heading to the same target
     * (by entity identity OR same containing location within [SAME_TARGET_EPSILON] units so rebuilt
     * hyperspace rendezvous tokens never thrash assignments — M15). Never overrides fleeing or engaged fleets.
     */
    fun goTo(fleet: CampaignFleetAPI, target: SectorEntityToken, text: String) {
        if (!FleetDutyPolicy.canModifyAssignments(fleet)) return
        val current = fleet.currentAssignment
        val existingTarget = current?.target
        val samePlace = current != null &&
            current.assignment == FleetAssignment.GO_TO_LOCATION &&
            existingTarget != null &&
            isSameGoToTarget(
                sameReference = existingTarget === target,
                sameLocation = existingTarget.containingLocation != null &&
                    existingTarget.containingLocation === target.containingLocation,
                distance = if (existingTarget.location != null && target.location != null) {
                    Misc.getDistance(existingTarget.location, target.location)
                } else {
                    Float.POSITIVE_INFINITY
                },
            )
        if (samePlace) {
            current.actionText = text
        } else {
            fleet.clearAssignments()
            fleet.addAssignment(FleetAssignment.GO_TO_LOCATION, target, ORDER_DAYS, text)
        }
    }

    internal const val SAME_TARGET_EPSILON = 25f

    internal fun isSameGoToTarget(
        sameReference: Boolean,
        sameLocation: Boolean,
        distance: Float,
        epsilon: Float = SAME_TARGET_EPSILON,
    ): Boolean = sameReference || (sameLocation && distance.isFinite() && distance <= epsilon)

    /** Measured from the target's edge: a fleet sent to a gas giant stops farther from its centre than [distance]. */
    fun arrived(fleet: CampaignFleetAPI, target: SectorEntityToken, distance: Float): Boolean =
        fleet.containingLocation === target.containingLocation &&
            Misc.getDistance(fleet.location, target.location) <= target.radius + distance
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
            !market.hasCondition(Conditions.BLOCKADED) &&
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
