package theinvisiblehand.dispatch

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class LootDispatchDispatchRecordTest {
    @Test
    fun `sale results accumulate on dispatch record`() {
        val record = LootDispatchManager.DispatchRecord(
            dispatchId = "dispatch-1",
            sourceFleetId = "source-1"
        )

        record.recordSaleResult(LootDispatchManager.SellExecutionResult(1500f, 12, false))
        record.recordSaleResult(LootDispatchManager.SellExecutionResult(250f, 3, false))

        assertEquals(1750f, record.totalRevenueEarned)
        assertEquals(15, record.totalUnitsSold)
    }

    @Test
    fun `successful sale completes dispatch at market`() {
        val record = LootDispatchManager.DispatchRecord(
            dispatchId = "dispatch-2",
            sourceFleetId = "source-2"
        )

        record.markCompletedAtMarket("Jangala", 123456L)

        assertEquals(LootDispatchManager.DispatchStage.DONE, record.stage)
        assertEquals("Finished selling at Jangala", record.stageReason)
        assertEquals(123456L, record.updatedTimestamp)
    }

    @Test
    fun `dismissed dispatch enters stand down stage`() {
        val record = LootDispatchManager.DispatchRecord(
            dispatchId = "dispatch-3",
            sourceFleetId = "source-3"
        )

        record.markStandingDown("Dispatch dismissed", 999L)

        assertEquals(LootDispatchManager.DispatchStage.STANDING_DOWN, record.stage)
        assertEquals("Dispatch dismissed", record.stageReason)
        assertEquals(999L, record.updatedTimestamp)
    }
}
