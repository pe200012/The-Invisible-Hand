package theinvisiblehand.dispatch

internal sealed interface LootDispatchDispatchPlan {
    data object MissingTarget : LootDispatchDispatchPlan
    data object EmptyCargoSelection : LootDispatchDispatchPlan
    data class Ready(
        val targetMarketId: String,
        val needsCargoTransfer: Boolean
    ) : LootDispatchDispatchPlan
}

internal sealed interface LootDispatchBestRoutePlan {
    data object MissingExplicitCargoSelection : LootDispatchBestRoutePlan
    data object EmptyCargoSelection : LootDispatchBestRoutePlan
    data class Ready(
        val selectionSpec: LootDispatchCargoSelectionSpec,
        val useSourceFleetCargo: Boolean
    ) : LootDispatchBestRoutePlan
}

internal sealed interface LootDispatchTargetProfitFeedbackPlan {
    data object Hidden : LootDispatchTargetProfitFeedbackPlan
    data class Ready(
        val targetMarketId: String,
        val selectionSpec: LootDispatchCargoSelectionSpec,
        val useSourceFleetCargo: Boolean
    ) : LootDispatchTargetProfitFeedbackPlan
}

internal data class LootDispatchDismissPlan(
    val shouldMoveFleetAway: Boolean,
    val shouldReturnTransferredCargo: Boolean
)

internal class LootDispatchMenuState {
    var targetMarketId: String? = null
        private set

    var targetMarketName: String? = null
        private set

    var hasTransferredCargo: Boolean = false
        private set

    var selectedCargo: LootDispatchCargoSelectionSpec? = null
        private set

    fun setTargetMarket(marketId: String, marketName: String) {
        targetMarketId = marketId
        targetMarketName = marketName
    }

    fun setSelectedCargo(selection: LootDispatchCargoSelectionSpec?) {
        selectedCargo = selection
    }

    fun markCargoTransferred() {
        hasTransferredCargo = true
    }

    fun shouldPreviewSourceCargoForMarketChoices(): Boolean = !hasTransferredCargo

    fun planDispatch(): LootDispatchDispatchPlan {
        val marketId = targetMarketId ?: return LootDispatchDispatchPlan.MissingTarget
        val selection = selectedCargo
        if (selection != null && selection.isEmpty()) {
            return LootDispatchDispatchPlan.EmptyCargoSelection
        }
        return LootDispatchDispatchPlan.Ready(
            targetMarketId = marketId,
            needsCargoTransfer = !hasTransferredCargo
        )
    }

    fun planBestRoute(): LootDispatchBestRoutePlan {
        val selection = selectedCargo ?: return LootDispatchBestRoutePlan.MissingExplicitCargoSelection
        if (selection.isEmpty()) {
            return LootDispatchBestRoutePlan.EmptyCargoSelection
        }
        return LootDispatchBestRoutePlan.Ready(
            selectionSpec = selection,
            useSourceFleetCargo = !hasTransferredCargo
        )
    }

    fun planTargetProfitFeedback(): LootDispatchTargetProfitFeedbackPlan {
        val marketId = targetMarketId ?: return LootDispatchTargetProfitFeedbackPlan.Hidden
        val selection = selectedCargo ?: return LootDispatchTargetProfitFeedbackPlan.Hidden
        if (selection.isEmpty()) {
            return LootDispatchTargetProfitFeedbackPlan.Hidden
        }
        return LootDispatchTargetProfitFeedbackPlan.Ready(
            targetMarketId = marketId,
            selectionSpec = selection,
            useSourceFleetCargo = !hasTransferredCargo
        )
    }

    fun planDismiss(): LootDispatchDismissPlan {
        return LootDispatchDismissPlan(
            shouldMoveFleetAway = true,
            shouldReturnTransferredCargo = hasTransferredCargo
        )
    }

    fun shouldReturnFleetOnDismiss(): Boolean = planDismiss().shouldReturnTransferredCargo
}
