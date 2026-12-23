package theinvisiblehand.game

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.SettingsAPI
import com.fs.starfarer.api.campaign.CargoStackAPI
import com.fs.starfarer.api.campaign.SubmarketPlugin
import com.fs.starfarer.api.campaign.SubmarketPlugin.TransferAction
import com.fs.starfarer.api.campaign.econ.CommoditySpecAPI
import com.fs.starfarer.api.campaign.econ.MarketAPI
import com.fs.starfarer.api.campaign.econ.SubmarketAPI
import com.fs.starfarer.api.impl.campaign.ids.Submarkets
import org.json.JSONArray
import org.json.JSONException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import theinvisiblehand.core.dispatch.CargoKey
import theinvisiblehand.core.dispatch.CargoKind
import theinvisiblehand.dispatch.DispatchPricing
import theinvisiblehand.procurement.Stock
import java.lang.reflect.Proxy

class W0FixesTest {

    // --- GameMode bridge & fallbacks -----------------------------------------------------------

    @Test
    fun `GameMode resolves sell multipliers and resupply cost with safe fallbacks`() {
        assertFalse(GameMode.isExtended())
        assertEquals("normal", GameMode.modeName())

        // parts sellPriceMult applies in both normal and extended modes
        assertEquals(0.025f, GameMode.resolveCommoditySellPriceMult(false, 0.025f), 1e-6f)
        assertEquals(0.025f, GameMode.resolveCommoditySellPriceMult(true, 0.025f), 1e-6f)
        assertEquals(0f, GameMode.resolveCommoditySellPriceMult(true, 0f), 1e-6f)
        assertEquals(1f, GameMode.resolveCommoditySellPriceMult(false, -1f), 1e-6f)
        assertEquals(1f, GameMode.resolveCommoditySellPriceMult(false, Float.NaN), 1e-6f)
        assertEquals(1f, GameMode.resolveCommoditySellPriceMult(false, Float.POSITIVE_INFINITY), 1e-6f)

        // weapon / fighter LPC sell multiplier: 0.5 normal, 0.75 extended
        assertEquals(0.5f, GameMode.resolveWeaponFighterSellPriceMult(0.5f, 1f), 1e-6f)
        assertEquals(0.75f, GameMode.resolveWeaponFighterSellPriceMult(0.5f, 1.5f), 1e-6f)
        assertEquals(0.5f, GameMode.resolveWeaponFighterSellPriceMult(0f, -2f), 1e-6f)

        // personnel sell multiplier: 1.0 normal, 0.1 extended
        assertEquals(1f, GameMode.resolvePersonnelSellPriceMult(false, 0.1f), 1e-6f)
        assertEquals(0.1f, GameMode.resolvePersonnelSellPriceMult(true, 0.1f), 1e-6f)
        assertEquals(0.1f, GameMode.resolvePersonnelSellPriceMult(true, Float.NaN), 1e-6f)

        // resupply base cost: 150k fallback, scaled in extended mode
        assertEquals(150_000f, GameMode.resolveResupplyBaseCost(150_000f, 1f), 1e-3f)
        assertEquals(225_000f, GameMode.resolveResupplyBaseCost(150_000f, 1.5f), 1e-3f)
        assertEquals(150_000f, GameMode.resolveResupplyBaseCost(0f, -1f), 1e-3f)
    }

