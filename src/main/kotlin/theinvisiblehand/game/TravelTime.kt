package theinvisiblehand.game

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.CampaignFleetAPI
import com.fs.starfarer.api.campaign.SectorEntityToken
import com.fs.starfarer.api.impl.campaign.fleets.RouteLocationCalculator
import com.fs.starfarer.api.util.Misc
import theinvisiblehand.core.trade.TravelScale

/** Burn-calibrated travel day estimates for a specific fleet. */
object TravelTime {
    fun scale(fleet: CampaignFleetAPI): Float {
        val burn = TravelScale.sustainedBurn(fleet.fleetData.minBurnLevel)
        val speedPerDay = Misc.getSpeedForBurnLevel(burn) * Global.getSector().clock.convertToSeconds(1f)
        return TravelScale.fromSpeedPerDay(speedPerDay)
    }

    fun days(fleet: CampaignFleetAPI, from: SectorEntityToken, to: SectorEntityToken): Float =
        RouteLocationCalculator.getTravelDays(from, to) * scale(fleet)
}
