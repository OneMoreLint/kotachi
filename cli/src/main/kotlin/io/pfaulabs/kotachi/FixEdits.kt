package io.pfaulabs.kotachi

import io.pfaulabs.kotachi.rules.Autofix
import io.pfaulabs.kotachi.rules.Finding
import io.pfaulabs.kotachi.rules.Program
import io.pfaulabs.kotachi.semantic.Decl
import io.pfaulabs.kotachi.semantic.Extractor
import io.pfaulabs.kotachi.semantic.NullWarning
import io.pfaulabs.kotachi.semantic.NullWarnings
import io.pfaulabs.kotachi.semantic.Pos
import io.pfaulabs.kotachi.semantic.RECEIVER_ARG
import io.pfaulabs.kotachi.semantic.RefKind
import java.nio.file.Files
import java.nio.file.Path
import java.util.TreeMap
import java.util.TreeSet

// The text edits `kotachi fix` makes, and the source files it makes them in.

private const val BOM = '\uFEFF'

/**
 * Replaces `[start, end)` of [file]'s text with [text]. [lines] marks a deletion of whole lines, after which
 * blank lines left doubled, or next to a brace, are removed too.
 */
internal data class TextEdit(
    val file: String,
    val start: Int,
    val end: Int,
    val text: String = "",
    val lines: Boolean = false,
) {
    fun overlaps(other: TextEdit): Boolean = file == other.file && start < other.end && other.start < end
}

/**
 * The project's source files as `kotachi fix` reads and writes them. Inside, text has LF line ends and no
 * byte order mark, as the frontend's positions count it; on disk each file keeps its own.
 */
internal class Sources(private val root: Path) {
    private class Original(val bytes: ByteArray?, val text: String?, val crlf: Boolean, val bom: Boolean)

    private val originals = TreeMap<String, Original>()

    /** What is on disk now, for the files kotachi has written: null for a file it deleted. */
    private val written = TreeMap<String, String?>()

    /** The file's text before kotachi changed it, or null if there is no such file. */
    fun original(file: String): String? = load(file).text

    private fun load(file: String): Original = originals.getOrPut(file) {
        val path = root.resolve(file)
        if (!Files.isRegularFile(path)) {
            return@getOrPut Original(null, null, crlf = false, bom = false)
        }

        val bytes = Files.readAllBytes(path)
        val decoded = String(bytes, Charsets.UTF_8)
        val bom = decoded.startsWith(BOM)
        val text = if (bom) decoded.substring(1) else decoded
        Original(bytes, text.replace("\r\n", "\n").replace('\r', '\n'), text.contains("\r\n"), bom)
    }

    /** Puts [texts] on disk, a null text deleting the file; every other file kotachi touched gets its original back. */
    fun write(texts: Map<String, String?>) {
        for (file in (texts.keys + written.keys).toSortedSet()) {
            val original = load(file)
            val wanted = if (file in texts) texts[file] else original.text
            val onDisk = if (file in written) written[file] else original.text
            if (wanted == onDisk) {
                continue
            }

            val path = root.resolve(file)
            when {
                wanted == null -> Files.deleteIfExists(path)

                wanted == original.text && original.bytes != null -> Files.write(path, original.bytes)

                else -> {
                    val lineEnds = if (original.crlf) wanted.replace("\n", "\r\n") else wanted
                    Files.writeString(path, if (original.bom) "$BOM$lineEnds" else lineEnds)
                }
            }

            if (wanted == original.text) {
                written.remove(file)
            } else {
                written[file] = wanted
            }
        }
    }

    /** Every file kotachi changed gets its original back. */
    fun restore() = write(emptyMap())
}

/** Line starts of a text, for turning the frontend's line and column into offsets and back. */
internal class Lines(private val text: String) {
    private val starts: IntArray = Extractor.computeLineStarts(text)

    /** Number of lines in the text (excluding the empty slot after a trailing newline). */
    val count: Int get() = if (text.endsWith("\n")) starts.size - 1 else starts.size