    @Test
    fun `GameMode safely handles missing settings keys and arrays`() {
        val missingSettings = stub<SettingsAPI> { method, _ ->
            when (method) {
                "getFloat" -> throw RuntimeException("missing key")
                "getJSONArray" -> throw JSONException("missing array")
                else -> error(method)
            }
        }
        assertEquals(0.5f, GameMode.readPositiveFloat(missingSettings, "shipWeaponSellPriceMult", 0.5f), 1e-6f)
        assertEquals(1f, GameMode.readPositiveFloat(missingSettings, "ext_weaponAndFighterSellPriceMult", 1f), 1e-6f)
        assertEquals(150_000f, GameMode.readFirstPositiveFromArray(missingSettings, "resupplyFleetCostBase", 150_000f), 1e-3f)

        val emptyArraySettings = stub<SettingsAPI> { method, _ ->
            when (method) {
                "getJSONArray" -> JSONArray()
                else -> error(method)
            }
        }
        assertEquals(150_000f, GameMode.readFirstPositiveFromArray(emptyArraySettings, "resupplyFleetCostBase", 150_000f), 1e-3f)

        val rc10Settings = stub<SettingsAPI> { method, args ->
            when (method) {
                "getJSONArray" -> if (args?.get(0) == "resupplyFleetCostBase") JSONArray("[150000, 300000, 725000]") else throw JSONException("unknown")
                "getFloat" -> when (args?.get(0)) {
                    "shipWeaponSellPriceMult" -> 0.5f
                    "ext_weaponAndFighterSellPriceMult" -> 1.5f
                    "ext_personnelSellPriceMult" -> 0.1f
                    "ext_resupplyFleetCostMult" -> 1.5f
                    else -> 0f
                }
                else -> error(method)
            }
        }
        assertEquals(150_000f, GameMode.readFirstPositiveFromArray(rc10Settings, "resupplyFleetCostBase", 1f), 1e-3f)
        assertEquals(0.75f, GameMode.resolveWeaponFighterSellPriceMult(
            GameMode.readPositiveFloat(rc10Settings, "shipWeaponSellPriceMult", 0.5f),
            GameMode.readPositiveFloat(rc10Settings, "ext_weaponAndFighterSellPriceMult", 1f),
        ), 1e-6f)
    }

    @Test
    fun `GameMode commoditySellPriceMult uses live API on 0_98_5a and falls back to 1f on 0_98a`() {
        val prev = Global.getSettings()
        val settingsStub = stub<SettingsAPI> { method, _ ->
            when (method) {
                "getFloat" -> 1f
                "getBoolean" -> false
                "optBoolean" -> false
                "getInt" -> 1
                else -> null
            }
        }
        Global.setSettings(settingsStub)
        try {
            val partsSpec = stub<CommoditySpecAPI> { method, _ ->
                when (method) {
                    "getSellPriceMult" -> 0.025f
                    else -> error(method)
                }
            }
            val hasMethodOnClasspath = try {
                CommoditySpecAPI::class.java.getMethod("getSellPriceMult")
                true
            } catch (_: NoSuchMethodException) {
                false
            }
            val expected = if (hasMethodOnClasspath) 0.025f else 1f
            assertEquals(expected, GameMode.commoditySellPriceMult(partsSpec), 1e-6f)
            assertEquals(1f, GameMode.commoditySellPriceMult(null), 1e-6f)
        } finally {
            Global.setSettings(prev)
        }
    }

    // --- Pricing formulas (40x parts fix, weapons/LPC, personnel) ------------------------------

    @Test
    fun `sell value formulas fix 40x parts and apply weapon, fighter and personnel multipliers`() {
        val afterTariff = 0.7f // 30% open market tariff
        // parts: demandPrice=10000, sellPriceMult=0.025 -> 175 instead of 7000 (40x fix)
        val buggyParts = DispatchPricing.computeCommoditySaleValue(10_000f, 1f, 1f, afterTariff)
        val fixedParts = DispatchPricing.computeCommoditySaleValue(10_000f, 0.025f, 1f, afterTariff)
        assertEquals(7_000f, buggyParts, 1e-3f)
        assertEquals(175f, fixedParts, 1e-3f)
        assertEquals(40f, buggyParts / fixedParts, 1e-4f)

        // personnel: demandPrice=100, normal=70, extended=7
        assertEquals(70f, DispatchPricing.computeCommoditySaleValue(100f, 1f, 1f, afterTariff), 1e-3f)
        assertEquals(7f, DispatchPricing.computeCommoditySaleValue(100f, 1f, 0.1f, afterTariff), 1e-3f)

        // weapons & fighter LPC: baseValue=10000, normal=3500 (0.5x), extended=5250 (0.75x)
        assertEquals(3_500f, DispatchPricing.computeItemSaleValue(10_000f, 1f, 0.5f, afterTariff), 1e-3f)
        assertEquals(5_250f, DispatchPricing.computeItemSaleValue(10_000f, 1f, 0.75f, afterTariff), 1e-3f)
        assertEquals(0f, DispatchPricing.computeItemSaleValue(10_000f, 0f, 0.75f, afterTariff), 1e-3f)
    }

    @Test
    fun `moved-quantity repricing charges only what actually moved`() {
        val held = 10f
        val moved = 7f
        val heldValue = DispatchPricing.computeItemSaleValue(1_000f, held, 0.5f, 0.7f)
        val movedValue = DispatchPricing.computeItemSaleValue(1_000f, moved, 0.5f, 0.7f)
        assertEquals(3_500f, heldValue, 1e-3f)
        assertEquals(2_450f, movedValue, 1e-3f)
    }

