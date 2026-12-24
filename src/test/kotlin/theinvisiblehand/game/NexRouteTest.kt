package theinvisiblehand.game

import com.fs.starfarer.api.campaign.SectorEntityToken
import com.fs.starfarer.api.impl.campaign.fleets.RouteManager.RouteData
import com.fs.starfarer.api.impl.campaign.fleets.RouteManager.RouteSegment
import exerelin.campaign.intel.specialforces.SpecialForcesRouteAI.ROUTE_IDLE_SEGMENT
import exerelin.campaign.intel.specialforces.SpecialForcesRouteAI.SpecialForcesTask
import exerelin.campaign.intel.specialforces.SpecialForcesRouteAI.TaskType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import theinvisiblehand.AutoTradeTask
import theinvisiblehand.dispatch.LootHaulTask
import theinvisiblehand.procurement.ProcurementTask
import theinvisiblehand.transfer.TransferTask
import java.lang.reflect.Proxy

class NexRouteTest {
    private fun token() = Proxy.newProxyInstance(
        javaClass.classLoader, arrayOf(SectorEntityToken::class.java),
    ) { _, _, _ -> null } as SectorEntityToken

    private val origin = token()
    private val target = token()
    private val travel = RouteSegment(0f, origin, target)
    private val action = RouteSegment(999999f, origin)
    private val idle = RouteSegment(365f, origin, ROUTE_IDLE_SEGMENT)
    private val route = RouteData("test", null, 1L, null).apply {
        addSegment(travel)
        addSegment(action)
        addSegment(idle)
    }

    @Test
    fun `all four Nex tasks retain a local hold after reaching a changing target`() {
        for (task in listOf(AutoTradeTask(1f), TransferTask(1f), ProcurementTask(1f), LootHaulTask(1f))) {
            route.current = travel
            task.entity = target
            NexBridge.anchorWaitOrbit(route, task, 999999f)
            assertTrue(travel.isTravel)
            route.goToAtLeastNext(travel)
            assertSame(action, route.current)
            assertFalse(action.isTravel)
            assertSame(target, action.from)
            task.entity = origin
            NexBridge.anchorWaitOrbit(route, task, 999999f)
            assertSame(origin, action.from)
            assertFalse(action.isTravel)
        }
    }

    @Test
    fun `old arrival callback cannot push a restored action into autonomous patrol`() {
        action.to = target
        action.daysMax = 11.35f
        action.elapsed = 18.74f
        route.current = action
        val task = AutoTradeTask(1f).apply { entity = target }
        NexBridge.anchorWaitOrbit(route, task, 999999f)
        val restored = route.current
        route.goToAtLeastNext(action)
        NexBridge.anchorWaitOrbit(route, task, 999999f)
        assertSame(restored, route.current)
        assertSame(restored, route.segments[1])
        assertEquals(999999f, restored.daysMax)
        assertFalse(restored.isTravel)
    }

    @Test
    fun `only TIH tasks may recover from a saved idle segment`() {
        route.current = idle
        NexBridge.anchorWaitOrbit(route, SpecialForcesTask(TaskType.WAIT_ORBIT, 1f), 999999f)
        assertSame(idle, route.current)
        NexBridge.anchorWaitOrbit(route, TransferTask(1f), 999999f)
        assertSame(route.segments[1], route.current)
        assertFalse(route.current.isTravel)
    }
}
