package io.pfaulabs.kotachi

import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.io.TempDir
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
import kotlin.test.assertFalse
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
    fun `a work tree with uncommitted changes is refused`(@TempDir dir: Path) {
        assertEquals(0, runProcess(listOf("git", "init"), dir).exitCode)
        assertEquals(0, runProcess(listOf("git", "config", "user.email", "test@example.com"), dir).exitCode)
        assertEquals(0, runProcess(listOf("git", "config", "user.name", "Test"), dir).exitCode)
        val settings = dir.resolve("settings.gradle.kts")
        Files.writeString(settings, """rootProject.name = "dirty"""" + "\n")
        assertEquals(0, runProcess(listOf("git", "add", "settings.gradle.kts"), dir).exitCode)
        assertEquals(0, runProcess(listOf("git", "commit", "-m", "init"), dir).exitCode)
        Files.writeString(settings, """rootProject.name = "changed"""" + "\n")

        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val outStream = PrintStream(out, true, Charsets.UTF_8)
        val errStream = PrintStream(err, true, Charsets.UTF_8)
        val code = guarded(errStream) { run(listOf("fix", dir.toString()), outStream, errStream) }
        val errText = err.toString(Charsets.UTF_8)
        assertEquals(EXIT_ERROR, code)
        assertTrue("uncommitted changes" in errText, errText)
        assertTrue("pass --allow-dirty" in errText, errText)
    }

    @Test
    fun `files are restored on disk when every fix fails compilation`(@TempDir root: Path) {
        val original = """
            package demo

            fun main() {
                println(widen("x"))
            }

            fun widen(value: String?): String {
                var copy = value
                copy = null
                return copy ?: "none"
            }
        """.trimIndent() + "\n"
        writeFile(root, "src/main/kotlin/demo/Main.kt", original)

        val loaded = LoadedModel(testProjectModel(root), emptyList())
        val session = Session(Config(), listOf("overwide-contract"), emptySet(), loaded, silentProgress())
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val code = fix(
            session,
            FixOptions(dryRun = false, allowDirty = true),
            viaPlugin = false,
            PrintStream(out, true, Charsets.UTF_8),
            PrintStream(err, true, Charsets.UTF_8),
        )
        val summary = out.toString(Charsets.UTF_8)
        assertEquals(EXIT_FINDINGS, code)
        assertTrue("fixed 0 findings" in summary, summary)
        assertTrue("the fix breaks the build" in summary, summary)
        assertEquals(original, root.resolve("src/main/kotlin/demo/Main.kt").readText())
    }

    @Test
    fun `hasNoCode skips comments, headers and file annotations without swallowing code`() {
        val emptyFiles = listOf(
            "",
            "   \n\t",
            """
                // line comment
                /* a /* b */ c */
            """.trimIndent(),
            """
                package demo
                import a.b.c
                import a.b.* as D
            """.trimIndent(),
            """
                @file:Suppress("X")
                @file:[JvmName("Foo") OptIn(Experimental::class)]
                package demo
            """.trimIndent(),
        )
        for (text in emptyFiles) {
            assertTrue(hasNoCode(text), "expected code-free: $text")
        }

        val codeFiles = listOf(
            "package demo; fun keep() {}",
            "package demo;",
            """@file:Suppress("X") class Keep""",
            """@file:JvmName("a)") class Keep""",
            "/* a /* b */",
            "packageName",
            "package demo\nfun keep() {}\n",
        )
        for (text in codeFiles) {
            assertFalse(hasNoCode(text), "expected code present: $text")
        }
    }

    private fun fix(run: FixtureRun, options: FixOptions): Pair<Int, String> {
        val config = Config.load(run.dir)
        val err = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8)
        val selected = selectRules(Options(run.dir), config)
        val session = Session(config, selected, emptySet(), run.loaded, Progress(false, err))
        val out = ByteArrayOutputStream()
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
