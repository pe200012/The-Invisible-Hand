package theinvisiblehand

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.jar.JarFile

class OptionalDependencyTest {
    @Test
    fun `classes loaded without LTV must not require its types`() {
        JarFile(System.getProperty("tih.modJar")).use { jar ->
            val violations = jar.entries().asSequence()
                .filter { it.name.endsWith(".class") && !it.name.startsWith("theinvisiblehand/compat/ltv/") }
                .filter { entry ->
                    entry.name.startsWith("wfg/") || jar.getInputStream(entry).use {
                        it.readBytes().toString(Charsets.ISO_8859_1).contains("wfg/")
                    }
                }
                .map { it.name }.toList()
            assertTrue(violations.isEmpty()) { "LTV references in $violations" }
        }
    }
}
