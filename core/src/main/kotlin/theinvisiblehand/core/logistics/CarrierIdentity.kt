package theinvisiblehand.core.logistics

/** Disposition of a towed ship tracked by the game layer's TowedShips registry. */
enum class TowDisposition {
    TOWED,
    STORED,
    HANDED_OVER,
    RETURNED,
    LOST,
}

/** Formats and checks carrier generation identities binding group id, fleet id and takeover sequence. */
object CarrierIdentity {
    fun format(groupId: String, fleetId: String, epoch: Int): String = "$groupId|$fleetId|$epoch"

    /** True when [carrierEpoch] was minted for [fleetId]. Absent epochs on legacy saves match any fleet. */
    fun matchesFleet(carrierEpoch: String?, fleetId: String): Boolean {
        if (carrierEpoch.isNullOrEmpty()) return true
        val parts = carrierEpoch.split('|')
        return parts.size == 3 && parts[1] == fleetId
    }

    /** Checks task token ownership while remaining compatible with legacy saves lacking tokens. */
    fun matchesToken(
        taskOrderId: String?,
        taskEpoch: Int,
        expectedOrderId: String?,
        expectedEpoch: Int?,
    ): Boolean {
        if (expectedOrderId == null) return true
        if (taskOrderId == null && taskEpoch == 0) return true
        if (taskOrderId != expectedOrderId) return false
        return expectedEpoch == null || expectedEpoch == 0 || taskEpoch == expectedEpoch
    }
}
