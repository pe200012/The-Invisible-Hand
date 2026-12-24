package theinvisiblehand

import com.fs.starfarer.api.BaseModPlugin
import com.fs.starfarer.api.Global
import theinvisiblehand.abilities.LootDispatchAbilityPlugin
import theinvisiblehand.autotrade.AutoTradeIntel
import theinvisiblehand.autotrade.AutoTradeManager
import theinvisiblehand.autotrade.TradeNotifications
import theinvisiblehand.autotrade.TradeReport
import theinvisiblehand.config.ModSettings
import theinvisiblehand.dispatch.LootDispatchCampaignPlugin
import theinvisiblehand.dispatch.LootDispatchIntel
import theinvisiblehand.dispatch.LootDispatchManager
import theinvisiblehand.game.CombatReconciler
import theinvisiblehand.game.Economy
import theinvisiblehand.game.IntelEnding
import theinvisiblehand.game.NexBridge
import theinvisiblehand.game.StarsectorTradeMarkets
import theinvisiblehand.migration.SaveMigrationV1
import theinvisiblehand.procurement.PortVisitListener
import theinvisiblehand.procurement.ProcurementIntel
import theinvisiblehand.procurement.ProcurementManager
import theinvisiblehand.transfer.TransferIntel
import theinvisiblehand.transfer.TransferManager

class InvisibleHandModPlugin : BaseModPlugin() {

    override fun onApplicationLoad() {
        Global.getSettings().loadTexture(TradeNotifications.ICON)
        Global.getSettings().loadTexture(LootDispatchManager.ICON)
        ModSettings.load()
        ModSettings.onChange {
            StarsectorTradeMarkets.resetCaches()
            if (Global.getSector() != null) AutoTradeManager.get().onSettingsChanged()
        }
    }

    override fun onGameLoad(newGame: Boolean) {
        Economy.load()
        StarsectorTradeMarkets.resetCaches()
        AutoTradeManager.install()
        LootDispatchManager.install()
        ProcurementManager.install()
        TransferManager.install()
        CombatReconciler.install()
        Global.getSector().registerPlugin(LootDispatchCampaignPlugin())
        IntelEnding.resume(AutoTradeIntel::class.java)
        IntelEnding.resume(LootDispatchIntel::class.java)
        IntelEnding.resume(ProcurementIntel::class.java)
        IntelEnding.resume(TransferIntel::class.java)
        SaveMigrationV1.run()
        AutoTradeManager.get().migrateLegacyLotsIfNeeded()
        NexBridge.migrateLegacyTaskTokens(
            assignEpoch = { AutoTradeManager.get().nextEpoch() },
            autoTradeAgents = AutoTradeManager.get().allAgents(),
            dispatchRecords = LootDispatchManager.get().activeCarrierRecords(),
            procurementOrders = ProcurementManager.get().allOrders(),
            transferOrders = TransferManager.get().allOrders(),
        )
        NexBridge.repairWaitOrbitsOnLoad(ModSettings.current.behavior.taskTimeLimitDays)
        AutoTradeManager.get().ensureOperatingFeeStartPeriod(newGame)
        TradeReport.recomputeOperatingFee()
        CombatReconciler.get().ensureListenersOnLoad()
        if (!Global.getSector().listenerManager.hasListenerOfClass(PortVisitListener::class.java)) {
            Global.getSector().listenerManager.addListener(PortVisitListener())
        }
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
