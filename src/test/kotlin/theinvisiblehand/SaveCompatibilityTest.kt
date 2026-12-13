package theinvisiblehand

import com.thoughtworks.xstream.XStream
import com.thoughtworks.xstream.io.xml.DomDriver
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import theinvisiblehand.core.autotrade.AgentPhase
import theinvisiblehand.core.autotrade.AutoTradeAgent
import theinvisiblehand.core.dispatch.DispatchRecord
import theinvisiblehand.core.dispatch.DispatchStage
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
    fun `classes stored in saves keep their names and fields`() {
        val frozen = mapOf(
            "theinvisiblehand.AutoTradeTask" to listOf("tradeActionText"),
            "theinvisiblehand.abilities.LootDispatchAbilityPlugin" to emptyList(),
            "theinvisiblehand.autotrade.AutoTradeManager" to listOf("agents", "intels", "lastSummaryAt"),
            "theinvisiblehand.autotrade.AutoTradeIntel" to listOf("fleetId", "fleetName", "stopReasonKey"),
            "theinvisiblehand.dispatch.LootDispatchManager" to listOf("records"),
        )
        for ((name, fields) in frozen) {
            val type = Class.forName(name)
            for (field in fields) assertNotNull(type.getDeclaredField(field), "$name.$field")
        }
    }
}
