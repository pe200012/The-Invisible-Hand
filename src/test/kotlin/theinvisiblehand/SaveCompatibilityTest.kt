package theinvisiblehand

import com.thoughtworks.xstream.XStream
import com.thoughtworks.xstream.io.xml.DomDriver
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import theinvisiblehand.core.autotrade.AgentPhase
import theinvisiblehand.core.autotrade.AutoTradeAgent
import theinvisiblehand.core.autotrade.PlannedLeg
import theinvisiblehand.core.autotrade.PlannedLot
import theinvisiblehand.core.dispatch.CarrierKind
import theinvisiblehand.core.dispatch.DispatchRecord
import theinvisiblehand.core.dispatch.DispatchStage
import theinvisiblehand.abilities.LootDispatchAbilityPlugin
import theinvisiblehand.autotrade.AutoTradeIntel
import theinvisiblehand.autotrade.AutoTradeManager
import theinvisiblehand.autotrade.TradeReportLine
import theinvisiblehand.autotrade.TradeReportTooltip
import theinvisiblehand.dispatch.LootDispatchIntel
import theinvisiblehand.dispatch.LootDispatchManager
import theinvisiblehand.dispatch.LootHaulTask
import theinvisiblehand.testing.PersistenceContract
import theinvisiblehand.AutoTradeIntel as LegacyIntel

/**
 * Reads XML shaped like real v1 save files. The game's XStream ignores unknown elements, so these
 * checks pass exactly when every v1 class still resolves and every kept field still fits its data.
 */
class SaveCompatibilityTest {

    private fun gameLikeXStream() = XStream(DomDriver()).apply { ignoreUnknownElements() }

    @Test
    fun `v1_0_2 trade fleet script with a route and a plan loads and finishes at once`() {
        val xml = """
            <theinvisiblehand.TradeFleetScript>
              <impactEventCounter>6</impactEventCounter>
              <interval/>
              <state>TRAVELING_TO_SELL</state>
              <currentRoute>
                <commodityId>ore</commodityId>
                <quantity>1400</quantity>
                <expectedProfit>3509.78</expectedProfit>
                <estimatedDays>30.03</estimatedDays>
                <expectedBuyCost>8680.0</expectedBuyCost>
                <expectedSellRevenue>17948.0</expectedSellRevenue>
              </currentRoute>
              <currentPlan>
                <legs>
                  <theinvisiblehand.TradeRoute><commodityId>ore</commodityId><quantity>1400</quantity></theinvisiblehand.TradeRoute>
                </legs>
                <scorePerDay>69.17</scorePerDay>
                <debug>depth=1, score=69, legs=1</debug>
              </currentPlan>
              <planIndex>0</planIndex>
              <lastSellRerouteTimestamp>-55636462726000</lastSellRerouteTimestamp>
            </theinvisiblehand.TradeFleetScript>
        """.trimIndent()

        val script = gameLikeXStream().fromXML(xml) as TradeFleetScript

        assertTrue(script.isDone)
    }

    @Test
    fun `both v1 coordinator layouts load`() {
        val v100 = """
            <theinvisiblehand.TIHTradeCoordinator>
              <reservationsByFleet/>
              <budgetQueue serialization="custom"><unserializable-parents/><java.util.ArrayDeque><default/><int>0</int></java.util.ArrayDeque></budgetQueue>
              <budgetQueueSet/>
              <nextPlanningPermitTimestamp>-1</nextPlanningPermitTimestamp>
            </theinvisiblehand.TIHTradeCoordinator>
        """.trimIndent()
        val v102 = """
            <theinvisiblehand.TIHTradeCoordinator>
              <reservationsByFleet>
                <entry>
                  <string>c3ea</string>
                  <theinvisiblehand.TIHTradeCoordinator_-Reservation>
                    <fleetId>c3ea</fleetId><commodityId>ore</commodityId><state>PLANNED_TO_BUY</state>
                  </theinvisiblehand.TIHTradeCoordinator_-Reservation>
                </entry>
              </reservationsByFleet>
              <lockedBuyCostByFleet/>
              <lastReplanTimestampByFleet/>
              <budgetQueue><queue/><members/></budgetQueue>
              <nextPlanningPermitTimestamp>-55624642575999</nextPlanningPermitTimestamp>
            </theinvisiblehand.TIHTradeCoordinator>
        """.trimIndent()

        assertTrue(gameLikeXStream().fromXML(v100) is TIHTradeCoordinator)
        assertTrue(gameLikeXStream().fromXML(v102) is TIHTradeCoordinator)
    }

