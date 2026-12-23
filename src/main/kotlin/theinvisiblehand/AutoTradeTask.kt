package theinvisiblehand

import exerelin.campaign.intel.specialforces.SpecialForcesRouteAI.SpecialForcesTask
import exerelin.campaign.intel.specialforces.SpecialForcesRouteAI.TaskType

/**
 * The Nexerelin task a special task group holds while auto-trading. Nexerelin shows [getText] in its
 * intel panel. Saved inside Nexerelin's intel: never rename or move this class or its field.
 */
class AutoTradeTask(priority: Float) : SpecialForcesTask(TaskType.WAIT_ORBIT, priority) {

    var tradeActionText: String = ""
    var orderId: String? = null
    var assignmentEpoch: Int = 0

    override fun getText(): String = tradeActionText
}
