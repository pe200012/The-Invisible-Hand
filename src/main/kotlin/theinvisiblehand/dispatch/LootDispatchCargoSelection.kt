package theinvisiblehand.dispatch

import kotlin.math.min

internal sealed interface LootDispatchCargoKey {
    data class Commodity(val commodityId: String) : LootDispatchCargoKey
    data class Weapon(val weaponId: String) : LootDispatchCargoKey
    data class Fighter(val fighterId: String) : LootDispatchCargoKey
    data class Special(val specialItemId: String, val data: String?) : LootDispatchCargoKey
}

internal data class LootDispatchCargoSelectionSpec(
    val quantitiesByKey: Map<LootDispatchCargoKey, Float>
) {
    fun isEmpty(): Boolean = quantitiesByKey.isEmpty()

    fun selectedQuantityFor(key: LootDispatchCargoKey, availableQuantity: Float): Float {
        val selected = quantitiesByKey[key] ?: return 0f
        if (selected <= 0f || availableQuantity <= 0f) {
            return 0f
        }
        return min(selected, availableQuantity)
    }
}
