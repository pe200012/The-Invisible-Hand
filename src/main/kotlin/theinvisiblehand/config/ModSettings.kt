package theinvisiblehand.config

import com.fs.starfarer.api.Global
import org.json.JSONArray
import org.json.JSONObject
import theinvisiblehand.core.settings.SettingsSnapshot
import theinvisiblehand.core.settings.SettingsSource
import theinvisiblehand.core.settings.TIHSettings
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The settings in effect. Values come from LunaLib when it is installed, then from
 * `data/config/tih_config.json`, then from the defaults in [theinvisiblehand.core.settings.SettingDefs].
 * Read [current] at the point of use; it changes when the player edits LunaLib settings.
 */
object ModSettings {
    const val MOD_ID = "the_invisible_hand"
    private const val CONFIG_PATH = "data/config/tih_config.json"
    private val log = Global.getLogger(ModSettings::class.java)

    @Volatile
    var current: TIHSettings = TIHSettings.DEFAULTS
        private set

    private var json: SettingsSource = SettingsSource { null }
    private var luna: SettingsSource? = null
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    fun load() {
        json = readConfigFile()
        if (Global.getSettings().modManager.isModEnabled("lunalib")) {
            try {
                luna = LunaBridge.install(SettingsSnapshot.resolve(json)) { reload() }
            } catch (e: LinkageError) {
                log.error("LunaLib is enabled but its settings API is missing; using $CONFIG_PATH only", e)
            }
        }
        reload()
    }

    /** Runs [listener] after every change, e.g. to drop caches that depend on settings. */
    fun onChange(listener: () -> Unit) {
        listeners += listener
    }

    private fun reload() {
        val sources = listOfNotNull(luna, json).toTypedArray()
        current = TIHSettings.from(SettingsSnapshot.resolve(*sources))
        listeners.forEach { it() }
    }

    private fun readConfigFile(): SettingsSource = try {
        val root = Global.getSettings().getMergedJSONForMod(CONFIG_PATH, MOD_ID)
        SettingsSource { path -> lookup(root, path) }
    } catch (e: Exception) {
        log.warn("Cannot read $CONFIG_PATH; using defaults", e)
        SettingsSource { null }
    }

    /** Follows a dotted path such as `resupply.fuelTarget`; JSON arrays become lists. */
    private fun lookup(root: JSONObject, path: String): Any? {
        var node: JSONObject = root
        val parts = path.split('.')
        for (part in parts.dropLast(1)) {
            node = node.optJSONObject(part) ?: return null
        }
        return when (val value = node.opt(parts.last())) {
            is JSONArray -> (0 until value.length()).map { value.get(it).toString() }
            JSONObject.NULL -> null
            else -> value
        }
    }
}
