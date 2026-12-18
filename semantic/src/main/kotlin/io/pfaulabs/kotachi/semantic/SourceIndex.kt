package io.pfaulabs.kotachi.semantic

import com.intellij.psi.PsiElement
import com.intellij.psi.PsiNameIdentifierOwner
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtFile
import java.nio.file.Path
import java.util.IdentityHashMap
import kotlin.io.path.invariantSeparatorsPathString

/** Maps analyzed Kotlin files to their unit, relative path, line offsets and [Pos] spans. */
internal class SourceIndex(root: Path, filesByUnit: Map<String, List<KtFile>>) {
    val root: Path = root.normalize()
    private val unitByFile = IdentityHashMap<KtFile, String>() // determinism: lookup only
    private val relPaths = IdentityHashMap<KtFile, String>() // determinism: lookup only
    private val lineStarts = IdentityHashMap<KtFile, IntArray>() // determinism: lookup only

    init {
        for ((unitId, files) in filesByUnit) {
            for (file in files) {
                unitByFile[file] = unitId
            }
        }
    }

    fun unitOf(file: KtFile): String? = unitByFile[file]

    fun contains(file: KtFile): Boolean = unitByFile.containsKey(file)

    fun relPath(file: KtFile): String = relPaths.getOrPut(file) { relativePath(root, file) }

    fun lineStartsOf(file: KtFile): IntArray = lineStarts.getOrPut(file) { Extractor.computeLineStarts(file.text) }

    fun pos(file: KtFile, start: Int, end: Int): Pos {
        val starts = lineStartsOf(file)
        val startIndex = lineIndex(starts, start)
        val clampedEnd = end.coerceAtLeast(start)
        val endIndex = lineIndex(starts, clampedEnd)
        return Pos(
            file = relPath(file),
            line = startIndex + 1,
            col = start - starts[startIndex] + 1,
            endLine = endIndex + 1,
            endCol = clampedEnd - starts[endIndex] + 1,
        )
    }

    fun pos(element: PsiElement): Pos {
        val file = element.containingFile as? KtFile
            ?: error("expected KtFile for ${element.javaClass.simpleName}, got ${element.containingFile}")
        val range = element.textRange
        return pos(file, range.startOffset, range.endOffset)
    }

    fun namePos(declaration: KtDeclaration): Pos {
        val anchor = (declaration as? PsiNameIdentifierOwner)?.nameIdentifier ?: declaration
        return pos(anchor)
    }
}

private fun lineIndex(starts: IntArray, offset: Int): Int {
    val index = starts.binarySearch(offset)
    return if (index < 0) -index - 2 else index
}

internal fun relativePath(root: Path, file: KtFile): String {
    val path = Path.of(file.virtualFile.path).normalize()
    val shown = if (path.startsWith(root)) root.relativize(path) else path
    return shown.invariantSeparatorsPathString
}
