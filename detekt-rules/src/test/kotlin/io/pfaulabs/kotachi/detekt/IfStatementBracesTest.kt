package io.pfaulabs.kotachi.detekt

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

    @Test
    fun `statement if at end of init, secondary constructor, and finally is reported`() {
        val code = """

            class Sample(val x: Int) {
                init {
                    if (x > 0) println("a") else println("b")
                }

                constructor() : this(0) {
                    if (x > 0) println("c") else println("d")
                }

                fun work() {
                    try {
                        println()
                    } finally {
                        if (x > 0) println("e") else println("f")
                    }
                }
            }

            """
        assertEquals(6, findings(code).size)
    }

    @Test
    fun `nested statement if inside outer statement if and else if is reported`() {
        val code = """

            fun f(a: Boolean, b: Boolean, c: Boolean) {
                if (a) {
                    if (b) println("1") else println("2")
                } else if (c) {
                    if (b) println("3") else println("4")
                } else {
                    println("5")
                }
            }

            """
        assertEquals(4, findings(code).size)
    }

    @Test
    fun `nested expression if inside outer expression if is accepted`() {
        val code = """

            fun f(a: Boolean, b: Boolean, c: Boolean): Int {
                return if (a) {
                    if (b) 1 else 2
                } else if (c) {
                    if (b) 3 else 4
                } else {
                    5
                }
            }

            """
        assertEquals(emptyList(), findings(code))
    }
}
