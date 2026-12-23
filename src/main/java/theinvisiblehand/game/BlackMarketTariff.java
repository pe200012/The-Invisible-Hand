package theinvisiblehand.game;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.impl.campaign.submarkets.BaseSubmarketPlugin;

public final class BlackMarketTariff {
    // BlackMarketPlugin.getTariff assumes the player sneaked in when the trade screen is closed.
    public static float withTransponder(MarketAPI market) {
        if (!GameMode.isExtended()) return 0f;
        String key = market.isFreePort() ? "ext_blackMarketTariffSneak" : "ext_blackMarketTariff";
        return Global.getSettings().getFloat(key) * BaseSubmarketPlugin.getMarketTariffMult(market);
    }
}
