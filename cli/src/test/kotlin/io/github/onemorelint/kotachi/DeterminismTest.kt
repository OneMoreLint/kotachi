package io.github.onemorelint.kotachi

import io.github.onemorelint.kotachi.rules.RULES
import io.github.onemorelint.kotachi.semantic.ProgramFacts
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail

/**
 * Analyzes a fixture twice, each time from a fresh copy with a freshly loaded build model
 * and a new compiler session, and requires byte-identical facts and output.
 */
class DeterminismTest {
    private val json = Json { encodeDefaults = true }

    @Test
    fun `facts and report are byte-identical across clean runs`() {
        val case = Fixtures.repoRoot.resolve("tests/fixtures/unwired-code/reported")
        val runs = (1..2).map { n ->
            val run = Fixtures.prepare(case, "determinism/run$n")
            val analysis = analyze(
                run.loaded,
                Config(),
                RULES.map { it.meta.name },
                Progress(false),
            )
            val done = analysis as? Analysis.Done ?: fail((analysis as Analysis.Failed).report)
            val outcome = Outcome(done.triaged.active, done.triaged.suppressed, 0, done.triaged.notes)
            Triple(
                json.encodeToString(ProgramFacts.serializer(), done.program.facts),
                JsonRenderer.render(outcome),
                TextRenderer(SourceCache(run.dir), color = false).render(outcome),
            )
        }
        assertEquals(runs[0].first, runs[1].first, "facts differ between clean runs")
        assertEquals(runs[0].second, runs[1].second, "JSON output differs between clean runs")
        assertEquals(runs[0].third, runs[1].third, "text output differs between clean runs")
    }
}
