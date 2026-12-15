package theinvisiblehand

import com.fs.starfarer.api.BaseModPlugin
import com.fs.starfarer.api.Global
import theinvisiblehand.abilities.LootDispatchAbilityPlugin
import theinvisiblehand.autotrade.AutoTradeIntel
import theinvisiblehand.autotrade.AutoTradeManager
import theinvisiblehand.autotrade.TradeNotifications
import theinvisiblehand.config.ModSettings
import theinvisiblehand.dispatch.LootDispatchCampaignPlugin
import theinvisiblehand.dispatch.LootDispatchIntel
import theinvisiblehand.dispatch.LootDispatchManager
import theinvisiblehand.game.IntelEnding
import theinvisiblehand.game.StarsectorTradeMarkets
import theinvisiblehand.migration.SaveMigrationV1

class InvisibleHandModPlugin : BaseModPlugin() {

    override fun onApplicationLoad() {
        Global.getSettings().loadTexture(TradeNotifications.ICON)
        Global.getSettings().loadTexture(LootDispatchManager.ICON)
        ModSettings.load()
        ModSettings.onChange { StarsectorTradeMarkets.resetCaches() }
    }

    override fun onGameLoad(newGame: Boolean) {
        StarsectorTradeMarkets.resetCaches()
        AutoTradeManager.install()
        LootDispatchManager.install()
        Global.getSector().registerPlugin(LootDispatchCampaignPlugin())
        IntelEnding.resume(AutoTradeIntel::class.java)
        IntelEnding.resume(LootDispatchIntel::class.java)
        SaveMigrationV1.run()
        grantLootDispatchAbility()
    }

    private fun grantLootDispatchAbility() {
        val sector = Global.getSector()
        val player = sector.playerFleet ?: return
        if (player.getAbility(LootDispatchAbilityPlugin.ABILITY_ID) == null) player.addAbility(LootDispatchAbilityPlugin.ABILITY_ID)
        if (!sector.characterData.abilities.contains(LootDispatchAbilityPlugin.ABILITY_ID)) {
            sector.characterData.addAbility(LootDispatchAbilityPlugin.ABILITY_ID)
        }
    }
}
