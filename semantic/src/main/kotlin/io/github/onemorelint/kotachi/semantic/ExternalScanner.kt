package io.github.onemorelint.kotachi.semantic

import java.nio.file.Files
import java.nio.file.Path
import java.util.TreeSet
import kotlin.io.path.extension
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.readText
import kotlin.streams.asSequence

internal val DOTTED_NAME = Regex("""[A-Za-z_][A-Za-z0-9_]*(?:[.$][A-Za-z_][A-Za-z0-9_]*)+""")

private val IDENTIFIER = Regex("""[A-Za-z_$][A-Za-z0-9_$]*""")

/** Resources are scanned for class names; anything larger is data, not configuration. */
private const val MAX_SCANNED_RESOURCE_BYTES = 1_000_000L

private val BINARY_EXTENSIONS = setOf(
    "png",
    "jpg",
    "jpeg",
    "gif",
    "ico",
    "jar",
    "zip",
    "gz",
    "class",
    "so",
    "dylib",
    "dll",
    "ttf",
    "otf",
    "woff",
    "woff2",
    "pdf",
    "bin",
)

internal fun scanJavaIdentifiers(root: Path, units: List<UnitModel>): List<String> {
    val names = TreeSet<String>()
    for (unit in units) {
        for (javaRoot in (unit.kotlinRoots + unit.javaRoots + unit.generatedRoots).toSortedSet()) {
            walkSorted(root.resolve(javaRoot)).filter { it.extension == "java" }.forEach { file ->
                IDENTIFIER.findAll(file.readText()).forEach { names += it.value }
            }
        }

        for (inactiveRoot in unit.inactiveRoots) {
            walkSorted(root.resolve(inactiveRoot))
                .filter { it.extension == "java" || it.extension == "kt" }
                .forEach { file ->
                    IDENTIFIER.findAll(file.readText()).forEach { match -> names += match.value }
                }
        }
    }

    return names.toList()
}

internal fun scanResourceNames(root: Path, units: List<UnitModel>, stringNames: Set<String>): List<String> {
    val names = TreeSet<String>(stringNames)
    for (unit in units) {
        names += unit.referencedNames
        for (resourceRoot in unit.resourceRoots) {
            walkSorted(root.resolve(resourceRoot))
                .filter { Files.size(it) < MAX_SCANNED_RESOURCE_BYTES && it.extension !in BINARY_EXTENSIONS }
                .forEach { file ->
                    val text = runCatching { file.readText() }.getOrNull() ?: return@forEach
                    DOTTED_NAME.findAll(text).forEach { names += it.value.replace('$', '.') }
                }
        }
    }

    return names.toList()
}

/** The files under [dir], sorted; none when it is not a directory. */
@Suppress("ForbiddenMethodCall") // sorted before anyone sees the order
internal fun walkSorted(dir: Path): List<Path> {
    if (!dir.isDirectory()) {
        return emptyList()
    }

    return Files.walk(dir).use { stream -> stream.asSequence().filter { it.isRegularFile() }.sorted().toList() }
}
