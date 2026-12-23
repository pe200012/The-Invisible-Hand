package theinvisiblehand.abilities

import com.fs.starfarer.api.EveryFrameScript
import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.BattleAPI
import com.fs.starfarer.api.campaign.CampaignFleetAPI
import com.fs.starfarer.api.campaign.InteractionDialogPlugin
import com.fs.starfarer.api.campaign.SectorEntityToken
import com.fs.starfarer.api.campaign.econ.MarketAPI
import com.fs.starfarer.api.impl.campaign.abilities.BaseDurationAbility
import com.fs.starfarer.api.loading.CampaignPingSpec
import com.fs.starfarer.api.ui.TooltipMakerAPI
import com.fs.starfarer.api.util.Misc
import theinvisiblehand.config.ModSettings
import theinvisiblehand.dispatch.CacheRules
import theinvisiblehand.dispatch.CargoSites
import theinvisiblehand.dispatch.LootDispatchDialog
import theinvisiblehand.dispatch.LootDispatchManager
import theinvisiblehand.text.Text

/**
 * Charges like Interdiction Pulse, slowing the fleet, then sends a pulse out and opens the loot dispatch
 * dialog once the pulse has spread (abilities.csv: activationDays, durationDays). It only starts, and only
 * keeps charging, where [CacheRules] allow a cache. Abilities are saved with the player fleet: never rename
 * or move this class, and keep new fields transient.
 */
class LootDispatchAbilityPlugin : BaseDurationAbility() {

    /** Set when the pulse goes out; only a charge that got that far opens the dialog. */
    @Transient
    private var pulsed = false

    /** The rings closing in while charging, removed when the charge ends early. */
    @Transient
    private var chargeRings: EveryFrameScript? = null

    /** Whether [CacheRules.problems] found nothing at [checkedAt], in real milliseconds. */
    @Transient
    private var siteOk = false

    @Transient
    private var checkedAt = 0L

    /** Greyed out, like any other ability, wherever no cache can be built; the tooltip says why. */
    override fun isUsable(): Boolean {
        val fleet = entity as? CampaignFleetAPI ?: return false
        if (!fleet.isPlayerFleet) return false
        return super.isUsable() && LootDispatchManager.get().activeCount() < ModSettings.current.dispatch.maxActive && siteOk(fleet)
    }

    /** The ability bar asks every frame; the checks scan the system's planets, asteroids and fleets. */
    private fun siteOk(fleet: CampaignFleetAPI): Boolean {
        val now = System.currentTimeMillis()
        if (now - checkedAt >= RECHECK_MILLIS) {
            siteOk = CacheRules.problems(fleet).isEmpty()
            checkedAt = now
        }
        return siteOk
    }

    /** The cooldown runs from the last booked dispatch, not from opening the dialog. */
    override fun getCooldownFraction(): Float {
        val days = ModSettings.current.dispatch.cooldownDays
        if (days <= 0f) return 1f
        return (LootDispatchManager.get().daysSinceLastBooking() / days).coerceIn(0f, 1f)
    }

    override fun activateImpl() {
        val fleet = entity as? CampaignFleetAPI ?: return
        pulsed = false
        chargeRings = Global.getSector().addPing(fleet, CHARGE)
    }

    override fun applyEffect(amount: Float, level: Float) {
        val fleet = entity as? CampaignFleetAPI ?: return
        if (level > 0f && level < 1f && amount > 0f) {
            fleet.goSlowOneFrame()
            chargeBlocked(fleet)?.let { reason ->
                fleet.addFloatingText(reason, Misc.getNegativeHighlightColor(), 1f)
                interrupt()
            }
            return
        }
        if (level < 1f || pulsed || !turnedOn) return
        pulsed = true
        removeChargeRings()
        Global.getSector().addPing(fleet, PULSE)
        Global.getSoundPlayer().playUISound(PULSE_SOUND, 1f, 1f)
    }

    override fun deactivateImpl() {
        removeChargeRings()
        if (!pulsed) return
        pulsed = false
        val fleet = entity as? CampaignFleetAPI ?: return
        // The fleet may have jumped while charging.
        if (fleet.isInHyperspace || fleet.isInHyperspaceTransition) {
            fleet.addFloatingText(Text.get("dispatch.ability.hyperspace"), Misc.getNegativeHighlightColor(), 1f)
            return
        }
        Global.getSector().addTransientScript(OpenDialog(LootDispatchDialog(), fleet))
    }

