package io.github.onemorelint.kotachi

import java.io.ByteArrayOutputStream
import java.io.PrintStream
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

class CheckCommandTest {
    private data class Result(val code: Int, val out: String, val err: String)

    private fun run(vararg args: String): Result {
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val code = run(
            args.toList(),
            PrintStream(out, true, Charsets.UTF_8),
            PrintStream(err, true, Charsets.UTF_8),
        )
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
    fun `version`() {
        val result = run("-V")
        assertEquals(EXIT_CLEAN, result.code)
        assertEquals("kotachi ${Version.current}\n", result.out)
    }

    @Test
    fun `usage errors exit 2`() {
        assertEquals(EXIT_ERROR, run("check", "--bogus").code)
        assertEquals(EXIT_ERROR, run("check", "--format", "xml").code)
        assertEquals(EXIT_ERROR, run("check", "--only").code)
        assertEquals(EXIT_ERROR, run("check", ".", "extra").code)
    }

    @Test
    fun `an unknown word is an unknown command or path`() {
        val result = run("no-such-command")
        assertEquals(EXIT_ERROR, result.code)
        assertContains(result.err, "unknown command or path")
    }
}
