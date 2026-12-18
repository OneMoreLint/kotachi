package io.pfaulabs.kotachi

import org.junit.jupiter.api.DynamicContainer
import org.junit.jupiter.api.DynamicNode
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import java.nio.file.Files
import java.nio.file.Path
import java.util.TreeMap
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Runs kotachi on every Gradle build under `tests/fixtures/<rule>/<case>` with only that
 * rule enabled and compares the text report with the case's `expected.txt`.
 *
 * A variant, `tests/fixtures/<rule>/variants/<name>.edit`, is the rule's `reported` case with
 * a few lines changed. Its `<name>.expected` lists the findings the change takes away (`-`)
 * or adds (`+`), so each variant shows which edit silences which finding. A variant that
 * changes no finding fails.
 *
 * An edit file opens with a description, then has blocks of `--- <path>`, the old text,
 * `+++` and the new text. The old text must occur exactly once; an empty old text creates
 * the file. Variants may only edit sources, so they reuse the case's build model.
 *
 * `KOTACHI_BLESS=1` rewrites `expected.txt` and `.expected` files.
 */
class FixtureTest {
    @TestFactory
    fun fixtures(): List<DynamicNode> = Fixtures.rules().map { rule ->
        val cases = rule.listDirectoryEntries().filter { it.isDirectory() && it.name != "variants" }.sorted()
        val reported = rule.resolve("reported")
        val baseReport = lazy {
            val base = Fixtures.prepare(reported, "${rule.name}/reported")
            base to Fixtures.report(base, rule.name)
        }
        val nodes = ArrayList<DynamicNode>()
        for (case in cases) {
            nodes += DynamicTest.dynamicTest(case.name) {
                val report = if (case == reported) {
                    baseReport.value.second
                } else {
                    Fixtures.report(Fixtures.prepare(case, "${rule.name}/${case.name}"), rule.name)
                }
                Fixtures.compare(case.resolve("expected.txt"), report)
            }
        }

        val variants = rule.resolve("variants")
        if (variants.isDirectory()) {
            for (edit in variants.listDirectoryEntries("*.edit").sorted()) {
                nodes += DynamicTest.dynamicTest("variants/${edit.name}") {
                    val (base, report) = baseReport.value
                    val variant =
                        Fixtures.applyEdit(base, edit, "${rule.name}/variants/${edit.name.removeSuffix(".edit")}")
                    val changes = Fixtures.changes(report, Fixtures.report(variant, rule.name))
                    if (changes.isEmpty()) {
                        fail("$edit: the edit changes no finding")
                    }

                    Fixtures.compare(edit.resolveSibling(edit.name.removeSuffix(".edit") + ".expected"), changes)
                }
            }
        }

        DynamicContainer.dynamicContainer(rule.name, nodes)
    }
}

/** A fixture copied to a scratch directory, with its build model loaded once. */
internal data class FixtureRun(val dir: Path, val loaded: LoadedModel)

internal object Fixtures {
    val repoRoot: Path = Path.of(System.getProperty("kotachi.repoRoot") ?: error("kotachi.repoRoot is not set"))
    private val scratch: Path = Path.of(System.getProperty("kotachi.scratch") ?: error("kotachi.scratch is not set"))
    private val bless = System.getenv("KOTACHI_BLESS") == "1"
    private val prepared = TreeMap<String, FixtureRun>()

    fun rules(): List<Path> =
        repoRoot.resolve("tests/fixtures").listDirectoryEntries().filter { it.isDirectory() }.sorted()

    /** Copies [case] and the repository's Gradle wrapper into scratch and loads its model (once per JVM). */
    @Synchronized
    fun prepare(case: Path, name: String): FixtureRun = prepared.getOrPut(name) {
        val dir = scratch.resolve(name)
        dir.toFile().deleteRecursively()
        copyTree(case, dir) { it.name != "expected.txt" }
        Files.copy(repoRoot.resolve("gradlew"), dir.resolve("gradlew"))
        dir.resolve("gradlew").toFile().setExecutable(true)
        copyTree(repoRoot.resolve("gradle/wrapper"), dir.resolve("gradle/wrapper")) { true }
        val config = Config.load(dir)
        FixtureRun(dir, GradleModelLoader(dir, silentProgress()).load(config.exclude.orEmpty()))
    }

