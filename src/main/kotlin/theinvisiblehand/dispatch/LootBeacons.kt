package theinvisiblehand.dispatch

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.LocationAPI
import com.fs.starfarer.api.campaign.SectorEntityToken
import com.fs.starfarer.api.impl.campaign.ids.Factions
import com.fs.starfarer.api.util.Misc
import theinvisiblehand.text.Text

/**
 * The beacons that hold dispatched cargo until a carrier collects it. A beacon only marks the spot and
 * names its dispatch; the cargo itself is the dispatch's manifest.
 */
object LootBeacons {
    /** The entity type in data/config/custom_entities.json. */
    const val ENTITY_TYPE = "tih_loot_beacon"

    /** Drops a beacon for [recordId] at ([x], [y]) in [location]. */
    fun drop(location: LocationAPI, x: Float, y: Float, recordId: String): SectorEntityToken {
        val beacon = location.addCustomEntity(null, Text.get("dispatch.beacon.name"), ENTITY_TYPE, Factions.PLAYER)
        beacon.setFixedLocation(x, y)
        beacon.memoryWithoutUpdate.set(LootDispatchManager.MEM_DISPATCH_ID, recordId)
        return beacon
    }

    fun byId(id: String?): SectorEntityToken? = id?.let { Global.getSector().getEntityById(it) }

    /** The dispatch [entity] holds cargo for, or null when it is not a loot beacon. */
    fun recordIdOf(entity: SectorEntityToken?): String? {
        if (entity?.customEntityType != ENTITY_TYPE) return null
        return entity.memoryWithoutUpdate.getString(LootDispatchManager.MEM_DISPATCH_ID)
    }

    fun isBeacon(entity: SectorEntityToken?): Boolean = entity?.customEntityType == ENTITY_TYPE

    /** Where [entity] is, for text: the star system's name, or "Hyperspace". */
    fun placeName(entity: SectorEntityToken): String = entity.containingLocation?.nameWithNoType ?: "?"

    /** Fades the beacon out; safe while the player's dialog with it is open. */
    fun remove(beacon: SectorEntityToken) {
        beacon.memoryWithoutUpdate.unset(LootDispatchManager.MEM_DISPATCH_ID)
        Misc.fadeAndExpire(beacon)
    }
}
