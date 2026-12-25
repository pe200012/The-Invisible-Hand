package theinvisiblehand.core.settings

/** Where a setting appears in the LunaLib menu. [HIDDEN] settings are JSON-only. */
enum class SettingTab(val id: String) {
    GENERAL("general"),
    NOTIFICATIONS("notifications"),
    DISPATCH("dispatch"),
    PROCUREMENT("procurement"),
    ADVANCED("advanced"),
    HIDDEN("hidden"),
}

/**
 * One configurable value.
 *
 * [path] is the dotted location in `data/config/tih_config.json`. [lunaId] is the LunaLib field ID;
 * the v1 IDs are kept so values players saved in LunaLib survive the upgrade.
 * [textKey] names the `tih_settings` entries `<textKey>.name` and `<textKey>.desc` in strings.json.
 */
sealed class SettingDef<T : Any>(
    val path: String,
    val default: T,
    val tab: SettingTab,
    val lunaId: String,
) {
    val textKey: String get() = path

    /** Clamps or otherwise repairs a raw value. */
    abstract fun normalize(raw: T): T

    /** Converts a value read from JSON or LunaLib, or returns null when the type does not fit. */
    abstract fun coerce(raw: Any?): T?

    override fun toString(): String = path
}

class DoubleSetting(
    path: String,
    default: Double,
    val min: Double,
    val max: Double,
    tab: SettingTab,
    lunaId: String = defaultLunaId(path),
) : SettingDef<Double>(path, default, tab, lunaId) {
    init {
        require(default in min..max) { "$path default $default outside [$min, $max]" }
    }

    override fun normalize(raw: Double): Double = if (raw.isNaN()) default else raw.coerceIn(min, max)

    override fun coerce(raw: Any?): Double? = when (raw) {
        is Number -> raw.toDouble()
        is String -> raw.trim().toDoubleOrNull()
        else -> null
    }
}

class IntSetting(
    path: String,
    default: Int,
    val min: Int,
    val max: Int,
    tab: SettingTab,
    lunaId: String = defaultLunaId(path),
) : SettingDef<Int>(path, default, tab, lunaId) {
    init {
        require(default in min..max) { "$path default $default outside [$min, $max]" }
    }

    override fun normalize(raw: Int): Int = raw.coerceIn(min, max)

    override fun coerce(raw: Any?): Int? = when (raw) {
        is Number -> raw.toDouble().takeIf { !it.isNaN() }?.let { Math.round(it).toInt() }
        is String -> raw.trim().toDoubleOrNull()?.let { Math.round(it).toInt() }
        else -> null
    }
}

class BooleanSetting(
    path: String,
    default: Boolean,
    tab: SettingTab,
    lunaId: String = defaultLunaId(path),
) : SettingDef<Boolean>(path, default, tab, lunaId) {
    override fun normalize(raw: Boolean): Boolean = raw

    override fun coerce(raw: Any?): Boolean? = when (raw) {
        is Boolean -> raw
        is String -> raw.trim().lowercase().toBooleanStrictOrNull()
        else -> null
    }
}

/** A list of IDs. LunaLib shows it as one comma-separated string. */
class IdListSetting(
    path: String,
    default: List<String>,
    tab: SettingTab,
    lunaId: String = defaultLunaId(path),
) : SettingDef<List<String>>(path, default, tab, lunaId) {
    override fun normalize(raw: List<String>): List<String> =
        raw.map { it.trim() }.filter { it.isNotEmpty() }.distinct()

    override fun coerce(raw: Any?): List<String>? = when (raw) {
        is String -> raw.split(',')
        is Iterable<*> -> raw.mapNotNull { it?.toString() }
        is Array<*> -> raw.mapNotNull { it?.toString() }
        else -> null
    }
}

/** A string constrained to a fixed lowercase set of [choices] (also accepts boolean true/false when on/off exist). */
class ChoiceSetting(
    path: String,
    default: String,
    val choices: List<String>,
    tab: SettingTab,
    lunaId: String = defaultLunaId(path),
) : SettingDef<String>(path, default.lowercase(), tab, lunaId) {
    init {
        require(default.lowercase() in choices) { "$path default '$default' not in $choices" }
    }

    override fun normalize(raw: String): String {
        val norm = raw.trim().lowercase()
        return if (norm in choices) norm else default
    }

    override fun coerce(raw: Any?): String? = when (raw) {
        is String -> raw.trim().lowercase().takeIf { it in choices }
        is Boolean -> (if (raw) "on" else "off").takeIf { it in choices }
        else -> null
    }
}

private fun defaultLunaId(path: String): String = "tih_" + path.substringAfterLast('.')

/** Raw values keyed by [SettingDef.path], e.g. a parsed JSON file. Missing keys mean "use the default". */
fun interface SettingsSource {
    fun raw(path: String): Any?
}

/** An immutable, validated set of values for every definition in [SettingDefs.ALL]. */
class SettingsSnapshot private constructor(private val values: Map<SettingDef<*>, Any>) {

    @Suppress("UNCHECKED_CAST")
    operator fun <T : Any> get(def: SettingDef<T>): T = values[def] as T

    companion object {
        val DEFAULTS: SettingsSnapshot = SettingsSnapshot(SettingDefs.ALL.associateWith { it.default })

        /**
         * Builds a snapshot by consulting [sources] in order; the first source that has a usable value wins.
         * Values that have the wrong type fall through to the next source and finally to the default.
         */
        fun resolve(vararg sources: SettingsSource): SettingsSnapshot {
            val resolved = LinkedHashMap<SettingDef<*>, Any>()
            for (def in SettingDefs.ALL) {
                resolved[def] = resolveOne(def, sources)
            }
            return SettingsSnapshot(resolved)
        }

        private fun <T : Any> resolveOne(def: SettingDef<T>, sources: Array<out SettingsSource>): T {
            for (source in sources) {
                val value = def.coerce(source.raw(def.path)) ?: continue
                return def.normalize(value)
            }
            return def.default
        }
    }
}
