package com.fs.starfarer.api.impl.campaign.submarkets;

import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.campaign.econ.SubmarketAPI;

public class BaseSubmarketPlugin {
    public static native float getMarketTariffMult(MarketAPI market);
    public static native float getCommodityAvailabilityMult(MarketAPI market, SubmarketAPI submarket, String id);
}
