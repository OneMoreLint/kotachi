package io.pfaulabs.kotachi.semantic

import io.pfaulabs.deslop.jvm.scan.ExternalResourceScanner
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

    @Test
    fun `scanSourceFileIdentifiers skips line, block and unterminated comments`() {
        val code = """
            int alpha = 1; // ignoredLine
            /* ignoredBlock
               stillIgnored */
            int beta = alpha / 2;
            /**/
            int gamma = 3; // trailingLineNoNewline
        """.trimIndent()
        assertEquals(setOf("int", "alpha", "beta", "gamma"), scanJava(code))

        assertEquals(setOf("before"), scanJava("before /* unterminated comment"))
        assertEquals(setOf("before"), scanJava("before /*/ still unterminated"))
        assertEquals(setOf("a", "b"), scanJava("a/*split*/b"))
        assertEquals(setOf("a"), scanJava("a /"))
    }

    @Test
    fun `scanSourceFileIdentifiers respects string and char literal escapes`() {
        val code = """
            String url = "https://example.com/path";
            String block = "/* insideString */";
            String escapedQuote = "before \" // stillInString \" after";
            String escapedSlash = "tail\\" // commentAfterSlash
            char quote = '\''; // commentAfterQuote
            char slash = '\\'; /* commentAfterCharSlash */
            char div = '/' + '/';
            char letter = 'z';
        """.trimIndent()
        val expected = setOf(
            "String",
            "url",
            "https",
            "example",
            "com",
            "path",
            "block",
            "insideString",
            "escapedQuote",
            "before",
            "stillInString",
            "after",
            "escapedSlash",
            "tail",
            "char",
            "quote",
            "slash",
            "div",
            "letter",
            "z",
        )
        assertEquals(expected, scanJava(code))
        assertEquals(setOf("unterminated", "nextLine"), scanJava("\"unterminated\nnextLine"))
        assertEquals(setOf("eofEscape"), scanJava("\"eofEscape\\"))
    }

    @Test
    fun `scanSourceFileIdentifiers handles dollar, underscore and numeric literals`() {
        val code = "class Outer\$Inner { int _count_1 = 0xFF; int \$generated = 42; String s = \"café\"; }"
        assertEquals(
            setOf("class", "Outer\$Inner", "int", "_count_1", "\$generated", "String", "s", "café"),
            scanJava(code),
        )
    }

    private fun scanJava(text: String): Set<String> {
        val out = linkedSetOf<String>()
        ExternalResourceScanner.scanSourceFileIdentifiers(text, out)

        return out
    }
}
