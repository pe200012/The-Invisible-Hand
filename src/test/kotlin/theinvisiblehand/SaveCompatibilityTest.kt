package theinvisiblehand

import com.thoughtworks.xstream.XStream
import com.thoughtworks.xstream.io.xml.DomDriver
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import theinvisiblehand.core.autotrade.AgentPhase
import theinvisiblehand.core.autotrade.AutoTradeAgent
import theinvisiblehand.core.autotrade.FundingKind
import theinvisiblehand.core.autotrade.LotBasis
import theinvisiblehand.core.autotrade.LotLedger
import theinvisiblehand.core.autotrade.PlannedLeg
import theinvisiblehand.core.autotrade.PlannedLot
import theinvisiblehand.core.autotrade.TradeHistoryEntry
import theinvisiblehand.core.dispatch.CarrierKind
import theinvisiblehand.core.dispatch.CargoKey
import theinvisiblehand.core.dispatch.CargoKind
import theinvisiblehand.core.dispatch.CargoRoom
import theinvisiblehand.core.procurement.Delivery
import theinvisiblehand.core.procurement.OrderLine
import theinvisiblehand.core.procurement.OrderStage
import theinvisiblehand.core.procurement.PlannedPurchase
import theinvisiblehand.core.procurement.ProcurementOrder
import theinvisiblehand.core.procurement.Shortfall
import theinvisiblehand.core.procurement.Stop
import theinvisiblehand.core.trade.Coordination
import theinvisiblehand.core.transfer.StandingKind
import theinvisiblehand.core.transfer.StandingLine
import theinvisiblehand.core.transfer.StandingSchedule
import theinvisiblehand.core.transfer.StandingTransfer
import theinvisiblehand.core.transfer.TransferDestination
import theinvisiblehand.core.transfer.TransferLine
import theinvisiblehand.core.transfer.TransferOrder
import theinvisiblehand.core.transfer.TransferShip
import theinvisiblehand.core.transfer.TransferStage
import theinvisiblehand.core.dispatch.DispatchRecord
import theinvisiblehand.core.dispatch.DispatchStage
import theinvisiblehand.abilities.LootDispatchAbilityPlugin
import theinvisiblehand.autotrade.AutoTradeIntel
import theinvisiblehand.autotrade.AutoTradeManager
import theinvisiblehand.autotrade.NetworkOperatingFeeLine
import theinvisiblehand.autotrade.NetworkOperatingFeeTooltip
import theinvisiblehand.autotrade.TradeReportLine
import theinvisiblehand.autotrade.TradeReportTooltip
import theinvisiblehand.dispatch.LootDispatchIntel
import theinvisiblehand.dispatch.LootDispatchManager
import theinvisiblehand.dispatch.LootHaulTask
import theinvisiblehand.procurement.ProcurementIntel
import theinvisiblehand.procurement.ProcurementManager
import theinvisiblehand.procurement.ProcurementTask
import theinvisiblehand.procurement.TowedShips
import theinvisiblehand.transfer.StandingTransferIntel
import theinvisiblehand.transfer.TransferIntel
import theinvisiblehand.transfer.TransferManager
import theinvisiblehand.transfer.TransferTask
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
    fun `an old leg on its way to buy still reserves stock after loading`() {
        val agent = gameLikeXStream().fromXML(
            """
            <theinvisiblehand.core.autotrade.AutoTradeAgent>
              <fleetId>f</fleetId>
              <phase>TO_SOURCE</phase>
              <leg>
                <sourceId>a</sourceId><destId>b</destId><commodityId>food</commodityId>
                <quantity>500</quantity><expectedBuyCost>5000.0</expectedBuyCost>
              </leg>
            </theinvisiblehand.core.autotrade.AutoTradeAgent>
            """.trimIndent(),
        ) as AutoTradeAgent

        val flow = Coordination.flowClaimedByOthers(agent.flowClaims(), "other", coordinated = false)
        assertEquals(500, flow.reserved("a", "food"))
    }

    @Test
    fun `a mixed leg keeps each planned sale venue on load`() {
        val xs = gameLikeXStream()
        val lots = listOf(PlannedLot("food", 500, 5_000f, blackMarketBuy = true), PlannedLot("metals", 300, 6_000f, blackMarketSale = true))
        val leg = PlannedLeg("a", "b", lots, 26_000f, 15_000f, 4f)
        val agent = AutoTradeAgent("f", AgentPhase.TO_DEST, startedAt = 0L).apply { restoreFromLegacy(leg, 11_000f, 0.0, 0, emptyList()) }

        val copy = xs.fromXML(xs.toXML(agent)) as AutoTradeAgent

        assertEquals(mapOf("food" to 500, "metals" to 300), copy.leg!!.goods())
        assertEquals(11_000f, copy.leg!!.buyCost)
        assertEquals(lots, copy.leg!!.lots)
    }

    @Test
    fun `old cargo and receipts carry no black market trades`() {
        val xs = gameLikeXStream()
        val lot = xs.fromXML("<theinvisiblehand.core.autotrade.PlannedLot><commodityId>food</commodityId></theinvisiblehand.core.autotrade.PlannedLot>") as PlannedLot
        val entry = xs.fromXML("<theinvisiblehand.core.autotrade.TradeHistoryEntry/>") as TradeHistoryEntry
        val report = xs.fromXML("<theinvisiblehand.autotrade.TradeReportLine><sales>600.0</sales></theinvisiblehand.autotrade.TradeReportLine>") as TradeReportLine

        assertFalse(lot.blackMarketBuy || lot.blackMarketSale)
        assertFalse(entry.blackMarketBuy || entry.blackMarketSale)
        assertEquals(0f, report.blackMarketSales)
        report.addSale(300f, 90f, 200f)
        report.addOffload(120f, 70f)
        val copy = xs.fromXML(xs.toXML(report)) as TradeReportLine
        assertEquals(270f, copy.blackMarketSales)
        assertEquals(900f, copy.sales)
        assertEquals(120f, copy.offloaded)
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
        assertEquals(0.0, agent.blackMarketSales)
        assertEquals(null, agent.backhaulTargetId)
        assertEquals(DispatchStage.STANDING_DOWN, record.stage)
        assertEquals(0, record.manifestUnits())
    }

    @Test
    fun `backhaulTargetId survives save and load and defaults to null in older saves`() {
        val xs = gameLikeXStream()
        val withTarget = xs.fromXML(
            """
            <theinvisiblehand.core.autotrade.AutoTradeAgent>
              <fleetId>f</fleetId>
              <phase>TO_SOURCE</phase>
              <backhaulTargetId>jangala</backhaulTargetId>
            </theinvisiblehand.core.autotrade.AutoTradeAgent>
            """.trimIndent(),
        ) as AutoTradeAgent
        val roundTrip = xs.fromXML(xs.toXML(withTarget)) as AutoTradeAgent
        assertEquals("jangala", roundTrip.backhaulTargetId)

        val oldSave = xs.fromXML(
            """
            <theinvisiblehand.core.autotrade.AutoTradeAgent>
              <fleetId>f</fleetId>
              <phase>TO_SOURCE</phase>
            </theinvisiblehand.core.autotrade.AutoTradeAgent>
            """.trimIndent(),
        ) as AutoTradeAgent
        assertEquals(null, oldSave.backhaulTargetId)
    }

    @Test
    fun `orders placed before black market access stay legal after loading`() {
        val xml = """
            <theinvisiblehand.core.procurement.ProcurementOrder>
              <stops><theinvisiblehand.core.procurement.Stop>
                <purchases><theinvisiblehand.core.procurement.PlannedPurchase/></purchases>
              </theinvisiblehand.core.procurement.Stop></stops>
              <purchases><theinvisiblehand.core.procurement.Purchase/></purchases>
            </theinvisiblehand.core.procurement.ProcurementOrder>
        """.trimIndent()
        val order = gameLikeXStream().fromXML(xml) as ProcurementOrder
        assertEquals(false, order.allowBlackMarkets)
        assertEquals(false, order.stops.single().purchases.single().blackMarket)
        assertEquals(false, order.purchases.single().blackMarket)
    }

    @Test
    fun `a procurement order in the middle of its run survives a save and load`() {
        val xs = gameLikeXStream()
        val gun = CargoKey(CargoKind.WEAPON, "gauss")
        val gunLine = OrderLine(OrderLine.goodsLineId(gun), gun.kind, gun.id, null, "Gauss Cannon", 3, 21_000f, null, 0f)
        val shipLine = OrderLine(OrderLine.shipLineId("m1"), null, "m1", "eagle", "Eagle", 1, 90_000f, "jangala", 4f)
        val order = ProcurementOrder("o", "fleet", 5L, listOf(gunLine, shipLine), allowBlackMarkets = true).apply {
            stage = OrderStage.DELIVERING
            delivery = Delivery.STORAGE
            storageMarketId = "culann"
            recordPurchase(gunLine, 2, 42_000f, "Sindria", 6L)
            recordPurchase(shipLine, 1, 90_000f, "Jangala", 7L, blackMarket = true)
            drop(gunLine, 1, Shortfall.TOO_EXPENSIVE)
            stops += Stop("asharu", listOf(PlannedPurchase(gunLine.id, "black_market", 1, 21_000f, blackMarket = true)))
            towFuel = 12.5f
        }

        val copy = xs.fromXML(xs.toXML(order)) as ProcurementOrder

        assertTrue(copy.allowBlackMarkets)
        assertTrue(copy.stops.single().purchases.single().blackMarket)
        assertEquals(listOf(false, true), copy.purchases.map { it.blackMarket })
        assertEquals(OrderStage.DELIVERING, copy.stage)
        assertEquals("culann", copy.storageMarketId)
        assertEquals(listOf(2, 1), copy.lines.map { it.bought })
        assertEquals(Shortfall.TOO_EXPENSIVE, copy.line(gunLine.id)!!.shortfall)
        assertEquals(0, copy.line(gunLine.id)!!.open)
        assertEquals(2, copy.manifestUnits())
        assertEquals(listOf("m1"), copy.towedShipIds)
        assertEquals(4f, copy.towedFuelPerLy())
        assertEquals("asharu", copy.stops.single().marketId)
        assertEquals(132_000f, copy.spent)
        assertEquals(12.5f, copy.towFuel)
    }

    @Test
    fun `a transfer between trips survives a save and load`() {
        val xs = gameLikeXStream()
        val metals = CargoKey(CargoKind.COMMODITY, "metals")
        val order = TransferOrder(
            "t", "fleet", 5L, "culann",
            listOf(TransferLine(metals.kind, metals.id, null, "Metals", 3000f)), listOf(TransferShip("m1", "Eagle", 4f)),
        ).apply {
            destination = TransferDestination.STORAGE
            destinationMarketId = "eochu_bres"
            stage = TransferStage.DELIVERING
            loadTrip({ 3000f }, CargoRoom(1000f, 0f, 0f)) { CargoRoom(1f, 0f, 0f) }
            shipTowed("m1")
            trips = 1
            towFuel = 6f
        }

        val copy = xs.fromXML(xs.toXML(order)) as TransferOrder

        assertEquals(TransferStage.DELIVERING, copy.stage)
        assertEquals("eochu_bres", copy.destinationMarketId)
        assertEquals(1000f, copy.lines.single().taken)
        assertEquals(1000, copy.manifestUnits())
        assertEquals(4f, copy.towedFuelPerLy())
        assertTrue(copy.hasMoreToMove())
        assertEquals(6f, copy.towFuel)
    }

    @Test
    fun `a standing transfer in the middle of a cycle survives a save and load`() {
        val xs = gameLikeXStream()
        val metals = CargoKey(CargoKind.COMMODITY, "metals")
        val s = StandingTransfer(
            "s", "fleet", StandingKind.TOP_UP, 5L, listOf("culann", "jangala"), "eochu_bres",
            listOf(StandingLine(metals.kind, metals.id, null, "Metals", 500f)),
        ).apply {
            schedule = StandingSchedule.AFTER_PRODUCTION
            startCycle(100L, 37, listOf("culann", "jangala"))
            nextSource()
            runOrderId = "t"
            record(90L, 300, 0, 0, 0f, 12f)
        }

        val copy = xs.fromXML(xs.toXML(s)) as StandingTransfer

        assertEquals("jangala", copy.nextSource())
        assertEquals("t", copy.runOrderId)
        assertEquals(37, copy.lastCycleMonth)
        assertEquals(StandingSchedule.AFTER_PRODUCTION, copy.schedule)
        assertEquals(mapOf(metals to 200f), copy.plan(mapOf(metals to 999f), mapOf(metals to 300f)) { true })
        assertEquals(300, copy.unitsMoved)
    }

    @Test
    fun `old standing transfer and transfer order XML without milk-run or reorder fields stay compatible`() {
        val xs = gameLikeXStream()
        val metals = CargoKey(CargoKind.COMMODITY, "metals")
        val oldStanding = xs.fromXML(
            """
            <theinvisiblehand.core.transfer.StandingTransfer>
              <id>s_old</id>
              <fleetId>f</fleetId>
              <kind>TOP_UP</kind>
              <sources><string>culann</string></sources>
              <destinationMarketId>eochu_bres</destinationMarketId>
              <lines>
                <theinvisiblehand.core.transfer.StandingLine>
                  <kind>COMMODITY</kind><id>metals</id><name>Metals</name><amount>500.0</amount>
                </theinvisiblehand.core.transfer.StandingLine>
              </lines>
            </theinvisiblehand.core.transfer.StandingTransfer>
            """.trimIndent(),
        ) as StandingTransfer
        assertEquals(1f, oldStanding.reorderRatio)
        assertEquals(mapOf(metals to 1f), oldStanding.plan(mapOf(metals to 50f), mapOf(metals to 499f)) { true })

        val oldOrder = xs.fromXML(
            """
            <theinvisiblehand.core.transfer.TransferOrder>
              <id>t_old</id>
              <fleetId>f</fleetId>
              <sourceMarketId>culann</sourceMarketId>
              <stage>PICKING_UP</stage>
              <destination>STORAGE</destination>
              <destinationMarketId>eochu_bres</destinationMarketId>
            </theinvisiblehand.core.transfer.TransferOrder>
            """.trimIndent(),
        ) as TransferOrder
        assertNotNull(oldOrder.extraSources)
        assertTrue(oldOrder.extraSources.isEmpty())
        assertEquals("culann", oldOrder.activeSourceId())
        assertEquals("culann", oldOrder.returnSourceId())
        assertEquals(null, oldOrder.topUpTargets)
        assertEquals(false, oldOrder.stopAfterDelivery)
        assertEquals(null, oldOrder.cargoBySource)
        assertEquals(null, oldOrder.returnedToNames)

        // New milk-run order with top-up targets, per-source cargo/ship origins, and return names round-trips intact.
        val shipA = TransferShip("m1", "Eagle", 4f)
        val shipB = TransferShip("m2", "Falcon", 3f)
        val milkOrder = TransferOrder(
            "t_milk", "fleet", 10L, "culann",
            listOf(TransferLine(metals.kind, metals.id, null, "Metals", 300f)),
            listOf(shipA, shipB),
        ).apply {
            destination = TransferDestination.STORAGE
            destinationMarketId = "eochu_bres"
            stage = TransferStage.RETURNING
            currentSourceId = "jangala"
            topUpTargets = mutableMapOf(metals to 500f)
            stopAfterDelivery = true
            loadTrip({ 100f }, CargoRoom(1000f, 0f, 0f)) { CargoRoom(1f, 0f, 0f) }
            recordLoadedFrom("culann", metals, 100f)
            shipTowed("m1", "culann")
            loadTrip({ 50f }, CargoRoom(900f, 0f, 0f)) { CargoRoom(1f, 0f, 0f) }
            recordLoadedFrom("jangala", metals, 50f)
            shipTowed("m2", "jangala")
            recordReturnedTo("Culann")
        }
        val milkCopy = xs.fromXML(xs.toXML(milkOrder)) as TransferOrder
        assertEquals(mapOf(metals to 500f), milkCopy.topUpTargets)
        assertTrue(milkCopy.stopAfterDelivery)
        assertEquals(listOf("culann", "jangala"), milkCopy.pendingReturnSources())
        assertEquals(100f, milkCopy.cargoToReturnAt("culann", includeOrphaned = false) { true }.single().quantity, 1e-4f)
        assertEquals(setOf("m2"), milkCopy.shipsToReturnAt("jangala", includeOrphaned = false) { true })
        assertEquals(listOf("Culann"), milkCopy.returnedToNames)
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
        assertEquals(null, record.originMarketId)
        assertEquals(0f, record.siteLy)
        assertEquals(0, record.assignmentEpoch)
        assertEquals(null, record.carrierEpoch)
        assertEquals(null, record.pausedReason)
        assertFalse(record.unshieldedContract)
        assertEquals(0, record.escortFP)
        assertEquals(0f, record.escortFeePaid, 1e-4f)
    }

    @Test
    fun `legacy tasks and TowedShips load without new token or ownership record fields`() {
        val xs = gameLikeXStream()
        val autoTask = xs.fromXML("<theinvisiblehand.AutoTradeTask><tradeActionText>Trading</tradeActionText></theinvisiblehand.AutoTradeTask>") as AutoTradeTask
        val haulTask = xs.fromXML("<theinvisiblehand.dispatch.LootHaulTask><actionText>Hauling</actionText></theinvisiblehand.dispatch.LootHaulTask>") as LootHaulTask
        val procTask = xs.fromXML("<theinvisiblehand.procurement.ProcurementTask><actionText>Buying</actionText></theinvisiblehand.procurement.ProcurementTask>") as ProcurementTask
        val xferTask = xs.fromXML("<theinvisiblehand.transfer.TransferTask><actionText>Moving</actionText></theinvisiblehand.transfer.TransferTask>") as TransferTask
        val towed = xs.fromXML("<theinvisiblehand.procurement.TowedShips><holds/></theinvisiblehand.procurement.TowedShips>") as TowedShips

        assertEquals(null, autoTask.orderId)
        assertEquals(0, autoTask.assignmentEpoch)
        assertEquals(null, haulTask.orderId)
        assertEquals(0, haulTask.assignmentEpoch)
        assertEquals(null, procTask.orderId)
        assertEquals(0, procTask.assignmentEpoch)
        assertEquals(null, xferTask.orderId)
        assertEquals(0, xferTask.assignmentEpoch)
        assertTrue(towed.heldOrderIds().isEmpty())
    }

    @Test
    fun `legacy AutoTradeAgent and TradeReportLine default W2 fields and LotLedger round-trips`() {
        val xs = gameLikeXStream()
        val oldAgent = xs.fromXML(
            "<theinvisiblehand.core.autotrade.AutoTradeAgent><fleetId>f</fleetId><phase>TO_DEST</phase><cargoCost>5000.0</cargoCost><costOnAccount>true</costOnAccount></theinvisiblehand.core.autotrade.AutoTradeAgent>",
        ) as AutoTradeAgent
        assertFalse(oldAgent.usesLotLedger)
        assertTrue(oldAgent.legacyCostOnAccount)
        assertEquals(5000f, oldAgent.unsettledCost)
        assertFalse(oldAgent.unshieldedContract)
        assertEquals(null, oldAgent.retreatMarketId)

        val oldReportLine = xs.fromXML(
            "<theinvisiblehand.autotrade.TradeReportLine><fleetId>f</fleetId><sales>100.0</sales></theinvisiblehand.autotrade.TradeReportLine>",
        ) as TradeReportLine
        assertEquals(null, oldReportLine.groupId)
        assertEquals(null, oldReportLine.carrierEpoch)
        assertEquals(0f, oldReportLine.prepaidProfit)
        assertEquals(0f, oldReportLine.absorbedLoss)
        assertEquals(0f, oldReportLine.cargoLoss)
        assertEquals(0f, oldReportLine.feesPaid)
        assertEquals(0f, oldReportLine.directFees)
        assertEquals(0f, oldReportLine.legacyAccountNet)

        val feeLine = NetworkOperatingFeeLine("206-4", openingLoss = 50_000L, profitBase = 500_000L, taxableProfit = 450_000L, feeApplied = 150_000L, closingLoss = 0L, shadowOnly = false)
        val feeCopy = xs.fromXML(xs.toXML(feeLine)) as NetworkOperatingFeeLine
        assertEquals("206-4", feeCopy.periodId)
        assertEquals(50_000L, feeCopy.openingLoss)
        assertEquals(150_000L, feeCopy.feeApplied)
        assertFalse(feeCopy.shadowOnly)

        val oldLeg = xs.fromXML(
            "<theinvisiblehand.core.autotrade.PlannedLeg><sourceId>a</sourceId><destId>b</destId><expectedRevenue>100</expectedRevenue><expectedNetProfit>20</expectedNetProfit><estimatedDays>2</estimatedDays><commodityId>food</commodityId><quantity>10</quantity><expectedBuyCost>80</expectedBuyCost></theinvisiblehand.core.autotrade.PlannedLeg>",
        ) as theinvisiblehand.core.autotrade.PlannedLeg
        assertEquals(0L, oldLeg.insurancePaid)
        assertEquals(0.0, oldLeg.insuranceValueBase, 0.0)
        assertFalse(oldLeg.unshieldedContract)

        val ledger = LotLedger()
        ledger.add(listOf(LotBasis("ord_1", ledger.nextLegSerial(), "tx_1", "food", 100, 1_500L, fundingKind = FundingKind.PREPAID_MONTHLY, carrierEpoch = "g|f|1", fleetId = "f", groupId = "g")))
        val copy = xs.fromXML(xs.toXML(ledger)) as LotLedger
        assertEquals(1_500L, copy.openPrepaidCostFor("f"))
        assertEquals(1, copy.allOpen().size)
        assertEquals("ord_1", copy.allOpen().single().orderId)
        assertEquals(FundingKind.PREPAID_MONTHLY, copy.allOpen().single().fundingKind)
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
                ProcurementManager::class.java, ProcurementTask::class.java, ProcurementIntel::class.java, TowedShips::class.java,
                theinvisiblehand.procurement.PortVisitListener::class.java,
                TransferManager::class.java, TransferTask::class.java, TransferIntel::class.java, StandingTransferIntel::class.java,
                TIHTradeCoordinator::class.java, TradeRecord::class.java,
                // The month's income report, which the game saves, holds these.
                TradeReportLine::class.java, TradeReportTooltip::class.java,
                NetworkOperatingFeeLine::class.java, NetworkOperatingFeeTooltip::class.java,
                // Combat reconciliation script, metadata and fleet-held listener.
                theinvisiblehand.game.CombatReconciler::class.java,
                theinvisiblehand.game.TIHCombatListener::class.java,
            ) + legacy,
            owns = { !it.name.startsWith("theinvisiblehand.core.") },
            snapshot = java.io.File(root, "src/test/resources/persisted-classes.txt"),
            // Towed ships belong to the player and have to be saved as they are.
            mayHoldGameObjects = { it in legacy || it == TowedShips::class.java },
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