    @Test
    fun `v1 intel keeps its trade history`() {
        val xml = """
            <theinvisiblehand.AutoTradeIntel>
              <tradeHistory>
                <theinvisiblehand.TradeRecord>
                  <timestamp>-55635061584000</timestamp>
                  <commodityId>organics</commodityId>
                  <sourceMarketName>Salamanca</sourceMarketName>
                  <destMarketName>Raesvelg</destMarketName>
                  <quantity>1500</quantity>
                  <profit>28531.0</profit>
                </theinvisiblehand.TradeRecord>
              </tradeHistory>
            </theinvisiblehand.AutoTradeIntel>
        """.trimIndent()

        val intel = gameLikeXStream().fromXML(xml) as LegacyIntel
        val record = intel.tradeHistory!!.single()

        assertEquals("organics", record.commodityId)
        assertEquals("Raesvelg", record.destMarketName)
        assertEquals(28531f, record.profit)
    }

    @Test
    fun `agents survive a save and load`() {
        val xs = gameLikeXStream()
        val agent = AutoTradeAgent("fleet_1", AgentPhase.STAGING, startedAt = 42L, stagingMarketId = "jangala")

        val copy = xs.fromXML(xs.toXML(agent)) as AutoTradeAgent

        assertEquals("fleet_1", copy.fleetId)
        assertEquals(AgentPhase.STAGING, copy.phase)
        assertEquals("jangala", copy.targetMarketId)
        assertEquals(42L, copy.startedAt)
    }

    @Test
    fun `a leg saved by v2_0 with one commodity loads as a leg with one lot`() {
        val agent = gameLikeXStream().fromXML(
            """
            <theinvisiblehand.core.autotrade.AutoTradeAgent>
              <fleetId>f</fleetId>
              <phase>TO_DEST</phase>
              <leg>
                <sourceId>a</sourceId><destId>b</destId><commodityId>food</commodityId><quantity>500</quantity>
                <expectedBuyCost>5000.0</expectedBuyCost><expectedRevenue>12500.0</expectedRevenue>
                <expectedNetProfit>7000.0</expectedNetProfit><estimatedDays>4.0</estimatedDays>
              </leg>
              <cargoCost>5100.0</cargoCost>
            </theinvisiblehand.core.autotrade.AutoTradeAgent>
            """.trimIndent(),
        ) as AutoTradeAgent

        val lot = agent.leg!!.lots.single()
        assertEquals(listOf("food", 500, 5_000f), listOf(lot.commodityId, lot.quantity, lot.buyCost))
        assertEquals(mapOf("food" to 500), agent.commitment()!!.goods)
    }

    @Test
    fun `a leg with several commodities survives a save and load`() {
        val xs = gameLikeXStream()
        val leg = PlannedLeg("a", "b", listOf(PlannedLot("food", 500, 5_000f), PlannedLot("metals", 300, 6_000f)), 26_000f, 15_000f, 4f)
        val agent = AutoTradeAgent("f", AgentPhase.TO_DEST, startedAt = 0L).apply { restoreFromLegacy(leg, 11_000f, 0.0, 0, emptyList()) }

        val copy = xs.fromXML(xs.toXML(agent)) as AutoTradeAgent

        assertEquals(mapOf("food" to 500, "metals" to 300), copy.leg!!.goods())
        assertEquals(11_000f, copy.leg!!.buyCost)
    }

