package theinvisiblehand.core.dispatch

import java.io.Serializable
import kotlin.math.min

enum class CargoKind { COMMODITY, WEAPON, FIGHTER, SPECIAL }

/** Identifies a cargo stack: a commodity ID, weapon ID, fighter wing ID, or special item ID plus its data. */
data class CargoKey(val kind: CargoKind, val id: String, val data: String? = null) : Serializable {
    companion object {
        private const val serialVersionUID = 1L
    }
}

/** How much of each stack the player chose in the cargo picker. */
class CargoSelection(quantities: Map<CargoKey, Float>) {
    val quantities: Map<CargoKey, Float> = quantities.filterValues { it > 0f }

    fun isEmpty(): Boolean = quantities.isEmpty()

    /** The selected amount of [key], limited to what is [available]. */
    fun quantityFor(key: CargoKey, available: Float): Float {
        val selected = quantities[key] ?: return 0f
        if (available <= 0f) return 0f
        return min(selected, available)
    }
}

/** Cargo, fuel and personnel space: what a carrier has free, or what a load takes up. */
data class CargoRoom(val cargo: Float, val fuel: Float, val personnel: Float) {
    /** Total volume across all three holds, used to size a cache. */
    val totalSpace: Float get() = cargo + fuel + personnel

    /** True when [load] fits in this much room. */
    fun holds(load: CargoRoom): Boolean =
        load.cargo <= cargo + EPSILON && load.fuel <= fuel + EPSILON && load.personnel <= personnel + EPSILON

    private companion object {
        const val EPSILON = 0.01f
    }
}

/**
 * Which stacks a dispatch fleet may take. A sale never takes special items or protected commodities
 * (AI cores by default); storing takes anything, because nothing is sold.
 */
class DispatchRules(private val protectedCommodities: Set<String>) {
    fun allows(key: CargoKey, mode: DispatchMode): Boolean = when (mode) {
        DispatchMode.STORE -> true
        DispatchMode.SELL -> when (key.kind) {
            CargoKind.COMMODITY -> key.id !in protectedCommodities
            CargoKind.WEAPON, CargoKind.FIGHTER -> true
            CargoKind.SPECIAL -> false
        }
    }
}

/**
 * One stack handed to a dispatch fleet. The manifest is the authority on what the fleet carries for the
 * player: only these items are sold or handed back, never cargo the fleet spawned with. Persisted.
 */
class ManifestLine(
    val kind: CargoKind,
    val id: String,
    val data: String?,
    var quantity: Float,
) : Serializable {
    val key: CargoKey get() = CargoKey(kind, id, data)

    companion object {
        private const val serialVersionUID = 1L
    }
}

/** A single name when every sold stack has the same one, otherwise null (shown as "mixed goods"). */
fun singleGoodsName(names: Collection<String>): String? =
    names.map { it.trim() }.filter { it.isNotEmpty() }.distinct().singleOrNull()