    override fun cleanupImpl() {
        removeChargeRings()
        pulsed = false
    }

    override fun fleetJoinedBattle(battle: BattleAPI?) = interrupt()

    override fun fleetOpenedMarket(market: MarketAPI?) = interrupt()

    /** Why the charge cannot go on: the fleet left the site, or someone sees it. */
    private fun chargeBlocked(fleet: CampaignFleetAPI): String? =
        (CacheRules.site(fleet) as? CacheRules.Site.Unavailable)?.reason ?: CacheRules.watched(fleet)

    /** Ends a charge without opening the dialog. */
    private fun interrupt() {
        pulsed = false
        if (turnedOn) deactivate()
    }

    private fun removeChargeRings() {
        chargeRings?.let { Global.getSector().removeScript(it) }
        chargeRings = null
    }

    /** Every rule of the ability, then what stops it here and now. */
    override fun createTooltip(tooltip: TooltipMakerAPI, expanded: Boolean) {
        super.createTooltip(tooltip, expanded)
        val settings = ModSettings.current.dispatch
        val bad = Misc.getNegativeHighlightColor()
        tooltip.addTitle(spec.name)
        tooltip.addPara(Text.get("dispatch.ability.description"), 10f)
        Text.para(tooltip, 10f, "dispatch.ability.charge", Text.days(spec.activationDays))
        Text.para(
            tooltip, 3f, "dispatch.ability.cost",
            settings.cacheMachinery, settings.cacheSupplies, settings.cacheMetalsPer1000, settings.cacheSuppliesPer1000,
        )
        if (settings.requireCacheSite) tooltip.addPara(Text.get("dispatch.ability.siteRule"), 3f)
        if (settings.requireUnseen) tooltip.addPara(Text.get("dispatch.ability.unseenRule"), 3f)
        if (settings.cacheLifetimeDays > 0f) Text.para(tooltip, 3f, "dispatch.ability.lifetime", Math.round(settings.cacheLifetimeDays))
        Text.para(tooltip, 10f, "dispatch.ability.active", LootDispatchManager.get().activeCount(), settings.maxActive)
        if (getCooldownFraction() < 1f) {
            val left = settings.cooldownDays - LootDispatchManager.get().daysSinceLastBooking()
            Text.para(tooltip, 3f, "dispatch.ability.cooldown", Text.days(left.coerceAtLeast(0f)))
        }
        val fleet = entity as? CampaignFleetAPI ?: return
        val site = CacheRules.site(fleet)
        if (site is CacheRules.Site.At && site.anchor != null) {
            Text.para(tooltip, 10f, "dispatch.ability.siteHere", CargoSites.where(site.anchor), highlight = Misc.getPositiveHighlightColor())
        }
        CacheRules.problems(fleet).forEachIndexed { i, problem -> tooltip.addPara(problem, bad, if (i == 0) 10f else 3f) }
    }

    /** Opens [plugin] on the next frame, out of the ability's update, unless another dialog took the screen first. */
    private class OpenDialog(private val plugin: InteractionDialogPlugin, private val target: SectorEntityToken) : EveryFrameScript {
        private var done = false

        override fun advance(amount: Float) {
            if (done) return
            done = true
            val ui = Global.getSector().campaignUI
            if (ui.currentInteractionDialog != null || ui.isShowingDialog) return
            ui.showInteractionDialog(plugin, target)
        }

        override fun isDone(): Boolean = done

        override fun runWhilePaused(): Boolean = true
    }

    companion object {
        const val ABILITY_ID = "tih_loot_dispatch"

        private const val RECHECK_MILLIS = 250L

        private const val PULSE_SOUND = "ui_channel_comm_secure"

        /** Interdiction Pulse's charge rings, shorter to fit the shorter charge. */
        private val CHARGE = CampaignPingSpec().apply {
            isUseFactionColor = true
            width = 7f
            range = 120f
            duration = 1f
            isInvert = true
            num = 4
            delay = 0.33f
        }

        /** Two rings spreading out, like a comms ping with a longer reach. */
        private val PULSE = CampaignPingSpec().apply {
            isUseFactionColor = true
            width = 9f
            range = 500f
            duration = 0.9f
            num = 2
            delay = 0.2f
            sounds = mutableListOf("default_campaign_ping", "")
        }
    }
}
