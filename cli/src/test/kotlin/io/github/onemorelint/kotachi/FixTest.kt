package io.github.onemorelint.kotachi

import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.TreeMap
import java.util.TreeSet
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Runs `kotachi fix` on every Gradle build under `tests/fix/<case>`, with the rules its `kotachi.toml`
 * selects, and compares the summary and every file the fix changed with the case's `expected.txt`.
 * Line ends are shown as `␍` where a file has CR before LF. `KOTACHI_BLESS=1` rewrites `expected.txt`.
 */
class FixTest {
    private val cases: Path = Fixtures.repoRoot.resolve("tests/fix")

    @TestFactory
    fun fixes(): List<DynamicTest> = cases.listDirectoryEntries().filter { it.isDirectory() }.sorted().map { case ->
        DynamicTest.dynamicTest(case.name) {
            val run = Fixtures.prepare(case, "fix/${case.name}")
            val before = sources(run.dir)
            val (code, summary) = fix(run, FixOptions(allowDirty = true))
            val after = sources(run.dir)
            val report = StringBuilder("exit $code\n").append(summary)
            for (file in TreeSet(before.keys + after.keys)) {
                val text = after[file]
                when {
                    text == before[file] -> Unit
                    text == null -> report.append("\n=== $file (deleted)\n")
                    else -> report.append("\n=== $file\n").append(text.replace("\r", "␍"))
                }
            }

            Fixtures.compare(case.resolve("expected.txt"), report.toString())
        }
    }

    @Test
    fun `a dry run reports the same and puts every file back`() {
        val run = Fixtures.prepare(cases.resolve("overwide-contract"), "fix-dry-run/overwide-contract")
        val before = sources(run.dir)
        val (code, summary) = fix(run, FixOptions(dryRun = true, allowDirty = true))
        assertEquals(before, sources(run.dir))
        assertEquals(1, code)
        assertTrue(summary.startsWith("kotachi: would fix "), summary)
    }

    @Test
    fun `a work tree with uncommitted changes is refused`() {
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val dir = Files.createTempDirectory(Path.of(System.getProperty("kotachi.scratch")), "dirty")
        Files.writeString(dir.resolve("settings.gradle.kts"), """rootProject.name = "dirty"""" + "\n")
        val code = run(listOf("fix", dir.toString()), PrintStream(out), PrintStream(err))
        assertEquals(EXIT_ERROR, code)
        assertTrue("pass --allow-dirty" in err.toString(), err.toString())
    }

    private fun fix(run: FixtureRun, options: FixOptions): Pair<Int, String> {
        val config = Config.load(run.dir)
        val session = Session(config, selectRules(Options(run.dir), config), emptySet(), run.loaded, Progress(false))
        val out = ByteArrayOutputStream()
        val err = PrintStream(ByteArrayOutputStream())
        val code = fix(session, options, viaPlugin = false, PrintStream(out, true, Charsets.UTF_8), err)
        return code to out.toString(Charsets.UTF_8)
    }

    /** The build's own files by path: the sources, not Gradle's. */
    private fun sources(dir: Path): Map<String, String> {
        val files = TreeMap<String, String>()
        Files.walk(dir.resolve("src")).use { paths ->
            for (path in paths.filter { it.isRegularFile() }) {
                files[dir.relativize(path).invariantSeparatorsPathString] = path.readText()
            }
        }
        return files
    }
}
