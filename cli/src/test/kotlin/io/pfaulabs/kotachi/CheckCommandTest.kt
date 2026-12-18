package io.pfaulabs.kotachi

import java.io.ByteArrayOutputStream
import java.io.PrintStream
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class CheckCommandTest {
    private data class Result(val code: Int, val out: String, val err: String)

    private fun run(vararg args: String): Result {
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val outStream = PrintStream(out, true, Charsets.UTF_8)
        val errStream = PrintStream(err, true, Charsets.UTF_8)
        val code = guarded(errStream) { run(args.toList(), outStream, errStream) }
        return Result(code, out.toString(Charsets.UTF_8), err.toString(Charsets.UTF_8))
    }

    @Test
    fun `help lists the rules, with or without the check word`() {
        for (args in listOf(emptyArray(), arrayOf("--help"), arrayOf("check", "--help"), arrayOf("help"))) {
            val result = run(*args)
            assertEquals(EXIT_CLEAN, result.code)
            assertContains(result.out, "unwired-code")
            assertContains(result.out, "--write-baseline")
        }
    }

    @Test
    fun `help fix prints fix command options`() {
        val result = run("help", "fix")
        assertEquals(EXIT_CLEAN, result.code)
        assertContains(result.out, "kotachi fix")
        assertContains(result.out, "--dry-run")
        assertContains(result.out, "--allow-dirty")
    }

    @Test
    fun `version works on root and fix commands`() {
        for (args in listOf(arrayOf("-V"), arrayOf("fix", "-V"))) {
            val result = run(*args)
            assertEquals(EXIT_CLEAN, result.code)
            assertEquals("kotachi ${Version.current}\n", result.out)
        }
    }

    @Test
    fun `usage errors exit 2`() {
        assertEquals(EXIT_ERROR, run("check", "--bogus").code)
        assertEquals(EXIT_ERROR, run("check", "--format", "xml").code)
        assertEquals(EXIT_ERROR, run("check", "--only").code)
        assertEquals(EXIT_ERROR, run("check", ".", "extra").code)
    }

    @Test
    fun `an unknown word is an unknown command or path, while explicit subcommands report missing directory`() {
        val bare = run("no-such-command")
        assertEquals(EXIT_ERROR, bare.code)
        assertContains(bare.err, "unknown command or path")

        val explicit = run("check", "no-such-directory-kotachi")
        assertEquals(EXIT_ERROR, explicit.code)
        assertContains(explicit.err, "not a directory")
    }

    @Test
    fun `OutputFormat rejects unknown format names with ToolError`() {
        assertEquals(OutputFormat.TEXT, OutputFormat.parse("text"))
        assertEquals(OutputFormat.JSON, OutputFormat.parse("json"))
        assertEquals(OutputFormat.SARIF, OutputFormat.parse("sarif"))
        assertFailsWith<ToolError> { OutputFormat.parse("xml") }
    }
}
