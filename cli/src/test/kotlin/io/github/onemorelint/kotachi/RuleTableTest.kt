package io.github.onemorelint.kotachi

import io.github.onemorelint.kotachi.rules.RULES
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The rule table drives docs, fixtures and the README: every rule has all three. */
class RuleTableTest {
    private val root = Path.of(System.getProperty("kotachi.repoRoot"))

    @Test
    fun `every rule has a docs page, a fixture and a README row`() {
        val readme = root.resolve("README.md").readText()
        val problems = ArrayList<String>()
        if ("<a href=\"#rules\">Rules (${RULES.size})</a>" !in readme) {
            problems += "README.md: navigation link does not say `Rules (${RULES.size})`"
        }

        for (rule in RULES.map { it.meta }) {
            val doc = root.resolve(rule.docsPath)
            if (!doc.exists()) {
                problems += "${rule.name}: no ${rule.docsPath}"
            } else {
                val lines = doc.readText().lines()
                if (lines.firstOrNull() != "# ${rule.name}") {
                    problems += "${rule.name}: ${rule.docsPath} does not start with `# ${rule.name}`"
                }

                val metaLine = lines.getOrNull(2).orEmpty()
                if ("**Profile:** ${rule.profile.id}" !in metaLine || "**Category:** ${rule.category}" !in metaLine) {
                    problems += "${rule.name}: ${rule.docsPath} line 3 does not match profile/category ($metaLine)"
                }
            }

            if (!root.resolve("tests/fixtures/${rule.name}/reported/expected.txt").exists()) {
                problems += "${rule.name}: no fixture"
            }

            if ("`${rule.name}`" !in readme) {
                problems += "${rule.name}: not in README.md"
            }
        }

        assertTrue(problems.isEmpty(), problems.joinToString("\n"))
    }

    @Test
    fun `rule names are unique and kebab-case`() {
        val names = RULES.map { it.meta.name }
        assertEquals(names.distinct(), names)
        names.forEach { assertTrue(Regex("^[a-z]+(-[a-z]+)*$").matches(it), it) }
    }

    @Test
    fun `frontend version matches runtime Kotlin`() {
        assertEquals(KotlinVersion.CURRENT.toString(), KOTLIN_FRONTEND_VERSION)
    }
}