    // --- Cross-system arrival check (C5-1) -----------------------------------------------------

    @Test
    fun `isSameLocationArrival rejects cross-system same coordinates and invalid states`() {
        // Same coordinates in different star systems must return false
        assertFalse(
            StarsectorTradeFleet.isSameLocationArrival(
                hasContainer = true, sameContainer = false, fleetActive = true,
                targetExpired = false, inTransition = false, inBattle = false,
                distance = 0f, arrival = 300f,
            ),
        )
        // Missing container must return false
        assertFalse(
            StarsectorTradeFleet.isSameLocationArrival(
                hasContainer = false, sameContainer = true, fleetActive = true,
                targetExpired = false, inTransition = false, inBattle = false,
                distance = 0f, arrival = 300f,
            ),
        )
        // Hyperspace transition must return false
        assertFalse(
            StarsectorTradeFleet.isSameLocationArrival(
                hasContainer = true, sameContainer = true, fleetActive = true,
                targetExpired = false, inTransition = true, inBattle = false,
                distance = 50f, arrival = 300f,
            ),
        )
        // Active battle must return false
        assertFalse(
            StarsectorTradeFleet.isSameLocationArrival(
                hasContainer = true, sameContainer = true, fleetActive = true,
                targetExpired = false, inTransition = false, inBattle = true,
                distance = 50f, arrival = 300f,
            ),
        )
        // Expired target or inactive fleet must return false
        assertFalse(
            StarsectorTradeFleet.isSameLocationArrival(
                hasContainer = true, sameContainer = true, fleetActive = true,
                targetExpired = true, inTransition = false, inBattle = false,
                distance = 50f, arrival = 300f,
            ),
        )
        assertFalse(
            StarsectorTradeFleet.isSameLocationArrival(
                hasContainer = true, sameContainer = true, fleetActive = false,
                targetExpired = false, inTransition = false, inBattle = false,
                distance = 50f, arrival = 300f,
            ),
        )
        // Valid same-container arrival within 3x arrival distance succeeds; outside fails
        assertTrue(
            StarsectorTradeFleet.isSameLocationArrival(
                hasContainer = true, sameContainer = true, fleetActive = true,
                targetExpired = false, inTransition = false, inBattle = false,
                distance = 899f, arrival = 300f,
            ),
        )
        assertFalse(
            StarsectorTradeFleet.isSameLocationArrival(
                hasContainer = true, sameContainer = true, fleetActive = true,
                targetExpired = false, inTransition = false, inBattle = false,
                distance = 900f, arrival = 300f,
            ),
        )
    }

    // --- Military submarket CargoStackAPI overload & black market isEnabled (C5-2) -------------

    @Test
    fun `Stock mayBuy always uses CargoStackAPI overload even for commodity stacks`() {
        val calls = ArrayList<Class<*>>()
        val plugin = stub<SubmarketPlugin> { method, args ->
            when (method) {
                "isIllegalOnSubmarket" -> {
                    calls += args!![0]!!.javaClass
                    val first = args[0]
                    if (first is String) false else true // simulate military stack-only restriction
                }
                else -> error(method)
            }
        }
        val sub = stub<SubmarketAPI> { method, _ ->
            when (method) {
                "getPlugin" -> plugin
                else -> error(method)
            }
        }
        val commodityStack = stub<CargoStackAPI> { method, _ ->
            when (method) {
                "isCommodityStack" -> true
                "getCommodityId" -> "hand_weapons"
                else -> error(method)
            }
        }
        assertFalse(Stock.mayBuy(sub, commodityStack))
        assertEquals(1, calls.size)
        assertTrue(CargoStackAPI::class.java.isAssignableFrom(calls.single()))
    }

