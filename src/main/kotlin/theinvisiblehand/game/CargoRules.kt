package theinvisiblehand.game

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.CargoAPI
import com.fs.starfarer.api.campaign.CargoStackAPI
import com.fs.starfarer.api.campaign.SpecialItemData
import theinvisiblehand.config.ModSettings
import theinvisiblehand.core.dispatch.CargoKey
import theinvisiblehand.core.dispatch.CargoKind
import theinvisiblehand.core.dispatch.CargoRoom
import theinvisiblehand.core.dispatch.ManifestLine

/** Cargo helpers shared by auto-trade and loot dispatch. */
object CargoRules {
    /**
     * Cargo a trade fleet may sell or store before trading. Excludes fuel, personnel, special items,
     * protected commodities (AI cores by default), non-economic items (such as Domain-grade Parts and
     * survey data), meta items and nontradeable commodities. Supplies remain eligible because task
     * groups consume none.
     */
    fun isLooseCommodity(stack: CargoStackAPI): Boolean {
        val spec = stack.resourceIfResource
        return isLooseCommoditySpec(
            isCommodity = stack.isCommodityStack,
            isFuel = stack.isFuelStack,
            isPersonnel = stack.isPersonnelStack,
            isSpecial = stack.isSpecialStack,
            size = stack.size,
            commodityId = stack.commodityId,
            isMeta = spec?.isMeta ?: true,
            isNonEcon = spec?.isNonEcon ?: true,
            isNonTradeable = spec?.hasTag("nontradeable") ?: true,
            isAiCore = spec?.hasTag("ai_core") ?: false,
            protectedCommodities = ModSettings.current.dispatch.protectedCommodities,
        )
    }

    internal fun isLooseCommoditySpec(
        isCommodity: Boolean,
        isFuel: Boolean,
        isPersonnel: Boolean,
        isSpecial: Boolean,
        size: Float,
        commodityId: String?,
        isMeta: Boolean,
        isNonEcon: Boolean,
        isNonTradeable: Boolean,
        isAiCore: Boolean,
        protectedCommodities: Set<String>,
    ): Boolean =
        isCommodity &&
            !isFuel &&
            !isPersonnel &&
            !isSpecial &&
            size > 0f &&
            commodityId != null &&
            commodityId !in protectedCommodities &&
            !isMeta &&
            !isNonEcon &&
            !isNonTradeable &&
            !isAiCore

    fun isItem(stack: CargoStackAPI): Boolean = stack.isWeaponStack || stack.isFighterWingStack || stack.isSpecialStack

    fun hasLooseCargo(cargo: CargoAPI): Boolean = cargo.stacksCopy.any { isLooseCommodity(it) || isItem(it) }

