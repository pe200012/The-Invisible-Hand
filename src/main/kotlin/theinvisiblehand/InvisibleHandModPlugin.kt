package theinvisiblehand

import com.fs.starfarer.api.BaseModPlugin
import com.fs.starfarer.api.Global
import theinvisiblehand.abilities.LootDispatchAbilityPlugin
import theinvisiblehand.dispatch.LootDispatchManager
import theinvisiblehand.dispatch.LootDispatchNotificationFormatter

class InvisibleHandModPlugin : BaseModPlugin() {

    companion object {
        const val ICON_PATH = "graphics/icons/trade.png"
    }

    override fun onApplicationLoad() {
        Global.getSettings().loadTexture(ICON_PATH)
        Global.getSettings().loadTexture(LootDispatchNotificationFormatter.ICON_PATH)
        TIHConfig.loadConfig()
        if (Global.getSettings().modManager.isModEnabled("lunalib")) {
            TIHLunaConfig.initializeAndLoad()
        }
    }

    override fun onGameLoad(newGame: Boolean) {
        ensureLootDispatchAbility()

        // Reset ephemeral planning-queue state so upgraded saves don't keep stale/incompatible queue data.
        TIHTradeCoordinator.get().resetPlanningRuntimeState()

        // Re-attach TradeFleetScript to any fleets that were trading when saved
        for (location in Global.getSector().allLocations) {
            for (fleet in location.fleets) {
                if (fleet.memoryWithoutUpdate.getBoolean(TradeFleetScript.MEM_KEY_TRADING)) {
                    // Check that the script isn't already attached (shouldn't be after load, but just in case)
                    val alreadyAttached = fleet.scripts.any { it is TradeFleetScript }
                    if (!alreadyAttached) {
                        fleet.addScript(TradeFleetScript(fleet))
                    }
                }
            }
        }

        // Restore active loot-dispatch fleets/scripts after save-load.
        LootDispatchManager.restoreAfterLoad()
    }

    private fun ensureLootDispatchAbility() {
        val sector = Global.getSector()
        val playerFleet = sector.playerFleet ?: return

        if (playerFleet.getAbility(LootDispatchAbilityPlugin.ABILITY_ID) == null) {
            playerFleet.addAbility(LootDispatchAbilityPlugin.ABILITY_ID)
        }

        val characterData = sector.characterData
        if (!characterData.abilities.contains(LootDispatchAbilityPlugin.ABILITY_ID)) {
            characterData.addAbility(LootDispatchAbilityPlugin.ABILITY_ID)
        }
    }
}
