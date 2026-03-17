package theinvisiblehand.dispatch

internal object LootDispatchSellableCargoRules {
    private val protectedCommodityIds = setOf(
        "alpha_core",
        "beta_core",
        "gamma_core"
    )

    fun isSellableCommodity(commodityId: String): Boolean = commodityId !in protectedCommodityIds

    fun isSellableWeapon(weaponId: String): Boolean = true

    fun isSellableFighter(fighterId: String): Boolean = true

    fun isSellableSpecialItem(specialItemId: String, data: String?): Boolean = false
}