    fun offset(line: Int, col: Int): Int =
        (starts[(line - 1).coerceIn(0, starts.size - 1)] + col - 1).coerceIn(0, text.length)

    fun start(pos: Pos): Int = offset(pos.line, pos.col)

    fun end(pos: Pos): Int = offset(pos.endLine, pos.endCol)

    /** The start of the line [offset] is on. */
    fun lineStart(offset: Int): Int = starts[lineOf(offset)]

    /** The start of the next line after [offset]'s, or the end of the text. */
    fun nextLineStart(offset: Int): Int = starts.getOrNull(lineOf(offset) + 1) ?: text.length

    /** Zero-based line index of [offset]. */
    fun lineOf(offset: Int): Int {
        val index = starts.binarySearch(offset)
        return if (index >= 0) index else -index - 2
    }

    /** Start offset of zero-based line [index]. */
    fun startOf(index: Int): Int = starts[index]

    /** Exclusive end offset (including any trailing newline) of zero-based line [index]. */
    fun endOf(index: Int): Int = starts.getOrNull(index + 1) ?: text.length

    /** Text of zero-based line [index], without its trailing newline. */
    fun lineText(index: Int): String = text.substring(startOf(index), endOf(index)).removeSuffix("\n")
}

/** Comment lines that mark a region or file-level directive, not a declaration: they stay when it goes. */
private val KEEP_COMMENT = Regex("""^//\s*(region|endregion|<editor-fold|</editor-fold|kotachi-ignore-file\b)""")

/** What follows code on its last line and goes with it: spaces, a semicolon, a `//` comment. */
private val LINE_TAIL = Regex("""^[ \t;]*(//.*)?$""")

/** A plain string literal inside `@Suppress(...)` with no escapes, comments, or nested commas. */
private val SIMPLE_STRING_LITERAL = Regex("""^"[^"\\]*"$""")

/**
 * Turns findings and unused suppressions into [TextEdit]s, on the files as they are before the fix. A null
 * result means the code is not in a shape kotachi can edit.
 */
internal class Planner(private val program: Program, private val sources: Sources) {
    private val lines = TreeMap<String, Lines>()
    private val byFqName = program.decls.values.groupBy { it.fqName }

    private fun text(file: String): String? = sources.original(file)

    private fun lines(file: String): Lines? = text(file)?.let { text -> lines.getOrPut(file) { Lines(text) } }

    fun plan(finding: Finding): List<TextEdit>? = when (val autofix = finding.autofix) {
        is Autofix.Delete -> delete(autofix.keys)
        is Autofix.NonNull -> nonNull(autofix.key, autofix.slot)
        is Autofix.DeleteWriteOnly -> deleteWriteOnly(autofix.key)
        null -> null
    }

    fun plan(unused: UnusedSuppression): List<TextEdit>? {
        val ids = unused.ids
        val text = text(unused.pos.file) ?: return null
        val lines = lines(unused.pos.file) ?: return null
        return if (ids == null) {
            listOf(deleteCode(unused.pos.file, text, lines, unused.pos))
        } else {
            removeIds(unused.pos, ids)
        }
    }

    // ------------------------------------------------------------------ deletion

    /** The declarations, their nested members and the imports that name only what goes. */
    private fun delete(keys: List<String>): List<TextEdit>? {
        val gone = TreeSet<String>()

        fun addWithMembers(key: String) {
            if (gone.add(key)) {
                program.children[key].orEmpty().forEach { addWithMembers(it) }
            }
        }

        keys.forEach { addWithMembers(it) }

        // An override of a deleted member goes with it, unless it also overrides a member that stays. Nothing
        // reaches it: a call through it would have kept the member it overrides.
        val roots = keys.toMutableList()
        var next = overridersOf(gone)
        while (next.isNotEmpty()) {
            roots += next
            next.forEach { addWithMembers(it) }
            next = overridersOf(gone)
        }

        val edits = ArrayList<TextEdit>()
        for (key in roots) {
            edits += deleteDeclaration(program.decls[key] ?: return null) ?: return null
        }

        return edits + (deleteImports(gone) ?: return null)
    }

