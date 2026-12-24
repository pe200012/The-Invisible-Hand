package theinvisiblehand.procurement

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.PlayerMarketTransaction
import com.fs.starfarer.api.campaign.econ.MarketAPI
import com.fs.starfarer.api.campaign.listeners.ColonyInteractionListener
import com.fs.starfarer.api.util.Misc
import java.io.Serializable

/**
 * Lightweight, entity-free listener capturing rare-item channel snapshots when the player physically
 * opens a market while docked in the same star system/location within docking range (Q03).
 * Third-party remote market callbacks, remote estimates and background scans never record snapshots.
 * Saved by the sector's listener manager: never rename or move this class.
 */
class PortVisitListener : ColonyInteractionListener, Serializable {

    override fun reportPlayerOpenedMarket(market: MarketAPI?) {
        if (market == null || !isPlayerPhysicallyAtMarket(market)) return
        // Capture whatever is currently on the shelves without forcing a stock refresh.
        runCatching { ProcurementManager.get().recordPlayerVisit(market, requirePhysicalDock = false) }
    }

    override fun reportPlayerOpenedMarketAndCargoUpdated(market: MarketAPI?) {
        if (market == null || !isPlayerPhysicallyAtMarket(market)) return
        // Re-capture after the game finishes updating the submarket cargo for the player's visit.
        runCatching { ProcurementManager.get().recordPlayerVisit(market, requirePhysicalDock = false) }
    }

    override fun reportPlayerClosedMarket(market: MarketAPI?) = Unit

    override fun reportPlayerMarketTransaction(transaction: PlayerMarketTransaction?) = Unit

    companion object {
        private const val serialVersionUID = 1L

        /** Maximum distance beyond the entity's radius that still counts as physical docking (Q03). */
        const val DOCK_EXTRA_RANGE = 600f

        /** Pure boundary check verifying same non-null containing location and docking proximity (Q03). */
        fun isPhysicallyDocked(
            hasPlayerAndEntity: Boolean,
            sameLocation: Boolean,
            distance: Float,
            entityRadius: Float,
            maxExtraRange: Float = DOCK_EXTRA_RANGE,
        ): Boolean {
            if (!hasPlayerAndEntity || !sameLocation || !distance.isFinite() || distance < 0f) return false
            return distance <= entityRadius.coerceAtLeast(0f) + maxExtraRange.coerceAtLeast(0f)
        }

        /** True only when the player fleet is in the same non-null location and close to [market] (Q03). */
        fun isPlayerPhysicallyAtMarket(market: MarketAPI): Boolean {
            val player = Global.getSector()?.playerFleet ?: return false
            val entity = market.primaryEntity ?: return false
            val pLoc = player.containingLocation ?: return false
            val eLoc = entity.containingLocation ?: return false
            val sameLoc = pLoc === eLoc
            val distance = if (sameLoc) Misc.getDistance(player.location, entity.location) else Float.POSITIVE_INFINITY
            return isPhysicallyDocked(
                hasPlayerAndEntity = true,
                sameLocation = sameLoc,
                distance = distance,
                entityRadius = entity.radius,
            )
        }
    }
}
