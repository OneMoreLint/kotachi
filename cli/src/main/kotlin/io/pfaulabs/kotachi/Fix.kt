package io.pfaulabs.kotachi

import io.pfaulabs.kotachi.rules.Autofix
import io.pfaulabs.kotachi.rules.FINDING_ORDER
import io.pfaulabs.kotachi.rules.Finding
import io.pfaulabs.kotachi.rules.plural
import io.pfaulabs.kotachi.semantic.Extractor
import io.pfaulabs.kotachi.semantic.NullWarning
import io.pfaulabs.kotachi.semantic.Pos
import io.pfaulabs.kotachi.semantic.UnitModel
import java.io.IOException
import java.io.PrintStream
import java.nio.file.Path
import java.util.TreeMap
import java.util.TreeSet

/** `kotachi fix`'s own options, next to the [Options] it shares with `check`. */
internal data class FixOptions(val dryRun: Boolean = false, val allowDirty: Boolean = false)

/** The edits of one finding, or of one unused suppression: they go in, or back out, together. */
internal class Change(val rule: String?, val at: Pos, val label: String, val edits: List<TextEdit>)

/** Counts in the summary line up in a column this wide. */
private const val COUNT_WIDTH = 5

/** Rounds of follow-up edits: removing a `?.` can make the `?:` after it needless in turn. */
private const val FOLLOW_UP_ROUNDS = 4

/** Fixes run in this order, so that a deletion takes the lines a smaller fix in them would change. */
private fun fixOrder(autofix: Autofix): Int = when (autofix) {
    is Autofix.Delete -> 0
    is Autofix.DeleteWriteOnly -> 1
    is Autofix.NonNull -> 2
}

/**
 * Makes the mechanical changes the findings of the selected rules ask for, checks that the result still
 * compiles under kotachi's frontend, backs out (by bisection) the changes that break it, and reports what it
 * did and what is left.
 */
internal fun fix(options: Options, fixing: FixOptions, out: PrintStream, err: PrintStream = System.err): Int {
    val session = openSession(options, err) { root ->
        if (!fixing.allowDirty) {
            requireCleanTree(root)
        }
    }
    return fix(session, fixing, viaPlugin = options.model != null, out, err)
}

/** [fix] on a build whose model is loaded. */
internal fun fix(session: Session, fixing: FixOptions, viaPlugin: Boolean, out: PrintStream, err: PrintStream): Int {
    val before = when (val analysis = session.analyze(err)) {
        is Analysis.Failed -> {
            err.print(analysis.report)
            return EXIT_ERROR
        }

        is Analysis.Done -> analysis
    }

    val sources = Sources(session.root)
    val active = before.triaged.active.filter { it.fingerprint !in session.accepted }
    val plan = plan(Planner(before.program, sources), active, before.triaged.notes)
    val fileToUnit = before.program.facts.files.associate { it.path to it.unit }
    val fixer = Fixer(session, sources, before.warnings, fileToUnit)
    val fixed = try {
        val kept = fixer.keep(plan.changes, emptyList())
        val after = if (kept.isEmpty()) {
            sources.restore()
            before
        } else {
            fixer.apply(kept, err)
        }
        if (fixing.dryRun) {
            sources.restore()
        }

        Fixed(
            applied = kept,
            broken = fixer.broken,
            unmatched = plan.unmatched,
            followUps = fixer.followUps(kept),
            left = after.triaged.active.filter { it.fingerprint !in session.accepted },
        )
    } catch (@Suppress("TooGenericExceptionCaught") e: Throwable) {
        // Whatever stops the fix halfway, the files go back as they were.
        sources.restore()
        throw e
    }

    out.print(render(fixed, fixing.dryRun, viaPlugin))
    return if (fixed.left.isEmpty()) EXIT_CLEAN else EXIT_FINDINGS
}