    @Test
    fun `Stock isSubmarketAllowed respects isEnabled for black markets`() {
        assertFalse(
            Stock.isSubmarketAllowed(
                isHidden = false, isFreeTransfer = false, isBlackMarketPlugin = true,
                isOtherBlackMarket = true, isOpenOrMilitary = false, allowBlackMarkets = true,
                isEnabled = { false },
            ),
        )
        assertTrue(
            Stock.isSubmarketAllowed(
                isHidden = false, isFreeTransfer = false, isBlackMarketPlugin = true,
                isOtherBlackMarket = true, isOpenOrMilitary = false, allowBlackMarkets = true,
                isEnabled = { true },
            ),
        )
        assertFalse(
            Stock.isSubmarketAllowed(
                isHidden = false, isFreeTransfer = false, isBlackMarketPlugin = true,
                isOtherBlackMarket = true, isOpenOrMilitary = false, allowBlackMarkets = false,
                isEnabled = { true },
            ),
        )
        assertFalse(
            Stock.isSubmarketAllowed(
                isHidden = true, isFreeTransfer = false, isBlackMarketPlugin = false,
                isOtherBlackMarket = false, isOpenOrMilitary = true, allowBlackMarkets = true,
                isEnabled = { true },
            ),
        )
        assertFalse(
            Stock.isSubmarketAllowed(
                isHidden = false, isFreeTransfer = true, isBlackMarketPlugin = false,
                isOtherBlackMarket = false, isOpenOrMilitary = true, allowBlackMarkets = true,
                isEnabled = { true },
            ),
        )
    }

    // --- Open-market PLAYER_SELL legality check (C5-3) -----------------------------------------

    @Test
    fun `DispatchPricing canSellOnOpenMarket rejects illegal stacks and non-open markets`() {
        val stack = stub<CargoStackAPI> { method, _ ->
            when (method) {
                "isNull" -> false
                else -> error(method)
            }
        }
        val illegalPlugin = stub<SubmarketPlugin> { method, args ->
            when (method) {
                "isHidden" -> false
                "isFreeTransfer" -> false
                "isIllegalOnSubmarket" -> {
                    assertEquals(TransferAction.PLAYER_SELL, args!![1])
                    assertTrue(args[0] is CargoStackAPI)
                    true
                }
                else -> error(method)
            }
        }
        val legalPlugin = stub<SubmarketPlugin> { method, args ->
            when (method) {
                "isHidden" -> false
                "isFreeTransfer" -> false
                "isIllegalOnSubmarket" -> {
                    assertEquals(TransferAction.PLAYER_SELL, args!![1])
                    false
                }
                else -> error(method)
            }
        }
        val illegalMarket = marketWithOpen(illegalPlugin)
        val legalMarket = marketWithOpen(legalPlugin)
        val noOpenMarket = stub<MarketAPI> { method, _ ->
            when (method) {
                "getSubmarket" -> null
                else -> error(method)
            }
        }
        val weaponKey = CargoKey(CargoKind.WEAPON, "vulcan")
        val specialKey = CargoKey(CargoKind.SPECIAL, "modspec", "hardened_shields")

        assertFalse(DispatchPricing.canSellOnOpenMarket(illegalMarket, weaponKey, stack))
        assertEquals(0f, DispatchPricing.saleValue(illegalMarket, weaponKey, 1f, stack), 1e-6f)
        assertTrue(DispatchPricing.canSellOnOpenMarket(legalMarket, weaponKey, stack))
        assertFalse(DispatchPricing.canSellOnOpenMarket(noOpenMarket, weaponKey, stack))
        assertFalse(DispatchPricing.canSellOnOpenMarket(legalMarket, specialKey, stack))
    }

    // --- Local authorized storage & loose commodity rules (C5-4) -------------------------------

    @Test
    fun `localAuthorizedStorage never allows unauthorized or remote storage`() {
        assertNull(StarsectorTradeMarkets.localAuthorizedStorage(hasStorage = true, playerHasAccess = false, sameLocation = true))
        assertNull(StarsectorTradeMarkets.localAuthorizedStorage(hasStorage = false, playerHasAccess = true, sameLocation = true))
        assertNull(StarsectorTradeMarkets.localAuthorizedStorage(hasStorage = true, playerHasAccess = true, sameLocation = false))
        assertNotNull(StarsectorTradeMarkets.localAuthorizedStorage(hasStorage = true, playerHasAccess = true, sameLocation = true))
    }