    @Test
    fun `fields missing from a save are filled in on load`() {
        val agent = gameLikeXStream().fromXML(
            "<theinvisiblehand.core.autotrade.AutoTradeAgent><fleetId>f</fleetId></theinvisiblehand.core.autotrade.AutoTradeAgent>",
        ) as AutoTradeAgent
        val record = gameLikeXStream().fromXML(
            "<theinvisiblehand.core.dispatch.DispatchRecord><id>d</id></theinvisiblehand.core.dispatch.DispatchRecord>",
        ) as DispatchRecord

        assertEquals(AgentPhase.EVALUATING, agent.phase)
        assertNotNull(agent.tradeHistory)
        assertEquals(DispatchStage.STANDING_DOWN, record.stage)
        assertEquals(0, record.manifestUnits())
    }

    @Test
    fun `a v2_0_0 dispatch on its way to market loads as a courier delivery`() {
        val xml = """
            <theinvisiblehand.core.dispatch.DispatchRecord>
              <id>tih_dispatch_1</id>
              <requestedAt>100</requestedAt>
              <stage>TRAVELING</stage>
              <mode>SELL</mode>
              <fleetId>fleet_9</fleetId>
              <targetMarketId>jangala</targetMarketId>
              <manifest>
                <theinvisiblehand.core.dispatch.ManifestLine><kind>COMMODITY</kind><id>metals</id><quantity>120.0</quantity></theinvisiblehand.core.dispatch.ManifestLine>
              </manifest>
              <lastPromptAt>90</lastPromptAt>
              <revenue>0.0</revenue>
              <unitsSold>0</unitsSold>
              <soldMixedGoods>false</soldMixedGoods>
            </theinvisiblehand.core.dispatch.DispatchRecord>
        """.trimIndent()

        val record = gameLikeXStream().fromXML(xml) as DispatchRecord

        assertEquals(DispatchStage.TRAVELING, record.stage)
        assertEquals(CarrierKind.COURIER, record.carrier)
        assertEquals(0f, record.feeRate) // v2.0.0 couriers took no cut
        assertEquals(null, record.siteId)
        assertEquals(120, record.manifestUnits())
    }

    @Test
    fun `game-layer classes stored in saves match persisted-classes txt`() {
        val root = java.io.File(System.getProperty("tih.repoRoot") ?: error("tih.repoRoot not set"))
        val legacy = setOf(TradeFleetScript::class.java, LegacyIntel::class.java, TradeRoute::class.java, TradePlan::class.java)
        val contract = PersistenceContract(
            roots = listOf(
                AutoTradeManager::class.java, LootDispatchManager::class.java, AutoTradeIntel::class.java,
                AutoTradeTask::class.java, LootDispatchAbilityPlugin::class.java,
                LootHaulTask::class.java, LootDispatchIntel::class.java,
                TIHTradeCoordinator::class.java, TradeRecord::class.java,
                // The month's income report, which the game saves, holds these.
                TradeReportLine::class.java, TradeReportTooltip::class.java,
            ) + legacy,
            owns = { !it.name.startsWith("theinvisiblehand.core.") },
            snapshot = java.io.File(root, "src/test/resources/persisted-classes.txt"),
            mayHoldGameObjects = { it in legacy },
        )
        val problems = contract.problems().toMutableList()
        val coreSnapshot = java.io.File(root, "core/src/test/resources/persisted-classes.txt").readText()
        for (c in contract.foreignClasses) {
            if (!coreSnapshot.contains(c.name + ":") && !coreSnapshot.contains(c.name + " =")) {
                problems += "${c.name} is stored by the game layer; add it to the roots of the core PersistenceContractTest."
            }
        }
        assertTrue(problems.isEmpty()) { problems.joinToString("\n\n") + "\n\nWhole snapshot as it reads now:\n" + contract.render() }
    }
}