/** Refuses a work tree with uncommitted changes, so that the fixes can be reviewed and undone with git. */
private fun requireCleanTree(root: Path) {
    val status = try {
        runProcess(listOf("git", "status", "--porcelain", "--untracked-files=no", "--", "."), root)
    } catch (_: IOException) {
        null
    }
    // A build in a directory git ignores is not under version control either.
    val ignored = try {
        runProcess(listOf("git", "check-ignore", "-q", "."), root).exitCode == 0
    } catch (_: IOException) {
        false
    }
    if (status == null || status.exitCode != 0 || ignored) {
        throw ToolError("git does not track $root, so the fixes could not be undone; pass --allow-dirty to fix anyway")
    }

    if (status.stdout.isNotBlank()) {
        throw ToolError(
            "the work tree has uncommitted changes; commit or stash them so the fixes can be reviewed apart, " +
                "or pass --allow-dirty:\n${status.stdout.trimEnd()}",
        )
    }
}

private class Plan(val changes: List<Change>, val unmatched: List<Change>)

/**
 * The changes to try: one per fixable finding and unused suppression, minus those kotachi cannot edit and
 * those whose lines a change before them already edits. One inside a deletion goes without a word: it
 * goes with the deleted lines.
 */
private fun plan(planner: Planner, findings: List<Finding>, notes: List<Note>): Plan {
    val proposed = ArrayList<Pair<Change, Boolean>>()
    val ordered = findings.mapNotNull { finding -> finding.autofix?.let { finding to it } }
        .sortedWith(compareBy<Pair<Finding, Autofix>> { fixOrder(it.second) }.thenBy(FINDING_ORDER) { it.first })
    for ((finding, _) in ordered) {
        val label = "${finding.pos}: ${finding.rule.name}: ${finding.message}"
        val edits = planner.plan(finding)
        proposed += Change(finding.rule.name, finding.pos, label, edits.orEmpty()) to (edits != null)
    }

    for (note in notes) {
        val unused = note.unused ?: continue
        val label = "${unused.pos}: unused suppression"
        val edits = planner.plan(unused)
        proposed += Change(null, unused.pos, label, edits.orEmpty()) to (edits != null)
    }

    return choose(proposed)
}

/** Of the [proposed] changes, in order, those that edit what no change before them edits. */
private fun choose(proposed: List<Pair<Change, Boolean>>): Plan {
    val taken = TreeMap<String, MutableList<TextEdit>>()
    val changes = ArrayList<Change>()
    val unmatched = ArrayList<Change>()
    for ((change, editable) in proposed) {
        if (!editable) {
            unmatched += change
            continue
        }

        val clashes = change.edits.filter { edit ->
            taken[edit.file].orEmpty().any { it != edit && it.overlaps(edit) }
        }
        val inDeletion = clashes.isNotEmpty() && change.edits.all { edit ->
            taken[edit.file].orEmpty().any { it.text.isEmpty() && it.start <= edit.start && edit.end <= it.end }
        }
        when {
            inDeletion -> Unit

            clashes.isNotEmpty() -> unmatched += change

            else -> {
                changes += change
                for (edit in change.edits) {
                    taken.getOrPut(edit.file) { ArrayList() } += edit
                }
            }
        }
    }

    return Plan(changes, unmatched)
}

/** A compiler warning by file, kind and offset into the file's text. */
private data class Located(val file: String, val factory: String, val offset: Int)

/** The files as a set of changes leaves them, and how offsets of the original texts moved. */
private class Draft(private val sources: Sources) {
    /** The changed files' texts; null for a file the changes emptied, which goes. */
    val texts = TreeMap<String, String?>()
    private val spans = TreeMap<String, MutableList<List<Span>>>()

    fun text(file: String): String? = if (file in texts) texts[file] else sources.original(file)

    fun apply(edits: List<TextEdit>) {
        for ((file, fileEdits) in edits.groupBy { it.file }.toSortedMap()) {
            val text = text(file) ?: continue
            val edited = applyEdits(text, fileEdits)
            spans.getOrPut(file) { ArrayList() }.addAll(edited.spans)
            texts[file] = if (hasNoCode(edited.text) && !hasNoCode(text)) null else edited.text
        }
    }

    /** Where an offset of the original text of [file] is now; null if the changes removed it. */
    fun map(file: String, offset: Int): Int? {
        var at: Int? = offset
        for (layer in spans[file].orEmpty()) {
            at = at?.let { mapOffset(it, layer) }
        }

        return at
    }
}

