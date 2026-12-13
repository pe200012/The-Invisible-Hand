package theinvisiblehand.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import theinvisiblehand.core.autotrade.IdleReason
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
        assertEquals(emptyList<String>(), mismatches)

        val missing = SettingDefs.ALL.filter { source.raw(it.path) == null }.map { it.path }
        assertEquals(emptyList<String>(), missing, "settings absent from tih_config.json")
    }

    @Test
    fun `translations cover the same keys with the same placeholders`() {
        assertEquals(english.keys.sorted(), chinese.keys.sorted())
        val placeholder = Regex("%(\\d+)\\$[sd]")
        val mismatched = english.keys.filter { key ->
            placeholder.findAll(english.getValue(key)).map { it.value }.toSet() !=
                placeholder.findAll(chinese.getValue(key)).map { it.value }.toSet()
        }
        assertEquals(emptyList<String>(), mismatched)
    }

    @Test
    fun `every key the code uses exists`() {
        val keyLiteral = Regex("\"((?:activity|command|dispatch|intel|notify|settings)\\.[A-Za-z0-9_.]+|status)\"")
        val used = root.resolve("src/main/kotlin").walk()
            .filter { it.extension == "kt" }
            .flatMap { file -> keyLiteral.findAll(file.readText()).map { it.groupValues[1] } }
            .toSortedSet()
        used += IdleReason.entries.flatMap { listOf("activity.idle.${it.name}", "notify.idle.${it.name}") }
        used += SettingTab.entries.filter { it != SettingTab.HIDDEN }.map { "settings.tab.${it.id}" }
        used += SettingDefs.ALL.filter { it.tab != SettingTab.HIDDEN }.flatMap { listOf("settings.${it.path}.name", "settings.${it.path}.desc") }

        assertEquals(emptyList<String>(), used.filter { it !in english })
    }

    @Test
    fun `strings avoid stray percent signs`() {
        // The game formats text again before display; a bare % would break it.
        val stray = Regex("%(?!\\d+\\$[sd])")
        assertEquals(emptyList<String>(), (english + chinese.mapKeys { "zh:" + it.key }).filter { stray.containsMatchIn(it.value) }.keys.toList())
    }

    @Test
    fun `Chinese CSV overlays match the English rows`() {
        for (path in listOf("data/campaign/rules.csv", "data/campaign/abilities.csv")) {
            val en = csvRows(File(root, path))
            val zh = csvRows(File(root, "localization/zh_CN/$path"))
            assertEquals(en.first(), zh.first(), "$path header")
            val id = en.first().indexOf("id")
            assertEquals(en.map { it[id] }, zh.map { it[id] }, path)
            assertEquals(en.map { it.size }, zh.map { it.size }, path)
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
}
