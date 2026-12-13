package io.github.onemorelint.kotachi

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.extension
import kotlin.io.path.readLines
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * kotachi's output must be byte-identical between runs, so its sources may not use collections
 * whose iteration order depends on hash codes. A line that needs one for lookups only says so
 * with `// determinism: lookup only`.
 */
class OrderedCollectionsTest {
    private val forbidden = listOf(
        Regex("""(?<![A-Za-z])(HashMap|HashSet|IdentityHashMap|ConcurrentHashMap|WeakHashMap)\b"""),
        Regex("""\b(hashMapOf|hashSetOf|toHashSet)\b"""),
        Regex("""\bas\s+(Set|HashSet)\b"""),
        Regex("""\bnew\s+(HashMap|HashSet)\b"""),
    )

    @Test
    fun `sources use only ordered collections`() {
        val root = Path.of(System.getProperty("kotachi.repoRoot"))
        val sources = listOf("semantic/src/main", "cli/src/main").flatMap { dir ->
            Files.walk(root.resolve(dir)).use { paths ->
                paths.filter { it.extension == "kt" || it.extension == "gradle" }.sorted().toList()
            }
        }
        assertTrue(sources.isNotEmpty(), "no sources found under $root")
        val offenders = sources.flatMap { file ->
            file.readLines().withIndex().filter { (_, line) ->
                !line.trimStart().startsWith("import ") &&
                    !line.contains("determinism: lookup only") &&
                    forbidden.any { it.containsMatchIn(line) }
            }.map { (index, line) -> "${root.relativize(file)}:${index + 1}: ${line.trim()}" }
        }
        assertTrue(
            offenders.isEmpty(),
            "hash-ordered collections (use TreeMap/TreeSet/LinkedHashMap or sort, " +
                "or mark lookup-only maps with `// determinism: lookup only`):\n" +
                offenders.joinToString("\n"),
        )
    }
}
