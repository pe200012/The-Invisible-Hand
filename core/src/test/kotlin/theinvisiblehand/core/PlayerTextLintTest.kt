package theinvisiblehand.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Player-facing text must come from the string tables, or the Chinese build shows English. In the game
 * layer, a string literal that reads like prose is allowed only inside a log call or an exception.
 */
class PlayerTextLintTest {
    private val root = File(System.getProperty("tih.repoRoot") ?: error("tih.repoRoot not set"))

    @Test
    fun `game-layer code takes player-facing text from the string tables`() {
        val violations = root.resolve("src/main/kotlin").walk().filter { it.extension == "kt" }.flatMap { file ->
            literals(file.readText())
                .filter { (text, calls) -> PROSE.containsMatchIn(text) && calls.none { it in DEVELOPER_TEXT_CALLS } }
                .map { (text, _) -> "${file.relativeTo(root)}: \"$text\"" }
        }.toList()
        assertEquals(
            emptyList<String>(), violations,
            "player-facing text belongs in data/strings/strings.json (and the Chinese table), read through Text",
        )
    }

    @Test
    fun `the lint skips comments and char literals and reads templates and raw strings`() {
        val src = """
            // "commented out prose"
            /* "block /* nested */ prose" */
            log.info("Fleet ${'$'}{fleet.name} stopped for good")
            panel.addPara("Hello there captain", 3f)
            val c = '"'
            panel.addPara(Text.format("key.id", "${'$'}{a("inner text here")}"))
            val raw = ${"\"\"\""}raw prose here${"\"\"\""}
        """.trimIndent()
        val found = literals(src).filter { PROSE.containsMatchIn(it.first) }
        assertEquals(
            listOf(
                "Fleet \u0000 stopped for good" to listOf("info"),
                "Hello there captain" to listOf("addPara"),
                "inner text here" to listOf("addPara", "format", "a"),
                "raw prose here" to emptyList(),
            ),
            found,
        )
    }

    /** String literals with template expressions blanked out, each with the names of the calls around it. */
    private fun literals(src: String): List<Pair<String, List<String>>> {
        val out = ArrayList<Pair<String, List<String>>>()
        val calls = ArrayList<String?>()
        var lastIdentifier: String? = null
        var i = 0

        fun readString(raw: Boolean) {
            val text = StringBuilder()
            i += if (raw) 3 else 1
            while (i < src.length) {
                when {
                    raw && src.startsWith("\"\"\"", i) -> { i += 3; break }
                    !raw && src[i] == '"' -> { i++; break }
                    !raw && src[i] == '\\' -> { text.append(src[i + 1]); i += 2 }
                    src.startsWith("\${", i) -> {
                        text.append('\u0000')
                        i += 2
                        var depth = 1
                        while (i < src.length && depth > 0) {
                            when {
                                src[i] == '{' -> { depth++; i++ }
                                src[i] == '}' -> { depth--; i++ }
                                src[i] == '"' -> readString(src.startsWith("\"\"\"", i))
                                src[i] == '(' -> { calls += lastIdentifier; lastIdentifier = null; i++ }
                                src[i] == ')' -> { calls.removeLastOrNull(); i++ }
                                src[i].isJavaIdentifierStart() -> {
                                    val start = i
                                    while (i < src.length && src[i].isJavaIdentifierPart()) i++
                                    lastIdentifier = src.substring(start, i)
                                }
                                else -> i++
                            }
                        }
                    }
                    else -> { text.append(src[i]); i++ }
                }
            }
            out += text.toString() to calls.filterNotNull()
        }

        while (i < src.length) {
            val c = src[i]
            when {
                src.startsWith("//", i) -> while (i < src.length && src[i] != '\n') i++
                src.startsWith("/*", i) -> {
                    var depth = 0
                    while (i < src.length) {
                        if (src.startsWith("/*", i)) { depth++; i += 2 }
                        else if (src.startsWith("*/", i)) { depth--; i += 2; if (depth == 0) break }
                        else i++
                    }
                }
                src.startsWith("\"\"\"", i) -> readString(raw = true)
                c == '"' -> readString(raw = false)
                c == '\'' -> { i++; while (i < src.length && src[i] != '\'') i += if (src[i] == '\\') 2 else 1; i++ }
                c == '`' -> { i++; while (i < src.length && src[i] != '`') i++; i++ }
                c == '(' -> { calls += lastIdentifier; lastIdentifier = null; i++ }
                c == ')' -> { calls.removeLastOrNull(); i++ }
                c.isJavaIdentifierStart() -> {
                    val start = i
                    while (i < src.length && src[i].isJavaIdentifierPart()) i++
                    lastIdentifier = src.substring(start, i)
                }
                else -> { if (!c.isWhitespace() && c != '.') lastIdentifier = null; i++ }
            }
        }
        return out
    }

    private companion object {
        val PROSE = Regex("\\p{L}{2,}\\s+\\p{L}{2,}")

        /** Calls whose text only developers read: starsector.log and exception messages. */
        val DEVELOPER_TEXT_CALLS = setOf(
            "info", "warn", "error", "debug", "trace", "require", "check", "requireNotNull", "checkNotNull",
            "IllegalStateException", "IllegalArgumentException", "UnsupportedOperationException", "RuntimeException",
        )
    }
}
