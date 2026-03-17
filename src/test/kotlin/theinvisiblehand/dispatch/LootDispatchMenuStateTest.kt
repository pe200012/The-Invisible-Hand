package theinvisiblehand.dispatch

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LootDispatchMenuStateTest {
    @Test
    fun `dispatch is blocked until a target market is selected`() {
        val state = LootDispatchMenuState()

        assertEquals(LootDispatchDispatchPlan.MissingTarget, state.planDispatch())
    }

    @Test
    fun `dispatch requires cargo transfer after selecting a target for the first time`() {
        val state = LootDispatchMenuState()
        state.setTargetMarket("jangala", "Jangala")

        assertEquals(
            LootDispatchDispatchPlan.Ready(targetMarketId = "jangala", needsCargoTransfer = true),
            state.planDispatch()
        )
    }

    @Test
    fun `dispatch skips transfer after cargo has already been moved`() {
        val state = LootDispatchMenuState()
        state.setTargetMarket("jangala", "Jangala")
        state.markCargoTransferred()

        assertEquals(
            LootDispatchDispatchPlan.Ready(targetMarketId = "jangala", needsCargoTransfer = false),
            state.planDispatch()
        )
    }

    @Test
    fun `dismiss always stands the fleet down and only returns cargo after transfer`() {
        val state = LootDispatchMenuState()
        state.setTargetMarket("jangala", "Jangala")

        assertEquals(
            LootDispatchDismissPlan(
                shouldMoveFleetAway = true,
                shouldReturnTransferredCargo = false
            ),
            state.planDismiss()
        )

        state.markCargoTransferred()

        assertEquals(
            LootDispatchDismissPlan(
                shouldMoveFleetAway = true,
                shouldReturnTransferredCargo = true
            ),
            state.planDismiss()
        )
    }

    @Test
    fun `target selection previews source cargo before transfer and dispatch cargo after transfer`() {
        val state = LootDispatchMenuState()

        assertTrue(state.shouldPreviewSourceCargoForMarketChoices())

        state.markCargoTransferred()

        assertFalse(state.shouldPreviewSourceCargoForMarketChoices())
    }

    @Test
    fun `dispatch is blocked when explicit commodity selection is empty`() {
        val state = LootDispatchMenuState()
        state.setTargetMarket("jangala", "Jangala")
        state.setSelectedCargo(LootDispatchCargoSelectionSpec(emptyMap()))

        assertEquals(LootDispatchDispatchPlan.EmptyCargoSelection, state.planDispatch())
    }

    @Test
    fun `dispatch is allowed when explicit commodity selection has entries`() {
        val state = LootDispatchMenuState()
        state.setTargetMarket("jangala", "Jangala")
        state.setSelectedCargo(
            LootDispatchCargoSelectionSpec(
                mapOf(LootDispatchCargoKey.Commodity("ore") to 50f)
            )
        )

        assertEquals(
            LootDispatchDispatchPlan.Ready(targetMarketId = "jangala", needsCargoTransfer = true),
            state.planDispatch()
        )
    }

    @Test
    fun `best route is blocked until explicit commodity selection exists`() {
        val state = LootDispatchMenuState()

        assertEquals(
            LootDispatchBestRoutePlan.MissingExplicitCargoSelection,
            state.planBestRoute()
        )

        state.setSelectedCargo(LootDispatchCargoSelectionSpec(emptyMap()))

        assertEquals(
            LootDispatchBestRoutePlan.EmptyCargoSelection,
            state.planBestRoute()
        )
    }

    @Test
    fun `best route uses explicit commodity selection and respects transfer state`() {
        val selection = LootDispatchCargoSelectionSpec(
            mapOf(LootDispatchCargoKey.Commodity("ore") to 50f)
        )
        val state = LootDispatchMenuState()
        state.setSelectedCargo(selection)

        assertEquals(
            LootDispatchBestRoutePlan.Ready(
                selectionSpec = selection,
                useSourceFleetCargo = true
            ),
            state.planBestRoute()
        )

        state.markCargoTransferred()

        assertEquals(
            LootDispatchBestRoutePlan.Ready(
                selectionSpec = selection,
                useSourceFleetCargo = false
            ),
            state.planBestRoute()
        )
    }

    @Test
    fun `target profit feedback is hidden without both target and non-empty explicit selection`() {
        val selection = LootDispatchCargoSelectionSpec(
            mapOf(LootDispatchCargoKey.Commodity("ore") to 50f)
        )
        val state = LootDispatchMenuState()

        assertEquals(
            LootDispatchTargetProfitFeedbackPlan.Hidden,
            state.planTargetProfitFeedback()
        )

        state.setTargetMarket("jangala", "Jangala")

        assertEquals(
            LootDispatchTargetProfitFeedbackPlan.Hidden,
            state.planTargetProfitFeedback()
        )

        state.setSelectedCargo(LootDispatchCargoSelectionSpec(emptyMap()))

        assertEquals(
            LootDispatchTargetProfitFeedbackPlan.Hidden,
            state.planTargetProfitFeedback()
        )

        val secondState = LootDispatchMenuState()
        secondState.setSelectedCargo(selection)

        assertEquals(
            LootDispatchTargetProfitFeedbackPlan.Hidden,
            secondState.planTargetProfitFeedback()
        )
    }

    @Test
    fun `target profit feedback uses explicit selection and respects transfer state`() {
        val selection = LootDispatchCargoSelectionSpec(
            mapOf(LootDispatchCargoKey.Commodity("ore") to 50f)
        )
        val state = LootDispatchMenuState()
        state.setTargetMarket("jangala", "Jangala")
        state.setSelectedCargo(selection)

        assertEquals(
            LootDispatchTargetProfitFeedbackPlan.Ready(
                targetMarketId = "jangala",
                selectionSpec = selection,
                useSourceFleetCargo = true
            ),
            state.planTargetProfitFeedback()
        )

        state.markCargoTransferred()

        assertEquals(
            LootDispatchTargetProfitFeedbackPlan.Ready(
                targetMarketId = "jangala",
                selectionSpec = selection,
                useSourceFleetCargo = false
            ),
            state.planTargetProfitFeedback()
        )
    }
}
