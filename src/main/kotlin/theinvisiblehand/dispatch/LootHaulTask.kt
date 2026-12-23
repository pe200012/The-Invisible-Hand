package theinvisiblehand.dispatch

import exerelin.campaign.intel.specialforces.SpecialForcesRouteAI.SpecialForcesTask
import exerelin.campaign.intel.specialforces.SpecialForcesRouteAI.TaskType

/**
 * The Nexerelin task a special task group holds while it carries a loot dispatch. Nexerelin shows
 * [getText] in its intel panel. Saved inside Nexerelin's intel: never rename or move this class or its fields.
 */
class LootHaulTask(priority: Float) : SpecialForcesTask(TaskType.WAIT_ORBIT, priority) {

    var actionText: String = ""

    /** The order the group had before this task; it gets it back afterwards. */
    var previousTask: SpecialForcesTask? = null

    var orderId: String? = null
    var assignmentEpoch: Int = 0

    override fun getText(): String = actionText
}
