package theinvisiblehand.dispatch

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.CampaignFleetAPI
import com.fs.starfarer.api.campaign.CargoAPI
import com.fs.starfarer.api.campaign.PlanetAPI
import com.fs.starfarer.api.campaign.SectorEntityToken
import com.fs.starfarer.api.campaign.SectorEntityToken.VisibilityLevel
import com.fs.starfarer.api.impl.campaign.ids.Commodities
import com.fs.starfarer.api.impl.campaign.ids.Conditions
import com.fs.starfarer.api.util.Misc
import theinvisiblehand.config.ModSettings
import theinvisiblehand.core.dispatch.CacheCost
import theinvisiblehand.core.dispatch.CargoKey
import theinvisiblehand.core.dispatch.CargoKind
import theinvisiblehand.core.dispatch.ManifestLine
import theinvisiblehand.game.CargoRules
import theinvisiblehand.text.Text

/**
 * What building a cache takes: a site, no one watching, and the materials of [CacheCost]. Each check
 * answers with the reason the player reads when it fails.
 */
object CacheRules {
    /** How close to the surface of a planet or an asteroid the fleet must be. */
    private const val PLANET_RANGE = 250f
    private const val ASTEROID_RANGE = 150f

    sealed interface Site {
        /** The cache goes in orbit of [anchor]; with no anchor, the settings let the cargo stay in space. */
        class At(val anchor: SectorEntityToken?) : Site

        class Unavailable(val reason: String) : Site
    }

    private val settings get() = ModSettings.current.dispatch

    /** A suitable planet first, then an asteroid; otherwise why the nearest planet will not do. */
    fun site(fleet: CampaignFleetAPI): Site {
        if (fleet.isInHyperspace || fleet.isInHyperspaceTransition) return Site.Unavailable(Text.get("dispatch.ability.hyperspace"))
        if (!settings.requireCacheSite) return Site.At(null)
        val location = fleet.containingLocation
        val planets = location.planets
            .filter { !it.isStar && surfaceDistance(fleet, it) <= PLANET_RANGE }
            .sortedBy { surfaceDistance(fleet, it) }
        planets.firstOrNull { problem(it) == null }?.let { return Site.At(it) }
        location.asteroids
            .filter { surfaceDistance(fleet, it) <= ASTEROID_RANGE }
            .minByOrNull { surfaceDistance(fleet, it) }
            ?.let { return Site.At(it) }
        planets.firstOrNull()?.let { return Site.Unavailable(problem(it)!!) }
        return Site.Unavailable(Text.get("dispatch.site.noSite"))
    }

    private fun problem(planet: PlanetAPI): String? {
        val market = planet.market
        return when {
            planet.isGasGiant -> Text.format("dispatch.site.gasGiant", planet.name)
            market != null && !market.isPlanetConditionMarketOnly -> Text.format("dispatch.site.colonized", planet.name)
            market != null && (market.hasCondition(Conditions.DECIVILIZED) || market.hasCondition(Conditions.DECIVILIZED_SUBPOP)) ->
                Text.format("dispatch.site.decivilized", planet.name)
            else -> null
        }
    }

    private fun surfaceDistance(fleet: CampaignFleetAPI, entity: SectorEntityToken): Float =
        Misc.getDistance(fleet.location, entity.location) - entity.radius

    /** Why [fleet] is being watched: another faction's fleet in the system has it on its sensors. */
    fun watched(fleet: CampaignFleetAPI): String? {
        if (!settings.requireUnseen) return null
        val watcher = fleet.containingLocation.fleets.firstOrNull {
            it !== fleet && it.isAlive && !it.faction.isPlayerFaction && it.visibilityLevelOfPlayerFleet != VisibilityLevel.NONE
        } ?: return null
        return Text.format("dispatch.site.watched", watcher.nameWithFactionKeepCase)
    }

    /** The commodities a cache uses up, in [CacheCost] order. */
    val MATERIALS = arrayOf(Commodities.HEAVY_MACHINERY, Commodities.METALS, Commodities.SUPPLIES)

    fun quantities(cost: CacheCost): IntArray = intArrayOf(cost.machinery, cost.metals, cost.supplies)

    fun cost(items: Map<CargoKey, Float>): CacheCost = CacheCost.of(CargoRules.load(items).totalSpace, settings)

    fun cost(manifest: Collection<ManifestLine>): CacheCost = CacheCost.of(CargoRules.load(manifest).totalSpace, settings)

    /** A material's name as it reads inside a sentence. */
    private fun materialName(id: String): String = Global.getSector().economy.getCommoditySpec(id)?.lowerCaseName ?: id

    /** [cost] as a list of amounts and commodities. */
    fun describe(cost: CacheCost): String = MATERIALS.zip(quantities(cost).toList())
        .filter { it.second > 0 }
        .joinToString(Text.get("dispatch.site.listSeparator")) { (id, quantity) ->
            Text.format("dispatch.site.amount", quantity, materialName(id))
        }

    /** Why [cargo] cannot pay [cost] once [reserved], the cargo being dispatched, has left it. */
    fun unaffordable(cost: CacheCost, cargo: CargoAPI, reserved: Map<CargoKey, Float> = emptyMap()): String? {
        val short = MATERIALS.zip(quantities(cost).toList()).mapNotNull { (id, needed) ->
            val held = cargo.getCommodityQuantity(id) - (reserved[CargoKey(CargoKind.COMMODITY, id)] ?: 0f)
            val lacking = needed - held
            if (lacking > 0f) Text.format("dispatch.site.amount", Math.round(lacking), materialName(id)) else null
        }
        return if (short.isEmpty()) null else Text.format("dispatch.site.unaffordable", short.joinToString(Text.get("dispatch.site.listSeparator")))
    }

    /** Removes [cost] from [cargo], returning the manifest lines actually removed so callers can roll back on failure. */
    fun consume(cost: CacheCost, cargo: CargoAPI): List<ManifestLine> {
        val removed = ArrayList<ManifestLine>()
        MATERIALS.zip(quantities(cost).toList()).forEach { (id, quantity) ->
            if (quantity <= 0) return@forEach
            val key = CargoKey(CargoKind.COMMODITY, id)
            val actual = CargoRules.removeActual(cargo, key, quantity.toFloat())
            if (actual > 0f) removed += ManifestLine(CargoKind.COMMODITY, id, null, actual)
        }
        cargo.removeEmptyStacks()
        return removed
    }

    /** True when [removed] covers every positive amount required by [cost]. */
    fun covers(cost: CacheCost, removed: Collection<ManifestLine>): Boolean =
        MATERIALS.zip(quantities(cost).toList()).all { (id, needed) ->
            if (needed <= 0) return@all true
            val actual = removed.filter { it.kind == CargoKind.COMMODITY && it.id == id }.sumOf { it.quantity.toDouble() }.toFloat()
            actual + 1e-3f >= needed.toFloat()
        }

    /** Everything that keeps [fleet] from building a cache now, for even the smallest load; empty when nothing does. */
    fun problems(fleet: CampaignFleetAPI): List<String> = listOfNotNull(
        (site(fleet) as? Site.Unavailable)?.reason,
        watched(fleet),
        unaffordable(CacheCost.of(0f, settings), fleet.cargo),
    )
}
