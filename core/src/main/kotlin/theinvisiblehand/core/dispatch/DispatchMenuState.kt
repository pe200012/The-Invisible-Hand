package theinvisiblehand.core.dispatch

sealed interface DispatchCheck {
    data object MissingTarget : DispatchCheck
    data object MissingCargo : DispatchCheck
    data class Ready(val targetMarketId: String, val selection: CargoSelection) : DispatchCheck
}

sealed interface BestRouteCheck {
    data object MissingCargo : BestRouteCheck
    data class Ready(val selection: CargoSelection) : BestRouteCheck
}

/**
 * The dialog's choices so far. Cargo stays in the player's holds until the player sends the fleet
 * off, so cancelling never has anything to hand back. The fleet only takes cargo the player selected.
 */
class DispatchMenuState {
    var targetMarketId: String? = null
        private set
    var targetMarketName: String? = null
        private set
    var selection: CargoSelection? = null
        private set

    fun selectTarget(marketId: String, marketName: String) {
        targetMarketId = marketId
        targetMarketName = marketName
    }

    fun selectCargo(selection: CargoSelection) {
        this.selection = selection
    }

    fun dispatchCheck(): DispatchCheck {
        val target = targetMarketId ?: return DispatchCheck.MissingTarget
        val chosen = selection?.takeUnless { it.isEmpty() } ?: return DispatchCheck.MissingCargo
        return DispatchCheck.Ready(target, chosen)
    }

    fun bestRouteCheck(): BestRouteCheck {
        val chosen = selection?.takeUnless { it.isEmpty() } ?: return BestRouteCheck.MissingCargo
        return BestRouteCheck.Ready(chosen)
    }

    /** The target's estimated profit can be shown once both a target and cargo are chosen. */
    fun canEstimateTarget(): Boolean = targetMarketId != null && selection?.isEmpty() == false
}
