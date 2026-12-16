package io.pfaulabs.kotachi.semantic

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
    fun `scanJavaFileIdentifiers skips line, block and unterminated comments`() {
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
    fun `scanJavaFileIdentifiers respects string and char literal escapes`() {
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
    fun `scanJavaFileIdentifiers handles dollar, underscore and numeric literals`() {
        val code = "class Outer\$Inner { int _count_1 = 0xFF; int \$generated = 42; String s = \"café\"; }"
        assertEquals(
            setOf("class", "Outer\$Inner", "int", "_count_1", "xFF", "\$generated", "String", "s", "caf"),
            scanJava(code),
        )
    }

    @Test
    fun `scanJavaFileIdentifiers matches withoutComments regex on realistic Java`() {
        val java = """
            package com.example.app;

            import java.util.List; // unused import comment

            /**
             * Javadoc mentioning FakeType and ignoredMethod().
             */
            @SuppressWarnings("unchecked")
            public final class Service_1 {
                private static final String URL = "http://api.example.com/*v1*/";
                private static final String QUOTE = "say \"hello\" // not a comment";
                private static final String PATH = "C:\\dir\\"; // trailing comment
                private static final char ESC = '\'';

                public int compute(List<String> items) {
                    /* multi-line
                       comment with BogusIdent */
                    int ratio = items.size() / 2;
                    return ratio + 0x10;
                }
            }
        """.trimIndent()
        val identifier = Regex("""[A-Za-z_$][A-Za-z0-9_$]*""")
        val expected = identifier.findAll(withoutComments(java)).map { it.value }.toSet()
        assertEquals(expected, scanJava(java))
    }

    private fun scanJava(text: String): Set<String> {
        val out = linkedSetOf<String>()
        scanJavaFileIdentifiers(text, out)

        return out
    }
}
