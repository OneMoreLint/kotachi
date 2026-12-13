package io.github.onemorelint.kotachi

import io.github.onemorelint.kotachi.rules.Finding
import io.github.onemorelint.kotachi.rules.Program
import io.github.onemorelint.kotachi.rules.RULES
import io.github.onemorelint.kotachi.semantic.Directive
import io.github.onemorelint.kotachi.semantic.Pos
import java.nio.file.Files
import java.nio.file.Path
import java.util.TreeMap
import java.util.TreeSet

/** Something kotachi tells the user that is not a finding and never changes the exit code. */
data class Note(val pos: Pos?, val message: String)

data class Triaged(val active: List<Finding>, val suppressed: Int, val notes: List<Note>)

/** The `@Suppress` id prefix that names a kotachi rule: `@Suppress("kotachi:unwired-code")`. */
const val SUPPRESS_PREFIX = "kotachi:"

/**
 * Applies `// kotachi-ignore[rule]: reason` (next declaration or code line),
 * `// kotachi-ignore-file[rule]: reason` (whole file, or the directory for `wide-directory`) and
 * `@Suppress("kotachi:rule")` with a comment next to it (the annotated declaration, expression or
 * file). One without a reason is ignored with a note; one that silences nothing is reported as
 * unused.
 */
class InlineSuppressions(private val program: Program, private val enabledRules: Set<String>) {
    /** A directive or an annotation: where it is, how notes name it, and which findings it covers. */
    private class Silencer(
        val pos: Pos,
        val label: String,
        val rules: List<String>,
        val reason: String?,
        val reasonHint: String,
        val covers: (Finding) -> Boolean,
    )

    fun apply(findings: List<Finding>): Triaged {
        val notes = ArrayList<Note>()
        val used = TreeSet<Pos>()
        val valid = ArrayList<Silencer>()
        for (silencer in directives() + annotations()) {
            val problem = problem(silencer)
            if (problem != null) {
                notes += Note(silencer.pos, problem)
            } else {
                valid += silencer
            }
        }

        val active = ArrayList<Finding>()
        var suppressed = 0
        for (finding in findings) {
            val match = valid.firstOrNull { finding.rule.name in it.rules && it.covers(finding) }
            if (match != null) {
                used += match.pos
                suppressed++
            } else {
                active += finding
            }
        }

        for (silencer in valid) {
            if (silencer.pos !in used && silencer.rules.any { it in enabledRules }) {
                notes += Note(silencer.pos, "unused ${silencer.label}: nothing here is reported any more; remove it")
            }
        }

        return Triaged(active, suppressed, notes.sortedWith(compareBy({ it.pos }, { it.message })))
    }

    private fun directives(): List<Silencer> = program.files.values.flatMap { it.directives }.map { directive ->
        Silencer(
            pos = directive.pos,
            label = "kotachi-ignore[${directive.rules.joinToString(",")}]",
            rules = directive.rules,
            reason = directive.reason,
            reasonHint = "write `: <why>` after it",
        ) { finding -> coversDirective(directive, finding) }
    }

    private fun annotations(): List<Silencer> = program.suppressions.values.mapNotNull { suppression ->
        val rules = suppression.ids.filter { it.startsWith(SUPPRESS_PREFIX) }.map { it.removePrefix(SUPPRESS_PREFIX) }
        if (rules.isEmpty()) {
            return@mapNotNull null
        }

        val covers = suppression.covers
        Silencer(
            pos = suppression.pos,
            label = rules.joinToString(", ", "@Suppress(", ")") { "\"$SUPPRESS_PREFIX$it\"" },
            rules = rules,
            reason = suppression.reason,
            reasonHint = "put a comment saying why on the line above it",
        ) { finding -> finding.pos.file == covers.file && startsWithin(finding.pos, covers) }
    }

    /** Why a silencer is ignored, or null when it is valid. */
    private fun problem(silencer: Silencer): String? {
        val unknown = silencer.rules.filter { name -> RULES.none { it.meta.name == name } }
        return when {
            silencer.rules.isEmpty() ->
                "kotachi-ignore names no rule and is ignored; write `kotachi-ignore[<rule>]: <reason>`"

            unknown.isNotEmpty() ->
                "${silencer.label} names unknown rule ${unknown.joinToString(", ") { "`$it`" }} and is ignored"

            silencer.reason == null -> "${silencer.label} has no reason and is ignored; ${silencer.reasonHint}"

            else -> null
        }
    }

    private fun startsWithin(pos: Pos, range: Pos): Boolean {
        val afterStart = pos.line > range.line || (pos.line == range.line && pos.col >= range.col)
        val beforeEnd = pos.line < range.endLine || (pos.line == range.endLine && pos.col <= range.endCol)
        return afterStart && beforeEnd
    }

    private fun coversDirective(directive: Directive, finding: Finding): Boolean {
        if (directive.scope == "file") {
            if (finding.pos.file == directive.pos.file) {
                return true
            }

            return finding.rule.name == "wide-directory" &&
                finding.pos.file.substringBeforeLast('/', "") == directive.pos.file.substringBeforeLast('/', "")
        }

        return finding.pos.file == directive.pos.file && finding.pos.line in directive.startLine..directive.endLine
    }
}

/** Reads project files once for diagnostic snippets. */
class SourceCache(private val root: Path) {
    private val cache = TreeMap<String, List<String>?>()

    fun lines(file: String): List<String>? = cache.getOrPut(file) {
        val path = root.resolve(file)
        runCatching { Files.readAllLines(path) }.getOrNull()
    }
}