/** Applies sets of changes, checks them with kotachi's frontend, and keeps the largest set that compiles. */
private class Fixer(
    private val session: Session,
    private val sources: Sources,
    warnings: List<NullWarning>,
    private val fileToUnit: Map<String, String>,
) {
    private sealed interface Verdict {
        class Good(val draft: Draft, val followUps: Int) : Verdict

        class Bad(val reason: String) : Verdict
    }

    private val jdk = jdkOf(session.loaded)
    private val dependents: Map<String, Set<String>> = buildDependents(session.loaded.model.units)

    /** The null warnings the code had before the fix: only the ones the fix brings up are its to resolve. */
    private val existing: List<Located> = warnings.mapNotNull { warning ->
        val text = sources.original(warning.pos.file) ?: return@mapNotNull null
        Located(warning.pos.file, warning.factory, Lines(text).start(warning.pos))
    }

    /** Changes that broke the build on their own, with why. */
    val broken = ArrayList<Pair<Change, String>>()

    private var lastGood: Pair<List<Change>, Verdict.Good>? = null

    /** Of [candidates], the ones that compile together with [accepted]; the others go to [broken]. */
    fun keep(candidates: List<Change>, accepted: List<Change>): List<Change> {
        if (candidates.isEmpty()) {
            return emptyList()
        }

        val all = accepted + candidates
        session.progress.say("checking that ${plural(all.size, "change")} compile")
        when (val verdict = verify(all)) {
            is Verdict.Good -> return candidates

            is Verdict.Bad -> {
                if (candidates.size == 1) {
                    broken += candidates.single() to verdict.reason
                    return emptyList()
                }
            }
        }

        val half = candidates.size / 2
        val first = keep(candidates.subList(0, half), accepted)
        return first + keep(candidates.subList(half, candidates.size), accepted + first)
    }

    fun followUps(kept: List<Change>): Int = lastGood?.takeIf { it.first == kept }?.second?.followUps ?: 0

    /** Writes [kept] for good and analyzes the result, for what is left. */
    fun apply(kept: List<Change>, err: PrintStream): Analysis.Done {
        val good = lastGood?.takeIf { it.first == kept }?.second
            ?: (verify(kept) as? Verdict.Good)
            ?: error("the changes kotachi kept no longer compile together")
        lastGood = kept to good
        sources.write(good.draft.texts)
        session.progress.say("analyzing the fixed code")
        return when (val analysis = session.analyze(err)) {
            is Analysis.Done -> analysis

            is Analysis.Failed -> {
                err.print(analysis.report)
                throw ToolError("the fixed code does not analyze; kotachi put every file back")
            }
        }
    }

    private fun verify(changes: List<Change>): Verdict {
        val draft = Draft(sources)
        draft.apply(changes.flatMap { it.edits })
        var followUps = 0
        for (round in 0..FOLLOW_UP_ROUNDS) {
            sources.write(draft.texts)
            val diagnosis = Extractor(session.loaded.model, jdk).diagnose(affectedUnits(draft.texts.keys))
            diagnosis.errors.firstOrNull()?.let { return Verdict.Bad("${it.pos}: ${it.message}") }
            val fresh = fresh(diagnosis.warnings, draft)
            if (fresh.isEmpty()) {
                val good = Verdict.Good(draft, followUps)
                lastGood = changes to good
                return good
            }

            val edits = fresh.map { warning ->
                val edit = draft.text(warning.pos.file)?.let { followUp(warning, it) }
                edit?.takeIf { round < FOLLOW_UP_ROUNDS } ?: return Verdict.Bad(
                    "${warning.pos}: the null check `${snippet(draft, warning)}` would be left senseless " +
                        "(${warning.factory}); rewrite it by hand",
                )
            }
            draft.apply(edits)
            followUps += edits.size
        }

        error("unreachable: the last round returns")
    }

    /** Units that own [files] (including shared common roots) and every unit that depends on them. */
    private fun affectedUnits(files: Set<String>): Set<String>? {
        val affected = TreeSet<String>()
        val queue = ArrayDeque<String>()
        for (file in files) {
            val owner = fileToUnit[file] ?: return null
            if (affected.add(owner)) {
                queue.addLast(owner)
            }

            for (unit in session.loaded.model.units) {
                val inCommon = unit.commonRoots.any { level -> level.any { file.startsWith("$it/") } }
                if (inCommon && affected.add(unit.id)) {
                    queue.addLast(unit.id)
                }
            }
        }

        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            for (dependent in dependents[current].orEmpty()) {
                if (affected.add(dependent)) {
                    queue.addLast(dependent)
                }
            }
        }

        return affected
    }

    /** The warnings the changes brought up: those not at the place, now, of one the code had before. */
    private fun fresh(warnings: List<NullWarning>, draft: Draft): List<NullWarning> {
        val expected = TreeMap<String, Int>()
        for (warning in existing) {
            val at = draft.map(warning.file, warning.offset) ?: continue
            expected.merge("${warning.file}\u0000${warning.factory}\u0000$at", 1, Int::plus)
        }

        return warnings.filter { warning ->
            val text = draft.text(warning.pos.file) ?: return@filter true
            val key = "${warning.pos.file}\u0000${warning.factory}\u0000${Lines(text).start(warning.pos)}"
            val left = expected[key] ?: 0
            expected[key] = left - 1
            left <= 0
        }
    }

    private fun snippet(draft: Draft, warning: NullWarning): String {
        val text = draft.text(warning.pos.file) ?: return ""
        val lines = Lines(text)
        return text.substring(lines.start(warning.pos), lines.end(warning.pos)).lines().first().trim()
    }
}

