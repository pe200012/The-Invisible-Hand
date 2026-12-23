package theinvisiblehand.core

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import theinvisiblehand.core.autotrade.AutoTradeAgent
import theinvisiblehand.core.autotrade.LotLedger
import theinvisiblehand.core.combat.CombatIncidentLedger
import theinvisiblehand.core.dispatch.DispatchRecord
import theinvisiblehand.core.logistics.TowDisposition
import theinvisiblehand.core.procurement.IntelSource
import theinvisiblehand.core.procurement.PortIntelStore
import theinvisiblehand.core.procurement.ProcurementOrder
import theinvisiblehand.core.procurement.ProcurementWish
import theinvisiblehand.core.procurement.WishQueryBudget
import theinvisiblehand.core.procurement.WishState
import theinvisiblehand.core.transfer.StandingTransfer
import theinvisiblehand.core.transfer.TransferOrder
import theinvisiblehand.testing.PersistenceContract
import java.io.File

class PersistenceContractTest {
    private val root = File(System.getProperty("tih.repoRoot") ?: error("tih.repoRoot not set"))

    @Test
    fun `core classes stored in saves match persisted-classes txt`() {
        val contract = PersistenceContract(
            // The game layer stores these (AutoTradeManager.agents, LootDispatchManager.records, ProcurementManager.orders/portIntel/wishes/wishBudget,
            // TransferManager.orders).
            roots = listOf(
                AutoTradeAgent::class.java,
                LotLedger::class.java,
                CombatIncidentLedger::class.java,
                DispatchRecord::class.java,
                ProcurementOrder::class.java,
                PortIntelStore::class.java,
                IntelSource::class.java,
                ProcurementWish::class.java,
                WishState::class.java,
                WishQueryBudget::class.java,
                TransferOrder::class.java,
                StandingTransfer::class.java,
                TowDisposition::class.java,
            ),
            owns = { it.name.startsWith("theinvisiblehand.core.") },
            snapshot = File(root, "core/src/test/resources/persisted-classes.txt"),
        )
        val problems = contract.problems()
        assertTrue(problems.isEmpty()) { problems.joinToString("\n\n") + "\n\nWhole snapshot as it reads now:\n" + contract.render() }
    }
}
