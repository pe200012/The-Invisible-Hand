package theinvisiblehand.procurement

import theinvisiblehand.core.procurement.Cart
import theinvisiblehand.core.procurement.Delivery

/** An order the player put together in the procurement menu and left without placing it, at [at]. */
internal class ProcurementDraft(
    val at: Long,
    val listing: StockListing?,
    val cart: Cart,
    val allowBlackMarkets: Boolean,
    val delivery: Delivery,
    val storageMarketId: String?,
    /** PortIntelStore version when this draft was captured (M19). */
    val intelVersion: Int = 0,
    /** Live permission digest when this draft was captured (M19). */
    val accessDigest: String = "",
)
