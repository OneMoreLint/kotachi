package io.pfaulabs.kotachi.semantic

import io.pfaulabs.deslop.jvm.scan.ExternalResourceScanner
import java.nio.file.Files
import java.util.TreeSet
import kotlin.io.path.writeText
import kotlin.math.sign
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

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
    fun `Pos compareTo defines a total order consistent with equals`() {
        val ordered = listOf(
            Pos("a.kt", 1, 1, 1, 2),
            Pos("a.kt", 1, 1, 1, 5),
            Pos("a.kt", 1, 1, 2, 1),
            Pos("a.kt", 1, 2, 1, 3),
            Pos("a.kt", 2, 1, 2, 1),
            Pos("b.kt", 1, 1, 1, 1),
        )
        assertStrictTotalOrder(ordered)
    }

    @Test
    fun `Ref compareTo distinguishes every field so TreeSet never drops distinct refs`() {
        val pos = Pos("a.kt", 10, 5, 10, 12)
        val otherPos = Pos("a.kt", 10, 13, 10, 20)
        val base = Ref(from = null, to = "ext|foo.bar", kind = RefKind.CALL, pos = pos)
        val distinctRefs = listOf(
            base,
            base.copy(statement = pos),
            base.copy(statement = otherPos),
            base.copy(flowsInto = listOf("ext|plus")),
            base.copy(flowsInto = listOf("ext|plus", "ext|isAfter")),
            base.copy(argOf = "ext|assertThat"),
            base.copy(frames = listOf(Frame(kind = "lambda", callee = "ext|run", pos = pos))),
            base.copy(frames = listOf(Frame(kind = "lambda", callee = "ext|run", dispatcher = INJECTED_DISPATCHER))),
            base.copy(args = listOf(Arg(0, nullable = false, nullLiteral = false, pos = pos))),
            base.copy(args = listOf(Arg(0, nullable = true, nullLiteral = true, pos = pos, forwards = 1))),
            base.copy(flags = listOf("blocking")),
            base.copy(flags = listOf("blocking", "polling")),
            base.copy(from = ""),
            base.copy(from = ":app/main|fun|a()"),
        )

        assertTrue(base < base.copy(from = ""), "null `from` must sort before empty-string `from`")
        assertNotEquals(0, base.compareTo(base.copy(from = "")))
        assertStrictTotalOrder(distinctRefs)
        assertEquals(distinctRefs.size, TreeSet(distinctRefs).size)
    }

    @Test
    fun `withoutComments preserves raw strings and separates tokens across block comments`() {
        assertEquals("fun foo()", withoutComments("fun/*comment*/foo()"))
        assertEquals("val a = 1 \nval b = 2", withoutComments("val a = 1 // trailing\nval b = 2"))

        val q3 = "\"\"\""
        val raw = "val sql = $q3// not a comment\n/* also kept */$q3 // real comment"
        assertEquals("val sql = $q3// not a comment\n/* also kept */$q3 ", withoutComments(raw))

        val q1 = '"'
        val rawWithExtraQuote = "val q = $q3" + "quoted $q1// kept$q3$q1 /* drop */"
        assertEquals("val q = $q3" + "quoted $q1// kept$q3$q1  ", withoutComments(rawWithExtraQuote))
    }

    @Test
    fun `isScannedResource ignores uppercase binary extensions and missing paths`() {
        val dir = Files.createTempDirectory("kotachi-resource-test")
        try {
            val upperPng = dir.resolve("icon.PNG").also { it.writeText("fake") }
            val upperJpg = dir.resolve("photo.JPG").also { it.writeText("fake") }
            val configXml = dir.resolve("config.XML").also { it.writeText("<root/>") }
            val missing = dir.resolve("does-not-exist.xml")

            assertFalse(isScannedResource(upperPng))
            assertFalse(isScannedResource(upperJpg))
            assertTrue(isScannedResource(configXml))
            assertFalse(isScannedResource(missing))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `realOrNormalized resolves existing paths and normalizes missing ones`() {
        val dir = Files.createTempDirectory("kotachi-path-test")
        try {
            val file = dir.resolve("sample.kt").also { it.writeText("val x = 1") }
            val expectedReal = file.toRealPath()
            assertEquals(expectedReal, file.realOrNormalized())

            val missing = dir.resolve("sub/../missing.kt")
            assertEquals(missing.toAbsolutePath().normalize(), missing.realOrNormalized())
        } finally {
            dir.toFile().deleteRecursively()
        }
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

    private fun <T : Comparable<T>> assertStrictTotalOrder(items: List<T>) {
        for (i in items.indices) {
            assertEquals(0, items[i].compareTo(items[i]), "reflexivity failed at $i")
            for (j in i + 1 until items.size) {
                val forward = items[i].compareTo(items[j])
                val backward = items[j].compareTo(items[i])
                assertTrue(forward < 0, "expected items[$i] < items[$j], got $forward")
                assertEquals(-forward.sign, backward.sign, "antisymmetry failed for ($i, $j)")
                assertNotEquals(items[i], items[j])
            }
        }
    }

    private fun scanJava(text: String): Set<String> {
        val out = linkedSetOf<String>()
        ExternalResourceScanner.scanSourceFileIdentifiers(text, out)

        return out
    }
}
