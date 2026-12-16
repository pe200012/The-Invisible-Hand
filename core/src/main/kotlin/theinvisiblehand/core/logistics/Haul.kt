package theinvisiblehand.core.logistics

import theinvisiblehand.core.dispatch.CargoKey
import theinvisiblehand.core.dispatch.ManifestLine
import kotlin.math.hypot

/**
 * What a task group carries for the player on a procurement or transfer order: goods in its holds, ships
 * it tows, the towing fuel owed for them, and where it all went. Each order keeps these as its own fields,
 * so saves store them under the order's field names.
 */
interface Haul {
    val id: String
    val fleetId: String

    /** Goods aboard the task group for the player. */
    var manifest: MutableList<ManifestLine>

    /** Fleet member IDs of the ships towed for the player; the game layer holds the ships under [id]. */
    var towedShipIds: MutableList<String>

    /** Fuel the towed ships have used so far; charged when they are delivered. */
    var towFuel: Float

    /** Credits charged for [towFuel]. */
    var towFeePaid: Float

    /** The task group's last position in hyperspace, in light-years; [towFuel] grows with the distance from it. */
    var lastHyperX: Float
    var lastHyperY: Float
    var trackingHyper: Boolean

    /** Units and ships the player took from the group in person. */
    var handedUnits: Int
    var handedShips: Int

    /** Units and ships put into a storage, and the market's name, kept for the ended order. */
    var storedUnits: Int
    var storedShips: Int
    var storedAtName: String?

    /** Fuel the towed ships use per light-year. */
    fun towedFuelPerLy(): Float

    fun manifestUnits(): Int = manifest.sumOf { it.quantity.toDouble() }.toInt()

    fun hasGoodsAboard(): Boolean = manifest.any { it.quantity > 0f } || towedShipIds.isNotEmpty()

    /** Adds [quantity] of [key] to the manifest. */
    fun loadGoods(key: CargoKey, quantity: Float) {
        if (quantity <= 0f) return
        val aboard = manifest.firstOrNull { it.key == key }
        if (aboard != null) aboard.quantity += quantity else manifest += ManifestLine(key.kind, key.id, key.data, quantity)
    }

    /**
     * Adds the fuel the towed ships burn flying to ([x], [y]), in light-years, from the last position seen.
     * As for the player's own fleet, only hyperspace counts: [inHyperspace] false stops the count until the
     * group is back in hyperspace.
     */
    fun trackTow(inHyperspace: Boolean, x: Float, y: Float) {
        if (!inHyperspace || towedShipIds.isEmpty()) {
            trackingHyper = false
            return
        }
        if (trackingHyper) towFuel += hypot(x - lastHyperX, y - lastHyperY) * towedFuelPerLy()
        lastHyperX = x
        lastHyperY = y
        trackingHyper = true
    }
}