    /** Overrides, not inside a [gone] declaration, of only [gone] members. */
    private fun overridersOf(gone: Set<String>): List<String> = gone.flatMap { program.overriders[it].orEmpty() }
        .distinct()
        .filter { key ->
            val decl = program.decls[key]
            key !in gone && decl != null && decl.parent !in gone && decl.overrides.all { it in gone }
        }

    /** The imports of [gone] declarations, unless they also import an overload that stays. */
    private fun deleteImports(gone: Set<String>): List<TextEdit>? {
        val edits = ArrayList<TextEdit>()
        for (key in gone) {
            val fqName = program.decls.getValue(key).fqName
            if (byFqName[fqName].orEmpty().any { it.key !in gone }) {
                continue
            }

            for (ref in program.incoming[key].orEmpty().filter { it.kind == RefKind.IMPORT }) {
                val file = ref.pos.file
                edits += deleteImport(text(file) ?: return null, lines(file) ?: return null, ref.pos) ?: return null
            }
        }

        return edits.distinct()
    }

    /** The declaration with its KDoc, annotations and the `//` comment lines right above it. */
    private fun deleteDeclaration(decl: Decl): TextEdit? {
        val extent = decl.extent ?: return null
        val text = text(extent.file) ?: return null
        val lines = lines(extent.file) ?: return null
        val edit = deleteCode(extent.file, text, lines, extent)
        if (!edit.lines) {
            return edit
        }

        var from = edit.start
        while (from > 0) {
            val above = lines.lineStart(from - 1)
            val comment = text.substring(above, from).trim()
            if (!comment.startsWith("//") || KEEP_COMMENT.containsMatchIn(comment)) {
                break
            }

            from = above
        }

        return edit.copy(start = from)
    }

    // ------------------------------------------------------------------ non-null

    /** `name: T? = null` becomes `name: T`, and `T?.f()` becomes `T.f()`. */
    private fun nonNull(key: String, slot: Int): List<TextEdit>? {
        val decl = program.decls[key] ?: return null
        val param = if (slot == RECEIVER_ARG) decl.receiver else decl.params.getOrNull(slot)
        val typePos = param?.typePos ?: return null
        val text = text(typePos.file) ?: return null
        val lines = lines(typePos.file) ?: return null
        val typeEnd = lines.end(typePos)
        if (!text.substring(lines.start(typePos), typeEnd).endsWith("?")) {
            return null
        }

        val end = param.defaultPos?.takeIf {
            text.substring(lines.start(it), lines.end(it)).trim() == "null" &&
                text.substring(typeEnd, lines.start(it)).trim() == "="
        }?.let { lines.end(it) } ?: typeEnd
        return listOf(TextEdit(typePos.file, typeEnd - 1, end))
    }

    // ---------------------------------------------------------------- write-only

    private fun deleteWriteOnly(key: String): List<TextEdit>? {
        val decl = program.decls[key] ?: return null
        val edits = arrayListOf(deleteDeclaration(decl) ?: return null)
        for (write in program.writes(decl)) {
            val statement = write.statement ?: return null
            val text = text(statement.file) ?: return null
            val lines = lines(statement.file) ?: return null
            edits += deleteCode(statement.file, text, lines, statement)
        }

        return edits
    }

    // ------------------------------------------------------------- suppressions

    /** Takes [ids] out of the `@Suppress` at [pos], and the annotation with them when nothing else is left in it. */
    private fun removeIds(pos: Pos, ids: List<String>): List<TextEdit>? {
        val text = text(pos.file) ?: return null
        val lines = lines(pos.file) ?: return null
        val start = lines.start(pos)
        val end = lines.end(pos)
        val annotation = text.substring(start, end)
        val open = annotation.indexOf('(')
        if (open < 0 || !annotation.endsWith(")")) {
            return null
        }

        val rawItems = annotation.substring(open + 1, annotation.length - 1).split(',').map { it.trim() }
        val arguments = if (rawItems.lastOrNull() == "") rawItems.dropLast(1) else rawItems
        if (arguments.isEmpty() || arguments.any { !SIMPLE_STRING_LITERAL.matches(it) }) {
            return null
        }

        val quoted = ids.map { "\"$it\"" }.toSet()
        val kept = arguments.filter { it !in quoted }
        if (kept.size == arguments.size) {
            return null
        }

        if (kept.isEmpty()) {
            return listOf(deleteCode(pos.file, text, lines, pos))
        }

        return listOf(TextEdit(pos.file, start, end, annotation.substring(0, open + 1) + kept.joinToString(", ") + ")"))
    }
}

