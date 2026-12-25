package theinvisiblehand.config

import lunalib.lunaSettings.LunaSettings
import lunalib.lunaSettings.LunaSettingsListener
import theinvisiblehand.core.settings.BooleanSetting
import theinvisiblehand.core.settings.ChoiceSetting
import theinvisiblehand.core.settings.DoubleSetting
import theinvisiblehand.core.settings.IdListSetting
import theinvisiblehand.core.settings.IntSetting
import theinvisiblehand.core.settings.SettingDefs
import theinvisiblehand.core.settings.SettingTab
import theinvisiblehand.core.settings.SettingsSnapshot
import theinvisiblehand.core.settings.SettingsSource
import theinvisiblehand.text.Text

/**
 * The only class that touches LunaLib, so the mod loads without it. Do not reference it unless
 * LunaLib is enabled.
 */
internal object LunaBridge {
    private val MOD_ID = ModSettings.MOD_ID

    /**
     * Registers every non-hidden setting with [defaults] as its default value, and calls [onChange]
     * whenever the player saves the LunaLib menu. Returns the source that reads LunaLib's values.
     */
    fun install(defaults: SettingsSnapshot, onChange: () -> Unit): SettingsSource {
        register(defaults)
        if (!LunaSettings.hasSettingsListenerOfClass(Listener::class.java)) {
            LunaSettings.addSettingsListener(Listener(onChange))
        }
        val byPath = SettingDefs.ALL.associateBy { it.path }
        return SettingsSource { path ->
            val def = byPath[path]
            if (def == null || def.tab == SettingTab.HIDDEN) null
            else when (def) {
                is DoubleSetting -> LunaSettings.getDouble(MOD_ID, def.lunaId)
                is IntSetting -> LunaSettings.getInt(MOD_ID, def.lunaId)
                is BooleanSetting -> LunaSettings.getBoolean(MOD_ID, def.lunaId)
                is IdListSetting -> LunaSettings.getString(MOD_ID, def.lunaId)
                is ChoiceSetting -> LunaSettings.getString(MOD_ID, def.lunaId)
            }
        }
    }

    private fun register(defaults: SettingsSnapshot) {
        val creator = LunaSettings.SettingsCreator
        var currentTab: SettingTab? = null
        for (def in SettingDefs.ALL) {
            if (def.tab == SettingTab.HIDDEN) continue
            val tab = Text.get("settings.tab.${def.tab.id}")
            if (def.tab != currentTab) {
                creator.addHeader(MOD_ID, "tih_header_${def.tab.id}", tab, tab)
                currentTab = def.tab
            }
            val name = Text.get("settings.${def.textKey}.name")
            val desc = Text.get("settings.${def.textKey}.desc")
            when (def) {
                is DoubleSetting -> creator.addDouble(MOD_ID, def.lunaId, name, desc, defaults[def], def.min, def.max, tab)
                is IntSetting -> creator.addInt(MOD_ID, def.lunaId, name, desc, defaults[def], def.min, def.max, tab)
                is BooleanSetting -> creator.addBoolean(MOD_ID, def.lunaId, name, desc, defaults[def], tab)
                is IdListSetting -> creator.addString(MOD_ID, def.lunaId, name, desc, defaults[def].joinToString(", "), tab)
                is ChoiceSetting -> creator.addString(MOD_ID, def.lunaId, name, desc, defaults[def], tab)
            }
        }
        creator.refresh(MOD_ID)
    }

    private class Listener(private val onChange: () -> Unit) : LunaSettingsListener {
        override fun settingsChanged(modID: String) {
            if (modID == MOD_ID) onChange()
        }
    }
}