    fun report(run: FixtureRun, rule: String): String {
        val config = Config.load(run.dir)
        val analysis = analyze(run.loaded, config, listOf(rule), silentProgress())
        val triaged = when (analysis) {
            is Analysis.Done -> analysis.triaged
            is Analysis.Failed -> fail("${run.dir}: ${analysis.report}")
        }
        val report = CheckReport(triaged.active, triaged.suppressed, 0, triaged.notes)

        return TextRenderer(SourceCache(Path.of(run.loaded.model.root)), color = false).render(report)
    }

    fun compare(expected: Path, actual: String) {
        if (bless) {
            expected.writeText(actual)
            return
        }

        val want = if (expected.exists()) expected.readText() else ""
        assertEquals(want, actual, "$expected differs (KOTACHI_BLESS=1 to accept)")
    }

    /** Headlines one report has and the other lacks; locations are left out because edits move lines. */
    fun changes(base: String, variant: String): String {
        val count = TreeMap<String, Int>()
        base.lines().filter { HEADLINE.containsMatchIn(it) }.forEach { count.merge(it, -1, Int::plus) }
        variant.lines().filter { HEADLINE.containsMatchIn(it) }.forEach { count.merge(it, 1, Int::plus) }
        val out = StringBuilder()
        for ((sign, gone) in listOf('-' to true, '+' to false)) {
            for ((line, n) in count) {
                if (n == 0 || (n < 0) != gone) {
                    continue
                }

                repeat(kotlin.math.abs(n)) { out.append("$sign $line\n") }
            }
        }

        return out.toString()
    }

    fun applyEdit(base: FixtureRun, edit: Path, name: String): FixtureRun {
        val dir = scratch.resolve(name)
        dir.toFile().deleteRecursively()
        copyTree(base.dir, dir) { it.name != ".gradle" && it.name != "build" && it.name != ".kotlin" }
        val text = edit.readText()
        val blocks = text.split("\n--- ")
        assertTrue(blocks[0].isNotBlank(), "$edit: the edit has no description")
        for (block in blocks.drop(1)) {
            val lines = block.lines()
            val path = lines[0]
            assertTrue(lines.contains("+++"), "$edit: a block for $path has no `+++` line")
            assertTrue(
                !path.endsWith(".kts") && !path.endsWith(".gradle"),
                "$edit: variants edit sources only, not $path",
            )
            val old = lines.drop(1).takeWhile { it != "+++" }.joinToString("\n")
            val new = lines.dropWhile { it != "+++" }.drop(1).joinToString("\n").trimEnd('\n')
            val file = dir.resolve(path)
            val source = if (old.isEmpty()) {
                assertTrue(!file.exists(), "$edit: $path exists, so the old text must not be empty")
                Files.createDirectories(file.parent)
                "$new\n"
            } else {
                val current = file.readText()
                assertEquals(1, current.split(old).size - 1, "$edit: the old text must occur once in $path")
                current.replaceFirst(old, new)
            }
            file.writeText(source)
        }

        val relocated = base.loaded.model.copy(root = dir.toRealPath().toString())
        return FixtureRun(dir, base.loaded.copy(model = relocated))
    }

    private fun copyTree(from: Path, to: Path, filter: (Path) -> Boolean) {
        Files.createDirectories(to)
        for (entry in from.listDirectoryEntries().sorted()) {
            if (!filter(entry)) {
                continue
            }

            val target = to.resolve(entry.name)
            if (entry.isDirectory()) {
                copyTree(entry, target, filter)
            } else {
                Files.copy(entry, target)
            }
        }
    }
}

private val HEADLINE = Regex("""^(error|warning)\[""")
