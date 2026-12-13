package io.github.onemorelint.kotachi.detekt

import dev.detekt.api.Config
import dev.detekt.test.lint
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class LineLengthTest {
    private val long = "x".repeat(LineLength.MAX)
    private val quote = '"'.toString()

    private fun findings(code: String): Int = LineLength(Config.empty).lint(code).size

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
        val raw = quote.repeat(3)
        assertEquals(0, findings("val regex = $raw$long$raw\n"))
    }
}
