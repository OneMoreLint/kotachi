package io.github.onemorelint.kotachi.semantic

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SemanticHelpersTest {
    @Test
    fun `cleanComment strips line, block and KDoc markers`() {
        assertEquals("placeholder", cleanComment("// placeholder "))
        assertEquals("for now", cleanComment("/* for now */"))
        val kdoc = """
            /**
             * first line
             * second line
             */
        """.trimIndent()
        assertEquals("first line second line", cleanComment(kdoc))
        assertNull(cleanComment("//   "))
        assertNull(cleanComment("/* * */"))
    }

    @Test
    fun `computeLineStarts records the start offset of each 1-based line`() {
        assertContentEquals(intArrayOf(0), Extractor.computeLineStarts(""))
        assertContentEquals(intArrayOf(0), Extractor.computeLineStarts("abc"))
        val multiline = listOf("ab", "", "cde", "").joinToString("\n")
        assertContentEquals(intArrayOf(0, 3, 4, 8), Extractor.computeLineStarts(multiline))
    }
}