/**
 * The edit that resolves a warning: `?.` becomes `.`, `!!` or `?: fallback` goes, and so does an
 * `if (x == null) ...` that can never run its branch.
 */
internal fun followUp(warning: NullWarning, text: String): TextEdit? {
    val file = warning.pos.file
    val lines = Lines(text)
    val start = lines.start(warning.pos)
    val end = lines.end(warning.pos)

    fun within(token: String): Int? = text.indexOf(token, start).takeIf { it >= 0 && it + token.length <= end }

    return when (warning.factory) {
        NullWarnings.UNNECESSARY_SAFE_CALL -> within("?.")?.let { TextEdit(file, it, it + 2, ".") }

        NullWarnings.UNNECESSARY_NOT_NULL_ASSERTION -> within("!!")?.let { TextEdit(file, it, it + 2) }

        NullWarnings.SENSELESS_COMPARISON -> warning.guard?.let { deleteCode(file, text, lines, it) }

        NullWarnings.USELESS_ELVIS, NullWarnings.USELESS_ELVIS_RIGHT_IS_NULL ->
            deleteElvis(file, text, lines, start, end)

        else -> null
    }
}

/** `?: fallback`, the outer elvis in `[start, end)` and safe whitespace before it, to [end]. */
private fun deleteElvis(file: String, text: String, lines: Lines, start: Int, end: Int): TextEdit? {
    val elvis = KotlinScan.findOuterElvis(text, start, end) ?: return null
    var from = elvis
    while (from > 0 && (text[from - 1] == ' ' || text[from - 1] == '\t')) {
        from--
    }
    while (from > 0 && text[from - 1] == '\n') {
        val prevLine = text.substring(lines.lineStart(from - 1), from - 1)
        if ("//" in prevLine) {
            break
        }

        var back = from - 1
        while (back > 0 && (text[back - 1] == ' ' || text[back - 1] == '\t')) {
            back--
        }
        from = back
    }

    return TextEdit(file, from, end)
}

/** The line of the import at [pos], when it holds that import alone. */
private fun deleteImport(text: String, lines: Lines, pos: Pos): TextEdit? {
    val start = lines.lineStart(lines.start(pos))
    val end = lines.nextLineStart(start)
    val line = text.substring(start, end).trim()
    return if (line.startsWith("import ") && ';' !in line) TextEdit(pos.file, start, end, lines = true) else null
}

/**
 * Deletes the code at [pos]: its whole lines when nothing but a `;` or a comment is beside it, else the code
 * and the spaces between it and what is left on the line.
 */
internal fun deleteCode(file: String, text: String, lines: Lines, pos: Pos): TextEdit {
    val start = lines.start(pos)
    val end = lines.end(pos)
    val lineStart = lines.lineStart(start)
    val lineEnd = lines.nextLineStart(end.coerceAtLeast(start + 1) - 1)
    val tail = text.substring(end, lineEnd).removeSuffix("\n")
    if (text.substring(lineStart, start).isBlank() && LINE_TAIL.matches(tail)) {
        return TextEdit(file, lineStart, lineEnd, lines = true)
    }

    fun space(at: Int) = text.getOrNull(at) == ' ' || text.getOrNull(at) == '\t'

    var from = start
    var to = end
    if (tail.isBlank()) {
        while (from > lineStart && space(from - 1)) {
            from--
        }
    } else {
        while (space(to)) {
            to++
        }
    }

    return TextEdit(file, from, to)
}

