package theinvisiblehand.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.Test
import theinvisiblehand.core.autotrade.IdleReason
import theinvisiblehand.core.procurement.CatalogSort
import theinvisiblehand.core.procurement.CatalogTab
import theinvisiblehand.core.procurement.Shortfall
import theinvisiblehand.core.transfer.TransferShipState
import theinvisiblehand.core.transfer.TransferShortfall
import theinvisiblehand.core.settings.SettingDefs
import theinvisiblehand.core.settings.SettingTab
import theinvisiblehand.core.settings.SettingsSnapshot
import theinvisiblehand.core.settings.SettingsSource
import java.io.File

/** Checks the shipped data files against the code that reads them. */
class DataFilesTest {
    private val root = File(System.getProperty("tih.repoRoot") ?: error("tih.repoRoot not set"))

    /** Starsector JSON allows `#` line comments. */
    private fun loadJson(path: String): JSONObject =
        JSONObject(File(root, path).readLines().filterNot { it.trimStart().startsWith("#") }.joinToString("\n"))

    private fun strings(path: String): Map<String, String> {
        val table = loadJson(path).getJSONObject("tih")
        return table.keySet().associateWith { table.getString(it) }
    }

    private val english by lazy { strings("data/strings/strings.json") }
    private val chinese by lazy { strings("localization/zh_CN/data/strings/strings.json") }

    @Test
    fun `LunaLib finds the mod's author and icon`() {
        val modInfo = loadJson("mod_info.json")
        assertTrue(modInfo.optString("author").isNotBlank(), "mod_info.json has no author")
        val iconPath = loadJson("data/config/LunaSettingsConfig.json")
            .getJSONObject(modInfo.getString("id")).getString("iconPath")
        assertTrue(File(root, iconPath).isFile, "LunaLib icon $iconPath does not exist")
    }

    @Test
    fun `shipped config file holds exactly the defaults`() {
        val json = loadJson("data/config/tih_config.json")
        val source = SettingsSource { path ->
            var node: JSONObject = json
            val parts = path.split('.')
            for (part in parts.dropLast(1)) node = node.optJSONObject(part) ?: return@SettingsSource null
            when (val v = node.opt(parts.last())) {
                is JSONArray -> (0 until v.length()).map { v.getString(it) }
                else -> v
            }
        }
        val fromFile = SettingsSnapshot.resolve(source)
        val mismatches = SettingDefs.ALL.filter { fromFile[it] != it.default }.map { "${it.path}=${fromFile[it]}" }
        assertEquals(emptyList<String>(), mismatches, "data/config/tih_config.json must hold the SettingDefs defaults (path=value in the file)")

        val missing = SettingDefs.ALL.filter { source.raw(it.path) == null }.map { it.path }
        assertEquals(emptyList<String>(), missing, "settings missing from data/config/tih_config.json; add them with their SettingDefs default")
    }

    @Test
    fun `translations cover the same keys with the same placeholders`() {
        assertEquals(emptyList<String>(), (english.keys - chinese.keys).sorted(), "keys missing from localization/zh_CN/data/strings/strings.json")
        assertEquals(emptyList<String>(), (chinese.keys - english.keys).sorted(), "keys only in the Chinese table")
        val placeholder = Regex("%(\\d+)\\$[sd]")
        val mismatched = english.keys.filter { key ->
            placeholder.findAll(english.getValue(key)).map { it.value }.toSet() !=
                placeholder.findAll(chinese.getValue(key)).map { it.value }.toSet()
        }
        assertEquals(emptyList<String>(), mismatched, "English and Chinese texts must use the same %N\$s placeholders")
    }

