package theinvisiblehand

import com.fs.starfarer.api.campaign.SubmarketPlugin.PlayerEconomyImpactMode
import com.fs.starfarer.api.impl.campaign.submarkets.BlackMarketPlugin
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import theinvisiblehand.game.StarsectorTradeMarkets

class BuyImpactTest {
    @Test
    fun `a black market can opt into shortages from purchases`() {
        val vanilla = BlackMarketPlugin()
        val both = object : BlackMarketPlugin() {
            override fun getPlayerEconomyImpactMode() = PlayerEconomyImpactMode.BOTH
        }
        assertFalse(StarsectorTradeMarkets.countsPurchases(vanilla))
        assertTrue(StarsectorTradeMarkets.countsPurchases(both))
    }
}