private class Fixed(
    val applied: List<Change>,
    val broken: List<Pair<Change, String>>,
    val unmatched: List<Change>,
    val followUps: Int,
    val left: List<Finding>,
)

/** The summary `kotachi fix` prints. */
private fun render(fixed: Fixed, dryRun: Boolean, viaPlugin: Boolean): String {
    val out = StringBuilder()
    val findings = fixed.applied.filter { it.rule != null }
    val suppressions = fixed.applied.size - findings.size
    val files = findings.flatMap { change -> change.edits.map { it.file } }.toSortedSet().size
    val (fix, remove) = if (dryRun) "would fix" to "would remove" else "fixed" to "removed"
    out.append("kotachi: $fix ${plural(findings.size, "finding")}")
    if (files > 0) {
        out.append(" in ${plural(files, "file")}")
    }
    out.append('\n')
    out.append(byRule(findings.mapNotNull { it.rule }))

    if (suppressions > 0) {
        out.append("kotachi: $remove ${plural(suppressions, "unused suppression")}\n")
    }

    if (fixed.followUps > 0) {
        out.append(
            "kotachi: $remove ${plural(fixed.followUps, "null check")} the non-null types made needless " +
                "(`?.` to `.`, `!!`, `?: …`)\n",
        )
    }

    if (fixed.broken.isNotEmpty()) {
        out.append("kotachi: left ${left(fixed.broken.size)}: the fix breaks the build\n")
        for ((change, reason) in fixed.broken.sortedBy { it.first.at }) {
            out.append("  ${change.label}\n      $reason\n")
        }
    }

    if (fixed.unmatched.isNotEmpty()) {
        out.append(
            "kotachi: left ${left(fixed.unmatched.size)}: the code is not in a shape kotachi can edit, " +
                "or another fix changes the same lines\n",
        )
        for (change in fixed.unmatched.sortedBy { it.at }) {
            out.append("  ${change.label}\n")
        }
    }

    if (fixed.left.isEmpty()) {
        out.append("kotachi: no findings left\n")
    } else {
        val check = if (viaPlugin) "the `kotachiCheck` task" else "`kotachi check`"
        out.append(
            "kotachi: ${plural(fixed.left.size, "finding")} left that kotachi could not fix by itself; " +
                "$check lists them\n",
        )
        out.append(byRule(fixed.left.map { it.rule.name }))
    }

    return out.toString()
}

private fun left(count: Int): String =
    if (count == 1) "1 fixable finding as it was" else "$count fixable findings as they were"

/** A line per rule with how many of [rules] name it. */
private fun byRule(rules: List<String>): String =
    rules.groupingBy { it }.eachCount().toSortedMap().entries.joinToString("") { (rule, count) ->
        "  ${count.toString().padStart(COUNT_WIDTH)}  $rule\n"
    }

private fun buildDependents(units: List<UnitModel>): Map<String, Set<String>> {
    val map = TreeMap<String, TreeSet<String>>()
    for (unit in units) {
        for (dep in (unit.dependencies + unit.friends).toSortedSet()) {
            map.getOrPut(dep) { TreeSet() }.add(unit.id)
        }
    }

    return map
}
