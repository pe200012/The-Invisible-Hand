package theinvisiblehand.game;

import com.fs.starfarer.api.campaign.econ.SubmarketAPI;
import com.fs.starfarer.api.impl.campaign.submarkets.BaseSubmarketPlugin;

final class ShelfAvailability {
    private static boolean legacy;

    // Extended mode scales the plugin's limit before computing the daily restock rate.
    static float multiplier(SubmarketAPI sub, String id) {
        if (legacy) return 1f;
        try {
            return BaseSubmarketPlugin.getCommodityAvailabilityMult(sub.getMarket(), sub, id);
        } catch (NoSuchMethodError e) {
            legacy = true;
            return 1f;
        }
    }
}
