package theinvisiblehand.game;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.impl.campaign.submarkets.BaseSubmarketPlugin;
import com.fs.starfarer.api.util.Misc;

public final class BlackMarketTariff {
    private static boolean legacy;

    // BlackMarketPlugin.getTariff assumes the player sneaked in when the trade screen is closed.
    public static float withTransponder(MarketAPI market) {
        if (legacy) return 0f;
        try {
            if (!Misc.isExtended()) return 0f;
        } catch (NoSuchMethodError e) {
            // 0.98a predates extended mode and charges no bribe.
            legacy = true;
            return 0f;
        }
        String key = market.isFreePort() ? "ext_blackMarketTariffSneak" : "ext_blackMarketTariff";
        return Global.getSettings().getFloat(key) * BaseSubmarketPlugin.getMarketTariffMult(market);
    }
}
