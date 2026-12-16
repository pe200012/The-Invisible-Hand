package theinvisiblehand.autotrade

import com.fs.starfarer.api.campaign.SectorEntityToken
import theinvisiblehand.core.autotrade.Activity
import theinvisiblehand.core.autotrade.AgentPhase
import theinvisiblehand.core.autotrade.AutoTradeAgent
import theinvisiblehand.core.autotrade.IdleReason
import theinvisiblehand.game.CampaignClock
import theinvisiblehand.game.Markets
import theinvisiblehand.game.StarsectorTradeMarkets
import theinvisiblehand.text.Text

/** Localized descriptions of what a trade fleet is doing. */
object ActivityText {
    /** Shown on the fleet's map tooltip. */
    fun of(activity: Activity): String = when (activity) {
        is Activity.Staging -> Text.format("activity.staging", market(activity.marketId))
        is Activity.Offloading -> Text.format("activity.offloading", market(activity.marketId))
        Activity.WaitingToPlan -> Text.get("activity.waiting")
        is Activity.Idle -> Text.get("activity.idle.${activity.reason.name}")
        is Activity.Relocating -> Text.format("activity.relocating", market(activity.marketId))
        is Activity.Buying -> goods("activity.buying", "activity.buyingMixed", activity.commodityIds, activity.sourceId)
        is Activity.Selling -> goods("activity.selling", "activity.sellingMixed", activity.commodityIds, activity.destId)
    }

    /** Names a single commodity; for several, names the first and counts the others. */
    private fun goods(singleKey: String, mixedKey: String, commodityIds: List<String>, marketId: String): String {
        val first = Text.commodityName(commodityIds.first())
        return if (commodityIds.size == 1) Text.format(singleKey, first, market(marketId))
        else Text.format(mixedKey, first, market(marketId), commodityIds.size - 1)
    }

    /** The agent's current activity, for the intel panel. */
    fun forAgent(agent: AutoTradeAgent): String {
        val target = agent.targetMarketId
        val leg = agent.leg
        val activity = when (agent.phase) {
            AgentPhase.STAGING -> target?.let { Activity.Staging(it) }
            AgentPhase.OFFLOADING -> target?.let { Activity.Offloading(it) }
            AgentPhase.EVALUATING -> Activity.WaitingToPlan
            AgentPhase.IDLE -> Activity.Idle(agent.idleReason ?: IdleReason.NO_ROUTE)
            AgentPhase.RELOCATING -> target?.let { Activity.Relocating(it) }
            AgentPhase.TO_SOURCE -> leg?.let { Activity.Buying(it.commodities(), it.sourceId) }
            AgentPhase.TO_DEST -> leg?.let { Activity.Selling(it.commodities(), it.sourceId, it.destId) }
        }
        val text = activity?.let(::of) ?: Text.get("activity.waiting")
        return if (agent.isOverdue(CampaignClock)) Text.format("activity.overdue", text) else text
    }

    /** Shown as the task in Nexerelin's special task group panel. */
    fun status(activity: Activity): String = Text.format("status", of(activity))

    /** Where a trip started, for Nexerelin's route segment. */
    fun origin(activity: Activity): SectorEntityToken? =
        (activity as? Activity.Selling)?.let { StarsectorTradeMarkets.entity(it.sourceId) }

    private fun market(id: String): String = Markets.byId(id)?.name ?: id
}
