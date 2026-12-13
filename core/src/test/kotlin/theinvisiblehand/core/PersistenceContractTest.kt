package theinvisiblehand.core

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import theinvisiblehand.core.autotrade.AutoTradeAgent
import theinvisiblehand.core.dispatch.DispatchRecord
import theinvisiblehand.testing.PersistenceContract
import java.io.File

class PersistenceContractTest {
    private val root = File(System.getProperty("tih.repoRoot") ?: error("tih.repoRoot not set"))

    @Test
    fun `core classes stored in saves match persisted-classes txt`() {
        val contract = PersistenceContract(
            // The game layer stores these (AutoTradeManager.agents, LootDispatchManager.records).
            roots = listOf(AutoTradeAgent::class.java, DispatchRecord::class.java),
            owns = { it.name.startsWith("theinvisiblehand.core.") },
            snapshot = File(root, "core/src/test/resources/persisted-classes.txt"),
        )
        val problems = contract.problems()
        assertTrue(problems.isEmpty()) { problems.joinToString("\n\n") + "\n\nWhole snapshot as it reads now:\n" + contract.render() }
    }
}
