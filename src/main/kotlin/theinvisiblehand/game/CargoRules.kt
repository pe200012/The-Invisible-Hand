package theinvisiblehand.game

import com.fs.starfarer.api.campaign.CargoAPI
import com.fs.starfarer.api.campaign.CargoStackAPI
import com.fs.starfarer.api.campaign.SpecialItemData
import theinvisiblehand.core.dispatch.CargoKey
import theinvisiblehand.core.dispatch.CargoKind
import theinvisiblehand.core.dispatch.ManifestLine

/** Cargo helpers shared by auto-trade and loot dispatch. */
object CargoRules {
    /** A commodity a trade fleet sells before trading: not supplies, fuel or personnel, which the fleet needs. */
    fun isLooseCommodity(stack: CargoStackAPI): Boolean =
        stack.isCommodityStack && !stack.isSupplyStack && !stack.isFuelStack && !stack.isPersonnelStack && stack.size > 0f

    fun isItem(stack: CargoStackAPI): Boolean = stack.isWeaponStack || stack.isFighterWingStack || stack.isSpecialStack

    fun hasLooseCargo(cargo: CargoAPI): Boolean = cargo.stacksCopy.any { isLooseCommodity(it) || isItem(it) }

    /** Moves weapons, fighter LPCs and special items from [from] to [to]. */
    fun moveItems(from: CargoAPI, to: CargoAPI) {
        for (stack in from.stacksCopy) {
            if (!isItem(stack)) continue
            to.addItems(stack.type, stack.data, stack.size)
            from.removeItems(stack.type, stack.data, stack.size)
        }
    }

    fun keyOf(stack: CargoStackAPI): CargoKey? = when {
        stack.isCommodityStack -> stack.commodityId?.let { CargoKey(CargoKind.COMMODITY, it) }
        stack.isWeaponStack -> (stack.data as? String)?.let { CargoKey(CargoKind.WEAPON, it) }
        stack.isFighterWingStack -> (stack.data as? String)?.let { CargoKey(CargoKind.FIGHTER, it) }
        stack.isSpecialStack -> stack.specialDataIfSpecial?.let { CargoKey(CargoKind.SPECIAL, it.id, it.data) }
        else -> null
    }

    fun itemType(kind: CargoKind): CargoAPI.CargoItemType = when (kind) {
        CargoKind.COMMODITY -> CargoAPI.CargoItemType.RESOURCES
        CargoKind.WEAPON -> CargoAPI.CargoItemType.WEAPONS
        CargoKind.FIGHTER -> CargoAPI.CargoItemType.FIGHTER_CHIP
        CargoKind.SPECIAL -> CargoAPI.CargoItemType.SPECIAL
    }

    fun itemData(key: CargoKey): Any = if (key.kind == CargoKind.SPECIAL) SpecialItemData(key.id, key.data) else key.id

    fun quantity(cargo: CargoAPI, key: CargoKey): Float = cargo.getQuantity(itemType(key.kind), itemData(key))

    /** Moves up to [quantity] of [key]; returns how much moved. */
    fun move(from: CargoAPI, to: CargoAPI, key: CargoKey, quantity: Float): Float {
        val amount = minOf(quantity, quantity(from, key))
        if (amount <= 0f) return 0f
        val type = itemType(key.kind)
        val data = itemData(key)
        from.removeItems(type, data, amount)
        to.addItems(type, data, amount)
        return amount
    }

    fun moveManifest(manifest: Collection<ManifestLine>, from: CargoAPI, to: CargoAPI) {
        for (line in manifest) {
            line.quantity -= move(from, to, line.key, line.quantity)
        }
        from.removeEmptyStacks()
    }
}
