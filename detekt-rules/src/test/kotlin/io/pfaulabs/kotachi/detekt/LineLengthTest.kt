package io.pfaulabs.kotachi.detekt

import dev.detekt.api.Config
import dev.detekt.api.Finding
import dev.detekt.api.TextLocation
import dev.detekt.test.lint
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class LineLengthTest {
    private val long = "x".repeat(LineLength.MAX)
    private val quote = '"'.toString()
    private val raw = quote.repeat(3)

    private fun lint(code: String): List<Finding> = LineLength(Config.empty).lint(code)

    private fun findings(code: String): Int = lint(code).size

    @Test
    fun `a long string literal is reported`() {
        assertEquals(1, findings("val text = $quote$long$quote\n"))
    }

    @Test
    fun `long code and comments are reported`() {
        assertEquals(2, findings("// $long\nval $long = 1\n"))
    }

    @Test
    fun `a line of exactly the limit is accepted`() {
        val code = "val a = $quote" + "x".repeat(LineLength.MAX - 10) + quote
        assertEquals(LineLength.MAX, code.length)
        assertEquals(0, findings(code + "\n"))
    }

    @Test
    fun `raw strings are exempt`() {
        assertEquals(0, findings("val regex = $raw$long$raw\n"))
    }

    @Test
    fun `raw string whose closing quotes cross the limit is exempt`() {
        val body = "x".repeat(LineLength.MAX - 15)
        val line = "val regex = $raw$body$raw"
        assertEquals(LineLength.MAX + 3, line.length)
        assertEquals(0, findings(line + "\n"))
    }

    @Test
    fun `multi-dollar raw strings are exempt`() {
        assertEquals(0, findings("val regex = \$\$$raw$long$raw\n"))
    }

    @Test
    fun `long interpolation inside a raw string is reported`() {
        val prefix = "x".repeat(LineLength.MAX - 20)
        val code = "val s = $raw$prefix\${veryLongInterpolatedExpression()}$raw\n"
        assertEquals(1, findings(code))
    }

    @Test
    fun `trailing code after closing raw quotes is reported`() {
        val shortTrailing = "val s = $raw" + "a".repeat(10) + "$raw.trimIndent() + $quote$long$quote\n"
        val atBoundary = "val s = $raw" + "x".repeat(LineLength.MAX - 11) + "$raw.trimIndent()\n"
        assertEquals(1, findings(shortTrailing))
        assertEquals(1, findings(atBoundary))
    }

    @Test
    fun `multiline comment reports the actual offending line`() {
        val line1 = "/*"
        val line2 = " * short"
        val line3 = " * $long"
        val line4 = " */"
        val code = listOf(line1, line2, line3, line4, "").joinToString("\n")

        val results = lint(code)

        assertEquals(1, results.size)
        val location = results.single().entity.location
        val expectedOffset = line1.length + 1 + line2.length + 1
        assertEquals(3, location.source.line)
        assertEquals(TextLocation(expectedOffset, expectedOffset + line3.length), location.text)
    }
}
