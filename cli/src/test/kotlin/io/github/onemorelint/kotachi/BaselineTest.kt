package io.github.onemorelint.kotachi

import io.github.onemorelint.kotachi.rules.Finding
import io.github.onemorelint.kotachi.rules.UnwiredCode
import io.github.onemorelint.kotachi.semantic.Pos
import java.nio.file.Files
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class BaselineTest {
    private fun sampleFinding(line: Int): Finding = Finding(
        rule = UnwiredCode.meta,
        key = ":app/main|fun|demo.dead()",
        message = "function `dead` is never used",
        pos = Pos("src/main/kotlin/demo/App.kt", line, 5, line, 9),
        evidence = listOf("entry points considered: main function `main`"),
        fix = "delete function `dead`, or wire it in from production code",
        legitIf = "reflection calls it",
    )

    @Test
    fun `round-trip matches findings across line shifts`() {
        val dir = Files.createTempDirectory("kotachi-baseline-test-")
        try {
            val file = dir.resolve("kotachi-baseline.json")
            val original = sampleFinding(line = 10)
            Baseline.write(file, listOf(original))

            val accepted = Baseline.read(file)
            val shifted = sampleFinding(line = 42)
            assertEquals(setOf(shifted.fingerprint), accepted)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `malformed baseline files fail with ToolError`() {
        val dir = Files.createTempDirectory("kotachi-baseline-invalid-")
        try {
            val file = dir.resolve("bad.json")
            val invalidPayloads = listOf(
                "not json",
                """{"version": 99, "findings": []}""",
                """{"version": "1", "findings": []}""",
                """{"version": 1, "findings": {}}""",
                """{"version": 1, "findings": [{}]}""",
                """{"version": 1, "findings": [{"fingerprint": null}]}""",
                """{"version": 1, "findings": [{"fingerprint": []}]}""",
            )
            for (payload in invalidPayloads) {
                file.writeText(payload)
                assertFailsWith<ToolError>(payload) { Baseline.read(file) }
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