    /** Moves weapons, fighter LPCs and special items from [from] to [to], verifying both removal and insertion. */
    fun moveItems(from: CargoAPI, to: CargoAPI) {
        for (stack in from.stacksCopy) {
            if (!isItem(stack)) continue
            val before = from.getQuantity(stack.type, stack.data)
            val requested = minOf(stack.size, before)
            if (requested <= 0f) continue
            from.removeItems(stack.type, stack.data, requested)
            val removed = (before - from.getQuantity(stack.type, stack.data)).coerceAtLeast(0f)
            if (removed <= 0f) continue
            val added = try {
                addRawActual(to, stack.type, stack.data, removed)
            } catch (t: Throwable) {
                from.addItems(stack.type, stack.data, removed)
                throw t
            }
            val short = removed - added
            if (short > MOVE_EPSILON) {
                from.addItems(stack.type, stack.data, short)
            }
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

    /** Removes up to [quantity] of [key] and returns how much was actually removed. */
    fun removeActual(cargo: CargoAPI, key: CargoKey, quantity: Float): Float {
        if (!quantity.isFinite() || quantity <= 0f) return 0f
        val type = itemType(key.kind)
        val data = itemData(key)
        val before = cargo.getQuantity(type, data)
        val requested = minOf(quantity, before)
        if (requested <= 0f) return 0f
        cargo.removeItems(type, data, requested)
        val after = cargo.getQuantity(type, data)
        return (before - after).coerceAtLeast(0f)
    }

    /** Adds [quantity] of raw `(type, data)` and returns the actual positive increase measured on [cargo]. */
    fun addRawActual(cargo: CargoAPI, type: CargoAPI.CargoItemType, data: Any, quantity: Float): Float {
        if (!quantity.isFinite() || quantity <= 0f) return 0f
        val before = cargo.getQuantity(type, data)
        cargo.addItems(type, data, quantity)
        val after = cargo.getQuantity(type, data)
        return (after - before).coerceAtLeast(0f)
    }

    /** Adds [quantity] of [key] and returns the actual positive increase measured on [cargo]. */
    fun addActual(cargo: CargoAPI, key: CargoKey, quantity: Float): Float =
        addRawActual(cargo, itemType(key.kind), itemData(key), quantity)

    /**
     * Moves up to [quantity] of [key], verifying both source removal and destination insertion.
     * Any shortfall or exception on destination insertion restores the unmoved portion back to [from].
     */
    fun move(from: CargoAPI, to: CargoAPI, key: CargoKey, quantity: Float): Float {
        val removed = removeActual(from, key, quantity)
        if (removed <= 0f) return 0f
        val type = itemType(key.kind)
        val data = itemData(key)
        val added = try {
            addRawActual(to, type, data, removed)
        } catch (t: Throwable) {
            from.addItems(type, data, removed)
            throw t
        }
        val short = removed - added
        if (short > MOVE_EPSILON) {
            from.addItems(type, data, short)
        }
        return minOf(added, removed)
    }

    private const val MOVE_EPSILON = 1e-3f

    fun moveManifest(manifest: Collection<ManifestLine>, from: CargoAPI, to: CargoAPI) {
        for (line in manifest) {
            line.quantity = (line.quantity - move(from, to, line.key, line.quantity)).coerceAtLeast(0f)
        }
        from.removeEmptyStacks()
    }

    /** Removes up to the given quantities from [cargo] and returns what was actually removed, as manifest lines. */
    fun take(cargo: CargoAPI, items: Map<CargoKey, Float>): MutableList<ManifestLine> {
        val lines = ArrayList<ManifestLine>()
        for ((key, wanted) in items) {
            val removed = removeActual(cargo, key, wanted)
            if (removed <= 0f) continue
            lines += ManifestLine(key.kind, key.id, key.data, removed)
        }
        cargo.removeEmptyStacks()
        return lines
    }

    /** Adds every manifest line to [cargo]. */
    fun put(manifest: Collection<ManifestLine>, cargo: CargoAPI) {
        for (line in manifest) {
            if (line.quantity.isFinite() && line.quantity > 0f) cargo.addItems(itemType(line.kind), itemData(line.key), line.quantity)
        }
    }

    /** Removes the manifest from [cargo]; each line keeps only the amount actually removed. */
    fun takeManifest(manifest: MutableList<ManifestLine>, cargo: CargoAPI) {
        for (line in manifest) {
            line.quantity = removeActual(cargo, line.key, line.quantity)
        }
        manifest.removeAll { it.quantity <= 0f }
        cargo.removeEmptyStacks()
    }

    /** How much of each kind of goods [cargo] holds. */
    fun quantities(cargo: CargoAPI): Map<CargoKey, Float> {
        val out = LinkedHashMap<CargoKey, Float>()
        for (stack in cargo.stacksCopy) {
            val key = keyOf(stack) ?: continue
            out.merge(key, stack.size) { a, b -> a + b }
        }
        return out
    }

    /** The room [items] take up. */
    fun load(items: Map<CargoKey, Float>): CargoRoom {
        val cargo = Global.getFactory().createCargo(true)
        for ((key, quantity) in items) {
            if (quantity > 0f) cargo.addItems(itemType(key.kind), itemData(key), quantity)
        }
        return CargoRoom(cargo.spaceUsed, cargo.fuel, cargo.totalPersonnel.toFloat())
    }

    fun load(manifest: Collection<ManifestLine>): CargoRoom = load(manifest.associate { it.key to it.quantity })

    /** The room left in [cargo]. */
    fun room(cargo: CargoAPI): CargoRoom = CargoRoom(
        cargo = cargo.spaceLeft.coerceAtLeast(0f),
        fuel = (cargo.maxFuel - cargo.fuel).coerceAtLeast(0f),
        personnel = (cargo.maxPersonnel - cargo.totalPersonnel).coerceAtLeast(0f),
    )
}
