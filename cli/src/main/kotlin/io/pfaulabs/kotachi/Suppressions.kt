package io.pfaulabs.kotachi

import io.pfaulabs.kotachi.rules.Finding
import io.pfaulabs.kotachi.rules.Program
import io.pfaulabs.kotachi.rules.ruleNamed
import io.pfaulabs.kotachi.semantic.Directive
import io.pfaulabs.kotachi.semantic.Pos
import java.util.TreeSet

/**
 * Something kotachi tells the user that is not a finding and never changes the exit code. [unused] is set
 * on a note about a suppression that silences nothing, for `kotachi fix` to remove.
 */
internal data class Note(val pos: Pos?, val message: String, val unused: UnusedSuppression? = null)

/**
 * A suppression that silences nothing although every rule it names ran: a `kotachi-ignore` comment at
 * [pos], or the `@Suppress` annotation at [pos] when [ids] lists the ids of it to remove.
 */
internal data class UnusedSuppression(val pos: Pos, val ids: List<String>?)

internal data class Triaged(val active: List<Finding>, val suppressed: Int, val notes: List<Note>)

/** The `@Suppress` id prefix that names a kotachi rule: `@Suppress("kotachi:unwired-code")`. */
internal const val SUPPRESS_PREFIX = "kotachi:"

/**
 * Applies `// kotachi-ignore[rule]: reason` (next declaration or code line),
 * `// kotachi-ignore-file[rule]: reason` (whole file, or the directory for `wide-directory`) and
 * `@Suppress("kotachi:rule")` with a comment next to it (the annotated declaration, expression or
 * file). One without a reason is ignored with a note; one that silences nothing is reported as
 * unused.
 */
internal class InlineSuppressions(private val program: Program, private val enabledRules: Set<String>) {
    private data class UsedRule(val pos: Pos, val rule: String) : Comparable<UsedRule> {
        override fun compareTo(other: UsedRule): Int = compareValuesBy(this, other, { it.pos }, { it.rule })
    }

    /** A directive or an [annotation]: where it is, the rules it names, and which findings it covers. */
    private class Silencer(
        val pos: Pos,
        val rules: List<String>,
        val reason: String?,
        val annotation: Boolean,
        val covers: (Finding) -> Boolean,
    ) {
        /** How notes name it. */
        val label: String = labelFor(rules)

        val reasonHint: String =
            if (annotation) "put a comment saying why on the line above it" else "write `: <why>` after it"

        fun labelFor(subset: List<String>): String = if (annotation) {
            subset.joinToString(", ", "@Suppress(", ")") { "\"$SUPPRESS_PREFIX$it\"" }
        } else {
            "kotachi-ignore[${subset.joinToString(",")}]"
        }
    }

    fun apply(findings: List<Finding>): Triaged {
        val (valid, invalidNotes) = validateSilencers()
        val used = TreeSet<UsedRule>()
        val active = ArrayList<Finding>()
        var suppressed = 0
        for (finding in findings) {
            val match = valid.firstOrNull { finding.rule.name in it.rules && it.covers(finding) }
            if (match != null) {
                used += UsedRule(match.pos, finding.rule.name)
                suppressed++
            } else {
                active += finding
            }
        }

        val notes = (invalidNotes + unusedNotes(valid, used)).sortedWith(compareBy({ it.pos }, { it.message }))
        return Triaged(active, suppressed, notes)
    }

    private fun validateSilencers(): Pair<List<Silencer>, List<Note>> {
        val valid = ArrayList<Silencer>()
        val notes = ArrayList<Note>()
        for (silencer in directives() + annotations()) {
            val problem = problem(silencer)
            if (problem != null) {
                notes += Note(silencer.pos, problem)
            } else {
                valid += silencer
            }
        }

        return valid to notes
    }

    private fun unusedNotes(valid: List<Silencer>, used: Set<UsedRule>): List<Note> {
        val notes = ArrayList<Note>()
        for (silencer in valid) {
            val dead = silencer.rules.filter { it in enabledRules && UsedRule(silencer.pos, it) !in used }
            if (dead.isEmpty()) {
                continue
            }

            // A rule that did not run may still need a directive; an annotation can drop individual ids.
            val allDead = dead.size == silencer.rules.size
            val unused = when {
                silencer.annotation -> UnusedSuppression(silencer.pos, dead.map { SUPPRESS_PREFIX + it })
                allDead -> UnusedSuppression(silencer.pos, null)
                else -> null
            }
            val label = if (allDead) silencer.label else silencer.labelFor(dead)
            notes += Note(silencer.pos, "unused $label: nothing here is reported any more; remove it", unused)
        }

        return notes
    }

    private fun directives(): List<Silencer> = program.files.values.flatMap { it.directives }.map { directive ->
        Silencer(directive.pos, directive.rules, directive.reason, annotation = false) { finding ->
            coversDirective(directive, finding)
        }
    }

    private fun annotations(): List<Silencer> = program.suppressions.values.mapNotNull { suppression ->
        val rules = suppression.ids.filter { it.startsWith(SUPPRESS_PREFIX) }.map { it.removePrefix(SUPPRESS_PREFIX) }
        if (rules.isEmpty()) {
            return@mapNotNull null
        }

        val covers = suppression.covers
        Silencer(suppression.pos, rules, suppression.reason, annotation = true) { finding ->
            finding.pos.file == covers.file && startsWithin(finding.pos, covers)
        }
    }

    /** Why a silencer is ignored, or null when it is valid. */
    private fun problem(silencer: Silencer): String? {
        val unknown = silencer.rules.filter { ruleNamed(it) == null }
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