    @Test
    fun `isLooseCommoditySpec excludes protected, non-econ, AI cores, fuel, personnel and special items`() {
        val protected = setOf("alpha_core", "beta_core", "gamma_core")
        // Normal economic commodity (e.g. food, supplies) allowed
        assertTrue(
            CargoRules.isLooseCommoditySpec(
                isCommodity = true, isFuel = false, isPersonnel = false, isSpecial = false,
                size = 10f, commodityId = "food", isMeta = false, isNonEcon = false,
                isNonTradeable = false, isAiCore = false, protectedCommodities = protected,
            ),
        )
        assertTrue(
            CargoRules.isLooseCommoditySpec(
                isCommodity = true, isFuel = false, isPersonnel = false, isSpecial = false,
                size = 5f, commodityId = "supplies", isMeta = false, isNonEcon = false,
                isNonTradeable = false, isAiCore = false, protectedCommodities = protected,
            ),
        )
        // parts (nonecon) excluded
        assertFalse(
            CargoRules.isLooseCommoditySpec(
                isCommodity = true, isFuel = false, isPersonnel = false, isSpecial = false,
                size = 1f, commodityId = "parts", isMeta = false, isNonEcon = true,
                isNonTradeable = false, isAiCore = false, protectedCommodities = protected,
            ),
        )
        // AI core (both protected and ai_core tag) excluded
        assertFalse(
            CargoRules.isLooseCommoditySpec(
                isCommodity = true, isFuel = false, isPersonnel = false, isSpecial = false,
                size = 1f, commodityId = "alpha_core", isMeta = false, isNonEcon = true,
                isNonTradeable = false, isAiCore = true, protectedCommodities = protected,
            ),
        )
        assertFalse(
            CargoRules.isLooseCommoditySpec(
                isCommodity = true, isFuel = false, isPersonnel = false, isSpecial = false,
                size = 1f, commodityId = "omega_core", isMeta = false, isNonEcon = false,
                isNonTradeable = false, isAiCore = true, protectedCommodities = protected,
            ),
        )
        // Custom protected commodity excluded
        assertFalse(
            CargoRules.isLooseCommoditySpec(
                isCommodity = true, isFuel = false, isPersonnel = false, isSpecial = false,
                size = 10f, commodityId = "food", isMeta = false, isNonEcon = false,
                isNonTradeable = false, isAiCore = false, protectedCommodities = setOf("food"),
            ),
        )
        // Fuel, personnel, special, meta, nontradeable, zero size excluded
        assertFalse(
            CargoRules.isLooseCommoditySpec(
                isCommodity = true, isFuel = true, isPersonnel = false, isSpecial = false,
                size = 10f, commodityId = "fuel", isMeta = false, isNonEcon = false,
                isNonTradeable = false, isAiCore = false, protectedCommodities = protected,
            ),
        )
        assertFalse(
            CargoRules.isLooseCommoditySpec(
                isCommodity = true, isFuel = false, isPersonnel = true, isSpecial = false,
                size = 10f, commodityId = "crew", isMeta = false, isNonEcon = false,
                isNonTradeable = false, isAiCore = false, protectedCommodities = protected,
            ),
        )
        assertFalse(
            CargoRules.isLooseCommoditySpec(
                isCommodity = true, isFuel = false, isPersonnel = false, isSpecial = true,
                size = 1f, commodityId = "modspec", isMeta = false, isNonEcon = false,
                isNonTradeable = false, isAiCore = false, protectedCommodities = protected,
            ),
        )
        assertFalse(
            CargoRules.isLooseCommoditySpec(
                isCommodity = true, isFuel = false, isPersonnel = false, isSpecial = false,
                size = 10f, commodityId = "x", isMeta = true, isNonEcon = false,
                isNonTradeable = false, isAiCore = false, protectedCommodities = protected,
            ),
        )
        assertFalse(
            CargoRules.isLooseCommoditySpec(
                isCommodity = true, isFuel = false, isPersonnel = false, isSpecial = false,
                size = 10f, commodityId = "x", isMeta = false, isNonEcon = false,
                isNonTradeable = true, isAiCore = false, protectedCommodities = protected,
            ),
        )
        assertFalse(
            CargoRules.isLooseCommoditySpec(
                isCommodity = true, isFuel = false, isPersonnel = false, isSpecial = false,
                size = 0f, commodityId = "food", isMeta = false, isNonEcon = false,
                isNonTradeable = false, isAiCore = false, protectedCommodities = protected,
            ),
        )
    }

    private fun marketWithOpen(plugin: SubmarketPlugin): MarketAPI {
        val openSub = stub<SubmarketAPI> { method, _ ->
            when (method) {
                "getPlugin" -> plugin
                else -> error(method)
            }
        }
        return stub { method, args ->
            when (method) {
                "getSubmarket" -> if (args?.get(0) == Submarkets.SUBMARKET_OPEN) openSub else null
                else -> error(method)
            }
        }
    }

    private inline fun <reified T> stub(crossinline answer: (String, Array<out Any?>?) -> Any?): T =
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(T::class.java)) { _, method, args -> answer(method.name, args) } as T
}
