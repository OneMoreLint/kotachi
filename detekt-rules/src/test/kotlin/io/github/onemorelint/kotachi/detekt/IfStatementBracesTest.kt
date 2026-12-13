package io.github.onemorelint.kotachi.detekt

import dev.detekt.api.Config
import dev.detekt.test.lint
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class IfStatementBracesTest {
    private fun findings(code: String): List<String> =
        IfStatementBraces(Config.empty).lint(code.trimIndent()).map { it.message }

    @Test
    fun `one-line statement if is reported`() {
        val code = """

            fun f(x: Int): Int {
                if (x > 0) return 1
                return 0
            }

            """
        assertEquals(1, findings(code).size)
    }

    @Test
    fun `each unbraced branch of a statement chain is reported`() {
        val code = """

            fun f(x: Int) {
                if (x > 0) println("a") else if (x < 0) println("b") else println("c")
                println()
            }

            """
        assertEquals(3, findings(code).size)
    }

    @Test
    fun `statement if inside an unbraced loop is reported`() {
        val code = """

            fun f(xs: List<Int>) {
                for (x in xs) if (x > 0) println(x)
            }

            """
        assertEquals(1, findings(code).size)
    }

    @Test
    fun `braced statement if is accepted`() {
        val code = """

            fun f(x: Int): Int {
                if (x > 0) {
                    return 1
                } else if (x < 0) {
                    return -1
                } else {
                    println()
                }

                return 0
            }

            """
        assertEquals(emptyList(), findings(code))
    }

    @Test
    fun `if whose value is used stays an expression`() {
        val code = """

            fun label(n: Int): String {
                val noun = if (n == 1) "file" else "files"
                val more = listOf(1).map { if (it > n) "a" else "b" }
                return if (n > 0) "${'$'}n ${'$'}noun ${'$'}more" else "none"
            }

            fun short(n: Int) = if (n > 0) 1 else 0

            """
        assertEquals(emptyList(), findings(code))
    }
}
