package io.github.onemorelint.kotachi

import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ConfigTest {
    private fun parse(toml: String): Config = Config.parse(toml.trimIndent().lines(), "kotachi.toml")

    @Test
    fun `parses multiline arrays, comments and brace globs`() {
        val config = parse(
            """
            # top-level configuration
            profile = "slop"
            exclude = [
                ":legacy", # inline comment
                ":samples",
            ]
            exclude_paths = ["src/{legacy,generated}/**", "src/main/kotlin/#keep/**"]

            [rules.package-cycle]
            enabled = true
            """,
        )
        assertEquals("slop", config.profile)
        assertEquals(listOf(":legacy", ":samples"), config.exclude)
        assertEquals(mapOf("package-cycle" to true), config.enabled)

        val matcher = Config.compileGlob(config.excludePaths.first())
        assertTrue(matcher.matches(Path.of("src/legacy/Old.kt")))
        assertTrue(matcher.matches(Path.of("src/generated/Gen.kt")))
        assertFalse(matcher.matches(Path.of("src/main/App.kt")))
    }

    @Test
    fun `rejects invalid syntax, unknown names and malformed globs`() {
        val badConfigs = listOf(
            """unknown_key = "x"""",
            """profile = "no-such-profile"""",
            """only = ["no-such-rule"]""",
            """only = ["unwired-code", , "blocking-in-async"]""",
            """only = ["unwired-code"""",
            """exclude_paths = ["src/[unclosed/**"]""",
            "[other.table]\nenabled = true",
        )
        for (bad in badConfigs) {
            assertFailsWith<ToolError>(bad) { parse(bad) }
        }
    }
}
