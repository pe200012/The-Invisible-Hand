package theinvisiblehand.dispatch

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LootDispatchSellableCargoRulesTest {
    @Test
    fun `ordinary commodities remain dispatchable`() {
        assertTrue(LootDispatchSellableCargoRules.isSellableCommodity("ore"))
        assertTrue(LootDispatchSellableCargoRules.isSellableCommodity("organics"))
        assertTrue(LootDispatchSellableCargoRules.isSellableCommodity("volatiles"))
        assertTrue(LootDispatchSellableCargoRules.isSellableCommodity("supplies"))
        assertTrue(LootDispatchSellableCargoRules.isSellableCommodity("fuel"))
    }

    @Test
    fun `ai cores are protected from dispatch`() {
        assertFalse(LootDispatchSellableCargoRules.isSellableCommodity("alpha_core"))
        assertFalse(LootDispatchSellableCargoRules.isSellableCommodity("beta_core"))
        assertFalse(LootDispatchSellableCargoRules.isSellableCommodity("gamma_core"))
    }

    @Test
    fun `weapons and fighters remain dispatchable`() {
        assertTrue(LootDispatchSellableCargoRules.isSellableWeapon("lightdualmg"))
        assertTrue(LootDispatchSellableCargoRules.isSellableFighter("broadsword_wing"))
    }

    @Test
    fun `special items remain protected from dispatch`() {
        assertFalse(LootDispatchSellableCargoRules.isSellableSpecialItem("package_bp", null))
        assertFalse(LootDispatchSellableCargoRules.isSellableSpecialItem("some_other_special", "payload"))
    }
}
