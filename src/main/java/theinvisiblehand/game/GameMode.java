package theinvisiblehand.game;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.SettingsAPI;
import com.fs.starfarer.api.campaign.econ.CommoditySpecAPI;
import com.fs.starfarer.api.util.Misc;
import org.json.JSONArray;
import org.json.JSONException;

/**
 * Bridge over 0.98.5a/Extended Mode APIs and settings keys absent in 0.98a.
 * Only static {@link NoSuchMethodError} facts are cached; runtime mode is never cached.
 */
public final class GameMode {
    static final float DEFAULT_WEAPON_FIGHTER_SELL_MULT = 0.5f;
    static final float DEFAULT_EXT_PERSONNEL_SELL_MULT = 0.1f;
    static final float DEFAULT_RESUPPLY_BASE_COST = 150_000f;

    private static volatile boolean extendedMethodMissing;
    private static volatile boolean sellPriceMultMethodMissing;
    private static volatile boolean corruptionThresholdWarned;
    private static volatile boolean corruptionExponentWarned;

    private GameMode() {}

    /** True only inside a campaign running Extended Mode. Returns false on the title screen without caching. */
    public static boolean isExtended() {
        if (extendedMethodMissing || Global.getSector() == null) return false;
        try {
            return Misc.isExtended();
        } catch (NoSuchMethodError e) {
            extendedMethodMissing = true;
            return false;
        }
    }

    public static String modeName() {
        return isExtended() ? "extended" : "normal";
    }

    /** Calls {@link CommoditySpecAPI#getSellPriceMult()} on 0.98.5a in both normal and extended modes. */
    public static float commoditySellPriceMult(CommoditySpecAPI spec) {
        if (spec == null || sellPriceMultMethodMissing) return 1f;
        try {
            return nonNegativeFiniteOrFallback(spec.getSellPriceMult(), 1f);
        } catch (NoSuchMethodError e) {
            sellPriceMultMethodMissing = true;
            return 1f;
        }
    }

    /** Weapon and fighter LPC sell multiplier: base setting, scaled by the extended multiplier when active. */
    public static float weaponFighterSellPriceMult() {
        SettingsAPI settings = Global.getSettings();
        float base = readPositiveFloat(settings, "shipWeaponSellPriceMult", DEFAULT_WEAPON_FIGHTER_SELL_MULT);
        float ext = isExtended() ? readPositiveFloat(settings, "ext_weaponAndFighterSellPriceMult", 1f) : 1f;
        return resolveWeaponFighterSellPriceMult(base, ext);
    }

    /** Personnel sell multiplier: {@code ext_personnelSellPriceMult} in extended mode, {@code 1f} otherwise. */
    public static float personnelSellPriceMult() {
        if (!isExtended()) return 1f;
        return readPositiveFloat(Global.getSettings(), "ext_personnelSellPriceMult", DEFAULT_EXT_PERSONNEL_SELL_MULT);
    }

    /** Base fleet resupply cost: index 0 of {@code resupplyFleetCostBase} (150k on 0.98a), scaled in extended mode. */
    public static float resupplyBaseCost() {
        SettingsAPI settings = Global.getSettings();
        float base = readFirstPositiveFromArray(settings, "resupplyFleetCostBase", DEFAULT_RESUPPLY_BASE_COST);
        float ext = isExtended() ? readPositiveFloat(settings, "ext_resupplyFleetCostMult", 1f) : 1f;
        return resolveResupplyBaseCost(base, ext);
    }

    /**
     * Reads {@code ext_corruptionThreshold} in Extended Mode only.
     * Returns {@code 0f} (disabling the standalone operating fee) on 0.98a, normal mode or invalid values.
     */
    public static float corruptionThreshold() {
        if (!isExtended()) return 0f;
        float value = readPositiveFloatOrZero(Global.getSettings(), "ext_corruptionThreshold");
        if (value <= 0f && !corruptionThresholdWarned) {
            corruptionThresholdWarned = true;
            Global.getLogger(GameMode.class).warn("ext_corruptionThreshold missing or non-positive; network operating fee disabled.");
        }
        return value;
    }

    /**
     * Reads {@code ext_corruptionExponent} in Extended Mode only.
     * Returns {@code 0f} (disabling the standalone operating fee) on 0.98a, normal mode or invalid values.
     */
    public static float corruptionExponent() {
        if (!isExtended()) return 0f;
        float value = readPositiveFloatOrZero(Global.getSettings(), "ext_corruptionExponent");
        if (value <= 0f && !corruptionExponentWarned) {
            corruptionExponentWarned = true;
            Global.getLogger(GameMode.class).warn("ext_corruptionExponent missing or non-positive; network operating fee disabled.");
        }
        return value;
    }

    /** True only when Extended Mode is active and both corruption curve parameters are positive finite numbers. */
    public static boolean isOperatingFeeActive() {
        return isExtended() && corruptionThreshold() > 0f && corruptionExponent() > 0f;
    }

    static float resolveCorruptionParam(boolean extended, float rawValue) {
        if (!extended) return 0f;
        return Float.isFinite(rawValue) && rawValue > 0f ? rawValue : 0f;
    }

    static float readPositiveFloatOrZero(SettingsAPI settings, String key) {
        if (settings == null) return 0f;
        try {
            return resolveCorruptionParam(true, settings.getFloat(key));
        } catch (RuntimeException e) {
            return 0f;
        }
    }

    static float resolveCommoditySellPriceMult(boolean extended, float rawMult) {
        // Applied in both normal and extended modes on 0.98.5a; parameter retained for explicit callers/tests.
        return nonNegativeFiniteOrFallback(rawMult, 1f);
    }

    static float resolveWeaponFighterSellPriceMult(float base, float extMult) {
        return positiveOrFallback(base, DEFAULT_WEAPON_FIGHTER_SELL_MULT) * positiveOrFallback(extMult, 1f);
    }

    static float resolvePersonnelSellPriceMult(boolean extended, float extMult) {
        if (!extended) return 1f;
        return positiveOrFallback(extMult, DEFAULT_EXT_PERSONNEL_SELL_MULT);
    }

    static float resolveResupplyBaseCost(float base, float extMult) {
        return positiveOrFallback(base, DEFAULT_RESUPPLY_BASE_COST) * positiveOrFallback(extMult, 1f);
    }

    static float readPositiveFloat(SettingsAPI settings, String key, float fallback) {
        if (settings == null) return fallback;
        try {
            return positiveOrFallback(settings.getFloat(key), fallback);
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    static float readFirstPositiveFromArray(SettingsAPI settings, String key, float fallback) {
        if (settings == null) return fallback;
        try {
            JSONArray array = settings.getJSONArray(key);
            if (array == null || array.length() == 0) return fallback;
            return positiveOrFallback((float) array.getDouble(0), fallback);
        } catch (JSONException | RuntimeException e) {
            return fallback;
        }
    }

    private static float positiveOrFallback(float value, float fallback) {
        return Float.isFinite(value) && value > 0f ? value : fallback;
    }

    private static float nonNegativeFiniteOrFallback(float value, float fallback) {
        return Float.isFinite(value) && value >= 0f ? value : fallback;
    }
}
