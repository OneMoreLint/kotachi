package io.pfaulabs.kotachi.gradle

import io.pfaulabs.kotachi.api.Configuration
import io.pfaulabs.kotachi.api.Outcome
import io.pfaulabs.kotachi.api.Request
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.LinkedHashMap
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class KotachiPluginUnitTest {
    @Test
    fun `hasTopLevelTomlExclude handles empty, multiline, comments, and tables`() {
        assertFalse(hasTopLevelTomlExclude(""))
        assertFalse(hasTopLevelTomlExclude("""profile = "slop"""" + "\n"))
        assertFalse(hasTopLevelTomlExclude("exclude = []\n"))
        assertFalse(hasTopLevelTomlExclude("exclude = [  ] # none\n"))
        assertFalse(
            hasTopLevelTomlExclude(
                """
                exclude = [
                    # none yet
                ]
                """.trimIndent(),
            ),
        )
        assertFalse(hasTopLevelTomlExclude("""exclude_paths = ["legacy/**"]""" + "\n"))
        assertFalse(
            hasTopLevelTomlExclude(
                """
                [rules.unwired-code]
                exclude = [":legacy"]
                """.trimIndent(),
            ),
        )
        assertTrue(hasTopLevelTomlExclude("""exclude = [":legacy"]""" + "\n"))
        assertTrue(
            hasTopLevelTomlExclude(
                """
                exclude = [
                    ":legacy",
                ]
                """.trimIndent(),
            ),
        )
    }

    @Test
    fun `moveAtomicallyOrFallback moves and replaces target`(@TempDir dir: Path) {
        val from = dir.resolve("from.txt")
        val to = dir.resolve("to.txt")
        from.writeText("new")
        to.writeText("old")

        moveAtomicallyOrFallback(from, to)

        assertFalse(from.exists())
        assertEquals("new", to.readText())
    }

    @Test
    fun `engine-api records enforce required fields and defensive unmodifiable copies`() {
        assertThrows<NullPointerException> {
            Request(null, "/m", null, null, null, null, null, null, null, null)
        }
        assertThrows<NullPointerException> {
            Request("/r", null, null, null, null, null, null, null, null, null)
        }
        assertThrows<NullPointerException> { Outcome(0, null, "") }
        assertThrows<NullPointerException> { Outcome(0, "", null) }

        val only = mutableListOf("unwired-code")
        val rules = LinkedHashMap<String, Boolean>()
        rules["z-rule"] = true
        rules["a-rule"] = false
        val config = Configuration("slop", only, null, null, null, rules, null, null, null)
        only.add("mutated")
        rules["m-rule"] = true

        assertEquals(listOf("unwired-code"), config.only)
        assertEquals(listOf("a-rule", "z-rule"), config.rules.keys.toList())
        assertThrows<UnsupportedOperationException> { config.only.add("x") }
        assertThrows<UnsupportedOperationException> { config.rules["x"] = true }
    }
}
