package theinvisiblehand.procurement

import com.fs.starfarer.api.campaign.PlayerMarketTransaction
import com.fs.starfarer.api.campaign.econ.MarketAPI
import com.fs.starfarer.api.campaign.listeners.ColonyInteractionListener
import java.io.Serializable

/**
 * Lightweight, entity-free listener capturing rare-item channel snapshots when the player physically
 * opens a market while docked. Remote estimates and background scans never trigger this listener.
 * Saved by the sector's listener manager: never rename or move this class.
 */
class PortVisitListener : ColonyInteractionListener, Serializable {

    override fun reportPlayerOpenedMarket(market: MarketAPI?) {
        if (market == null) return
        // Capture whatever is currently on the shelves without forcing a stock refresh.
        runCatching { ProcurementManager.get().recordPlayerVisit(market) }
    }

    override fun reportPlayerOpenedMarketAndCargoUpdated(market: MarketAPI?) {
        if (market == null) return
        // Re-capture after the game finishes updating the submarket cargo for the player's visit.
        runCatching { ProcurementManager.get().recordPlayerVisit(market) }
    }

    override fun reportPlayerClosedMarket(market: MarketAPI?) = Unit

    override fun reportPlayerMarketTransaction(transaction: PlayerMarketTransaction?) = Unit

    companion object {
        private const val serialVersionUID = 1L
    }
}
