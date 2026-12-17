package theinvisiblehand.transfer

import theinvisiblehand.core.dispatch.CargoKey
import theinvisiblehand.core.transfer.TransferDestination

/** What the player picked in the transfer menu and left without placing it. */
internal class TransferDraft(
    val sourceId: String?,
    val goods: Map<CargoKey, Float>,
    val shipIds: List<String>,
    val destination: TransferDestination?,
    val destinationMarketId: String?,
) {
    val isEmpty: Boolean get() = sourceId == null && goods.isEmpty() && shipIds.isEmpty() && destination == null
}