/** A replaced range `[start, end)` of a text and the length of what replaced it. */
internal data class Span(val start: Int, val end: Int, val length: Int)

/** Where [offset] of the text before [spans] (sorted by start) is after them; null if they replaced it. */
internal fun mapOffset(offset: Int, spans: List<Span>): Int? {
    var shift = 0
    for (span in spans) {
        if (offset < span.start) {
            break
        }

        if (offset < span.end) {
            return null
        }

        shift += span.length - (span.end - span.start)
    }

    return offset + shift
}

/** A text after edits, with the spans that map offsets of the text before onto it. */
internal class Edited(val text: String, val spans: List<List<Span>>)

/**
 * Applies [edits] (all of one file) to [text]. Deletions that overlap merge; another edit that overlaps one
 * before it is dropped. Then blank lines the whole-line deletions left doubled, or next to a brace, go too.
 */
internal fun applyEdits(text: String, edits: List<TextEdit>): Edited {
    val merged = ArrayList<TextEdit>()
    for (edit in edits.distinct().sortedWith(compareBy({ it.start }, { it.end }))) {
        val last = merged.lastOrNull()
        when {
            last == null || edit.start >= last.end -> merged += edit

            last.text.isEmpty() && edit.text.isEmpty() ->
                merged[merged.lastIndex] = last.copy(end = maxOf(last.end, edit.end), lines = last.lines || edit.lines)

            else -> Unit
        }
    }

    val out = StringBuilder()
    val spans = ArrayList<Span>()
    val seams = TreeSet<Int>()
    var at = 0
    for (edit in merged) {
        out.append(text, at, edit.start)
        spans += Span(edit.start, edit.end, edit.text.length)
        out.append(edit.text)
        if (edit.lines) {
            seams += out.length
        }

        at = edit.end
    }
    out.append(text, at, text.length)

    val tidied = tidyBlankLines(out.toString(), seams)
    return Edited(tidied.text, listOf(spans) + tidied.spans)
}

/**
 * At each of [seams] (offsets where whole lines were deleted), removes the one blank line the deletion left
 * doubled, after the start of the file or of a block, or before the end of a block or of the file.
 */
private fun tidyBlankLines(text: String, seams: Set<Int>): Edited {
    if (seams.isEmpty()) {
        return Edited(text, emptyList())
    }

    val lines = Lines(text)
    val seamLines = seams.map { lines.lineOf(it) }.toSortedSet()
    val deleted = needlessBlankLines(lines, seamLines)
    if (deleted.isEmpty()) {
        return Edited(text, emptyList())
    }

    val out = StringBuilder()
    val spans = ArrayList<Span>()
    for (i in 0 until lines.count) {
        val start = lines.startOf(i)
        val end = lines.endOf(i)
        if (i in deleted) {
            spans += Span(start, end, 0)
        } else {
            out.append(text, start, end)
        }
    }

    return Edited(out.toString(), listOf(spans))
}

/** The blank lines [tidyBlankLines] removes, by index into [lines]; a seam at `lines.count` is the end. */
private fun needlessBlankLines(lines: Lines, seamLines: Set<Int>): Set<Int> {
    val deleted = TreeSet<Int>()

    /** The first line from [from] on, going by [step], that is not deleted. */
    fun kept(from: Int, step: Int): Int? =
        generateSequence(from) { it + step }.takeWhile { it in 0 until lines.count }.firstOrNull { it !in deleted }

    for (seam in seamLines) {
        val above = kept(seam - 1, -1)
        val below = kept(seam, 1)
        val previous = above?.let { lines.lineText(it).trim() }
        val next = below?.let { lines.lineText(it).trim() }
        val opens = previous.isNullOrEmpty() || previous.last() in "{("
        val closes = next == null || next.startsWith("}") || next.startsWith(")")
        when {
            below != null && next == "" && opens -> deleted += below
            above != null && previous == "" && closes -> deleted += above
        }
    }

    return deleted
}