    @Test
    fun `every key the code uses exists`() {
        val keyLiteral = Regex("\"((?:activity|command|dispatch|intel|notify|proc|report|settings|xfer)\\.[A-Za-z0-9_.]+[A-Za-z0-9_]|status)\"")
        val used = root.resolve("src/main/kotlin").walk()
            .filter { it.extension == "kt" }
            .flatMap { file -> keyLiteral.findAll(file.readText()).map { it.groupValues[1] } }
            .toSortedSet()
        used += IdleReason.entries.flatMap { listOf("activity.idle.${it.name}", "notify.idle.${it.name}") }
        used += SettingTab.entries.filter { it != SettingTab.HIDDEN }.map { "settings.tab.${it.id}" }
        used += CatalogTab.entries.map { "proc.tab.${it.name}" } + CatalogSort.entries.map { "proc.sort.${it.name}" }
        used += Shortfall.entries.flatMap { listOf("proc.shortfall.${it.name}", "proc.notify.short.${it.name}") }
        used += used.filter { it.startsWith("proc.intel.end.") }.map { "$it.desc" }
        used += TransferShortfall.entries.map { "xfer.shortfall.${it.name}" } + TransferShipState.entries.map { "xfer.shipState.${it.name}" }
        used += used.filter { it.startsWith("xfer.intel.end.") }.map { "$it.desc" }
        // Words a search matches besides the game's English names; the game's enums are not on this classpath.
        used += listOf("SMALL", "MEDIUM", "LARGE").map { "proc.weaponSize.$it" }
        used += listOf(
            "BALLISTIC", "ENERGY", "MISSILE", "LAUNCH_BAY", "UNIVERSAL", "HYBRID", "SYNERGY", "COMPOSITE", "BUILT_IN",
            "DECORATIVE", "SYSTEM", "STATION_MODULE",
        ).map { "proc.weaponType.$it" }
        used += listOf("DEFAULT", "FIGHTER", "FRIGATE", "DESTROYER", "CRUISER", "CAPITAL_SHIP").map { "proc.hullSize.$it" }
        used += SettingDefs.ALL.filter { it.tab != SettingTab.HIDDEN }.flatMap { listOf("settings.${it.path}.name", "settings.${it.path}.desc") }

        assertEquals(
            emptyList<String>(), used.filter { it !in english },
            "text keys the code uses (directly, or through SettingDefs, SettingTab and IdleReason) but data/strings/strings.json lacks; add them to both string tables",
        )
    }

    @Test
    fun `strings avoid stray percent signs`() {
        // The game formats text again before display; a bare % would break it.
        val stray = Regex("%(?!\\d+\\$[sd])")
        assertEquals(
            emptyList<String>(), (english + chinese.mapKeys { "zh:" + it.key }).filter { stray.containsMatchIn(it.value) }.keys.toList(),
            "texts with a bare %; write the word instead (percent, 百分之) or use a %N\$s placeholder",
        )
    }

    @Test
    fun `README_CONFIG txt describes every setting`() {
        val file = File(root, "data/config/README_CONFIG.txt")
        val expected = CONFIG_README_HEADER + SettingDefs.ALL.filter { it.tab != SettingTab.HIDDEN }.joinToString("\n\n", postfix = "\n") {
            "${it.path}  (default: ${formatDefault(it.default)})\n  ${english["settings.${it.path}.name"]}: ${english["settings.${it.path}.desc"]}"
        }
        if (file.readText() == expected) return
        // Locally the build keeps the file current; CI fails so a stale file never ships.
        if (System.getenv("CI") == "true") fail<Unit>("data/config/README_CONFIG.txt is out of date; run ./gradlew :core:test and commit it")
        file.writeText(expected)
    }

    private fun formatDefault(value: Any): String = when (value) {
        is Double -> if (value % 1.0 == 0.0) value.toLong().toString() else value.toString()
        is List<*> -> value.joinToString(", ", "[", "]") { "\"$it\"" }
        else -> value.toString()
    }

    @Test
    fun `Chinese CSV overlays match the English rows`() {
        for (path in listOf("data/campaign/rules.csv", "data/campaign/abilities.csv", "data/strings/descriptions.csv")) {
            val en = csvRows(File(root, path))
            val zh = csvRows(File(root, "localization/zh_CN/$path"))
            assertEquals(en.first(), zh.first(), "$path header")
            val id = en.first().indexOf("id")
            assertEquals(en.map { it[id] }, zh.map { it[id] }, "localization/zh_CN/$path must have the same rows, in the same order, as $path")
            assertEquals(en.map { it.size }, zh.map { it.size }, "localization/zh_CN/$path must have the same columns as $path")
        }
    }

    /** Minimal RFC 4180 reader (header row included): quoted fields may contain commas, quotes and newlines. */
    private fun csvRows(file: File): List<List<String>> {
        val rows = ArrayList<List<String>>()
        var row = ArrayList<String>()
        val field = StringBuilder()
        var quoted = false
        val text = file.readText()
        var i = 0
        while (i < text.length) {
            val c = text[i]
            when {
                quoted && c == '"' && i + 1 < text.length && text[i + 1] == '"' -> { field.append('"'); i++ }
                c == '"' -> quoted = !quoted
                !quoted && c == ',' -> { row.add(field.toString()); field.clear() }
                !quoted && c == '\n' -> { row.add(field.toString()); field.clear(); rows.add(row); row = ArrayList() }
                else -> field.append(c)
            }
            i++
        }
        if (field.isNotEmpty() || row.isNotEmpty()) { row.add(field.toString()); rows.add(row) }
        return rows.filter { r -> r.any { it.isNotBlank() } }
    }

    private companion object {
        val CONFIG_README_HEADER = """
            |THE INVISIBLE HAND - CONFIGURATION
            |
            |Settings live in data/config/tih_config.json. If LunaLib is installed, the same settings
            |appear in its in-game menu, and values saved there take precedence over the file.
            |Changes in LunaLib apply immediately; changes to the file apply after restarting the game.
            |
            |
        """.trimMargin()
    }
}
