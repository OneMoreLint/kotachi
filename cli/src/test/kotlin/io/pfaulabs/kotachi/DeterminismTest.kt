package io.pfaulabs.kotachi

import io.pfaulabs.kotachi.rules.RULES
import io.pfaulabs.kotachi.semantic.ProgramFacts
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
                silentProgress(),
            )
            val done = when (analysis) {
                is Analysis.Done -> analysis
                is Analysis.Failed -> fail(analysis.report)
            }
            val report = CheckReport(done.triaged.active, done.triaged.suppressed, 0, done.triaged.notes)
            Triple(
                json.encodeToString(ProgramFacts.serializer(), done.program.facts),
                JsonRenderer.render(report),
                TextRenderer(SourceCache(run.dir), color = false).render(report),
            )
        }
        assertEquals(runs[0].first, runs[1].first, "facts differ between clean runs")
        assertEquals(runs[0].second, runs[1].second, "JSON output differs between clean runs")
        assertEquals(runs[0].third, runs[1].third, "text output differs between clean runs")
    }
}
