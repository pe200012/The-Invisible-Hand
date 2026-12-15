package theinvisiblehand.dispatch

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.AsteroidAPI
import com.fs.starfarer.api.campaign.LocationAPI
import com.fs.starfarer.api.campaign.PlanetAPI
import com.fs.starfarer.api.campaign.SectorEntityToken
import com.fs.starfarer.api.impl.campaign.ids.Factions
import com.fs.starfarer.api.util.Misc
import org.lwjgl.util.vector.Vector2f
import theinvisiblehand.text.Text

/**
 * Where dispatched cargo waits for a carrier: a cache the player builds at a planet or an asteroid, or a drop
 * a carrier leaves where it is. Either only marks the spot and names its dispatch; the cargo itself is the
 * dispatch's manifest.
 */
object CargoSites {
    /** Entity types in data/config/custom_entities.json. */
    const val CACHE = "tih_cargo_cache"
    const val DROP = "tih_cargo_drop"

    /**
     * Keeps the asteroid a cache orbits in the save; the game regenerates unmarked field and belt asteroids on
     * load. Never unset: another cache may orbit the same asteroid.
     */
    private const val MEM_ANCHOR = "\$tih_cache_anchor"

    private const val ORBIT_GAP = 30f
    private const val ORBIT_DAYS = 40f

    /** Builds a cache for [recordId] in orbit of [anchor], a planet or an asteroid, on the side facing [from]. */
    fun buildCache(anchor: SectorEntityToken, from: Vector2f, recordId: String): SectorEntityToken {
        val cache = anchor.containingLocation.addCustomEntity(null, Text.get("dispatch.site.cacheName"), CACHE, Factions.PLAYER)
        if (anchor is AsteroidAPI) anchor.memoryWithoutUpdate.set(MEM_ANCHOR, true)
        val angle = Misc.getAngleInDegrees(anchor.location, from)
        cache.setCircularOrbitPointingDown(anchor, angle, anchor.radius + ORBIT_GAP, ORBIT_DAYS)
        cache.memoryWithoutUpdate.set(LootDispatchManager.MEM_DISPATCH_ID, recordId)
        return cache
    }

    /** Leaves a drop for [recordId] at ([x], [y]) in [location]. */
    fun drop(location: LocationAPI, x: Float, y: Float, recordId: String): SectorEntityToken {
        val drop = location.addCustomEntity(null, Text.get("dispatch.site.dropName"), DROP, Factions.PLAYER)
        drop.setFixedLocation(x, y)
        drop.memoryWithoutUpdate.set(LootDispatchManager.MEM_DISPATCH_ID, recordId)
        return drop
    }

    fun byId(id: String?): SectorEntityToken? = id?.let { Global.getSector().getEntityById(it) }

    fun isSite(entity: SectorEntityToken?): Boolean = entity?.customEntityType == CACHE || entity?.customEntityType == DROP

    /** The dispatch [entity] holds cargo for, or null when it is not a cache or a drop. */
    fun recordIdOf(entity: SectorEntityToken?): String? {
        if (!isSite(entity)) return null
        return entity!!.memoryWithoutUpdate.getString(LootDispatchManager.MEM_DISPATCH_ID)
    }

    /** Where [entity] is, for text: a cache by its planet or asteroid, as is a planet or an asteroid itself; anything else by its star system. */
    fun where(entity: SectorEntityToken): String {
        val system = systemName(entity)
        return when (val anchor = if (entity.customEntityType == CACHE) entity.orbitFocus else entity) {
            is PlanetAPI -> Text.format("dispatch.site.wherePlanet", anchor.name, system)
            is AsteroidAPI -> Text.format("dispatch.site.whereAsteroid", system)
            else -> Text.format("dispatch.site.whereSpace", system)
        }
    }

    /** The star system [entity] is in, or "Hyperspace". */
    fun systemName(entity: SectorEntityToken): String = entity.containingLocation?.nameWithNoType ?: "?"

    /** Fades [site] out; safe while the player's dialog with it is open. */
    fun remove(site: SectorEntityToken) {
        site.memoryWithoutUpdate.unset(LootDispatchManager.MEM_DISPATCH_ID)
        Misc.fadeAndExpire(site)
    }
}
