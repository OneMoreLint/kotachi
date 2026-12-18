package io.pfaulabs.kotachi.rules

import io.pfaulabs.kotachi.semantic.Decl
import io.pfaulabs.kotachi.semantic.DeclKind
import io.pfaulabs.kotachi.semantic.Ref
import java.util.HashMap // determinism: lookup only
import java.util.SortedSet
import java.util.TreeMap
import java.util.TreeSet

/**
 * Mark-and-sweep reachability from real roots. A live member keeps its class alive; a live
 * class does not keep its members alive. Dead declarations that only reference each other
 * are reported once per cluster.
 */
internal object UnwiredCode : Rule {
    override val meta = RuleMeta(
        name = "unwired-code",
        category = "Dead code",
        profile = Profile.SLOP,
        severity = Severity.ERROR,
        summary = "Production declarations no entry point reaches (one finding per dead cluster), " +
            "or reached only from tests.",
        fix = "delete the dead cluster, or wire it in from production code",
    )

    private const val MAX_LISTED = 5

    override fun check(program: Program): List<Finding> {
        val roots = program.unwiredRoots
        val prodLive = program.productionLive
        val allLive = Reachability(program, roots).live(includeTests = true, honorSuppressions = true)
        val candidates = program.decls.values.filter { isCandidate(roots, it) }
        val dead = candidates.filter { it.key !in allLive }.mapTo(TreeSet()) { it.key }
        val testOnly = candidates.filter { it.key in allLive && it.key !in prodLive }.mapTo(TreeSet()) { it.key }

        val findings = ArrayList<Finding>()
        findings += deadClusters(program, dead, roots)
        findings += testOnlyFindings(program, testOnly)
        findings += blanketSuppressions(program, roots, prodLive)

        return findings
    }

    private fun isCandidate(roots: Roots, decl: Decl): Boolean {
        if (!roots.program.isProduction(decl)) {
            return false
        }

        if (decl.kind == DeclKind.ENUM_ENTRY || decl.kind == DeclKind.COMPANION) {
            return false
        }

        if (decl.isCtorProperty && decl.key !in roots.plainCtorProperties) {
            return false
        }

        // An `actual` stands for its `expect` too (they share a key), so it is reported when neither is used.
        return !decl.isOverride && "operator" !in decl.flags && "external" !in decl.flags
    }

    // ---------------------------------------------------------------------- dead

    private fun deadClusters(program: Program, dead: Set<String>, roots: Roots): List<Finding> {
        val clusters = buildDeadClusters(program, dead)
        if (clusters.isEmpty()) {
            return emptyList()
        }

        val summary = rootSummary(program, roots)
        return clusters.map { deadFinding(program, it, summary) }
    }

    private fun buildDeadClusters(program: Program, dead: Set<String>): List<DeadCluster> {
        val topByKey = HashMap<String, String>() // determinism: lookup only
        val tops = TreeSet<String>()
        val folded = TreeMap<String, MutableList<String>>()
        for (key in dead) {
            val top = outermostDead(program, dead, key)
            topByKey[key] = top
            tops += top
            if (top != key) {
                folded.getOrPut(top) { ArrayList() }.add(key)
            }
        }

        val uf = UnionFind(tops)
        val internalRefs = linkDeadRefs(program, dead, topByKey, uf)
        val grouped = TreeMap<String, TreeSet<String>>()
        for (top in tops) {
            grouped.getOrPut(uf.find(top)) { TreeSet() }.add(top)
        }

        return grouped.values.mapNotNull { members ->
            val decls = members.map { program.decls.getValue(it) }
            if (decls.size == 1 && decls[0].isPrivate && folded[decls[0].key].isNullOrEmpty()) {
                // A lone unused private declaration is the compiler's and detekt's job.
                return@mapNotNull null
            }

            val anchor = decls
                .sortedWith(compareBy({ internalRefs[it.key].orEmpty().isNotEmpty() }, { it.pos }))
                .first()
            DeadCluster(anchor, decls, folded, internalRefs)
        }
    }

    private fun deadFinding(program: Program, cluster: DeadCluster, rootSummary: String): Finding {
        val anchor = cluster.anchor
        val members = cluster.members
        val name = describe(program, anchor)
        val nested = members.sumOf { cluster.folded[it.key].orEmpty().size }
        val nestedNote = if (nested > 0) " (with ${plural(nested, "member")})" else ""
        val message = if (members.size == 1) {
            "$name is never used: nothing reachable from an entry point refers to it$nestedNote"
        } else {
            "$name and ${plural(members.size - 1, "more declaration")} are never used: " +
                "only dead code refers to them$nestedNote"
        }

        // A constructor property is passed by call sites, and an `actual` without its `expect` breaks the build.
        val deletable = members.all { it.extent != null && "actual" !in it.flags }
        val fix = if (members.size == 1) {
            "delete $name${if (nested > 0) " and its members" else ""}, or wire it in from production code"
        } else {
            val shown = listed(members.sortedBy { it.pos }.map { "`${program.displayName(it)}`" }, MAX_LISTED)
            "delete $shown together, or use $name from production code"
        }
        return Finding(
            rule = meta,
            key = anchor.key,
            message = message,
            pos = anchor.pos,
            evidence = clusterEvidence(program, cluster, rootSummary),
            fix = fix,
            legitIf = deadLegitIf(program, anchor),
            autofix = if (deletable) Autofix.Delete(members.map { it.key }) else null,
        )
    }

    private fun clusterEvidence(program: Program, cluster: DeadCluster, rootSummary: String): List<String> {
        val members = cluster.members
        val evidence = ArrayList<String>()
        evidence += "entry points considered: $rootSummary"
        if (members.size > 1) {
            val listedMembers = members.sortedBy { it.pos }
            for (member in listedMembers.take(MAX_LISTED)) {
                val via = cluster.internalRefs[member.key].orEmpty().firstOrNull()
                val viaText = via?.from?.let { from -> program.decls[from] }?.let {
                    " (used only by `${program.displayName(it)}` at ${via.pos})"
                }.orEmpty()
                evidence += "cluster member ${describe(program, member)} at ${member.pos}$viaText"
            }

            if (listedMembers.size > MAX_LISTED) {
                evidence += "and ${listedMembers.size - MAX_LISTED} more cluster members"
            }
        }

        for (member in members) {
            val nestedKeys = cluster.folded[member.key].orEmpty()
            if (nestedKeys.isNotEmpty()) {
                val names = listed(nestedKeys.map { "`${program.decls.getValue(it).name}`" }, MAX_LISTED)
                evidence += "members of `${member.name}` that go with it: $names"
            }
        }

        return evidence
    }

    private fun rootSummary(program: Program, roots: Roots): String {
        val byReason = TreeMap<String, MutableList<Decl>>()
        for ((key, root) in roots.reasons) {
            val decl = program.decls.getValue(key)
            if (decl.parent != null && decl.parent in roots.reasons) {
                continue
            }

            byReason.getOrPut(root.label) { ArrayList() }.add(decl)
        }

        if (byReason.isEmpty()) {
            return "none (no main function, framework annotation or published API was found)"
        }

        return byReason.entries.joinToString("; ") { (reason, decls) ->
            val first = decls.minBy { it.pos }
            if (decls.size == 1) {
                "$reason `${program.displayName(first)}` at ${first.pos}"
            } else {
                "$reason: ${plural(decls.size, "declaration")}, first `${program.displayName(first)}` at ${first.pos}"
            }
        }
    }

    // ----------------------------------------------------------------- test-only

    private fun testOnlyFindings(program: Program, testOnly: SortedSet<String>): List<Finding> {
        val findings = ArrayList<Finding>()
        for (key in testOnly) {
            val decl = program.decls.getValue(key)
            if (decl.parent != null && decl.parent in testOnly) {
                continue
            }

            if (decl.annotationUses.any { it.fqName.endsWith(".VisibleForTesting") }) {
                continue
            }

            val testRefs = program.incoming[key].orEmpty().filter { program.isUse(it) && program.isTestRef(it) }
            val memberRefs = program.children[key].orEmpty().flatMap { child ->
                program.incoming[child].orEmpty().filter { program.isUse(it) && program.isTestRef(it) }
            }
            val allRefs = (testRefs + memberRefs).sortedBy { it.pos }
            if (allRefs.isEmpty()) {
                continue
            }

            val name = describe(program, decl)
            val shown = listed(allRefs.map { it.pos.toString() }, MAX_LISTED)
            findings += Finding(
                rule = meta,
                key = key,
                message = "$name is only referenced from tests (${plural(allRefs.size, "reference")})",
                pos = decl.pos,
                evidence = listOf(
                    "no production code reachable from an entry point refers to it",
                    "test references: $shown",
                ),
                fix = "move $name into the test source set next to the tests that use it, " +
                    "or use it from production code",
                legitIf = "it is a deliberate test seam; then annotate it `@VisibleForTesting`",
            )
        }

        return findings
    }

    // ------------------------------------------------------- blanket suppressions

    private fun blanketSuppressions(
        program: Program,
        roots: Roots,
        prodLiveWithSuppressions: Set<String>,
    ): List<Finding> {
        val blankets = program.suppressions.values.filter { s ->
            s.scope == "file" && s.reason == null && s.ids.any { it in DEAD_CODE_SUPPRESSIONS }
        }

        if (blankets.isEmpty()) {
            return emptyList()
        }

        val prodLiveWithout = Reachability(program, roots).live(includeTests = false, honorSuppressions = false)
        val findings = ArrayList<Finding>()
        for (suppression in blankets) {
            val hidden = program.decls.values.filter { decl ->
                val parent = decl.parent
                val parentKeptBySuppression =
                    parent != null && parent !in prodLiveWithout && parent in prodLiveWithSuppressions
                suppression.id in decl.suppressedBy && isCandidate(roots, decl) &&
                    decl.key !in prodLiveWithout && !parentKeptBySuppression
            }
            val topHidden = hidden.filter { h -> hidden.none { it.key == h.parent } }
            if (topHidden.isEmpty()) {
                continue
            }

            val ids = suppression.ids.filter { it in DEAD_CODE_SUPPRESSIONS }.joinToString(", ") { "\"$it\"" }
            val shown = listed(topHidden.map { "`${program.displayName(it)}` at ${it.pos}" }, MAX_LISTED)
            findings += Finding(
                rule = meta,
                key = "suppression|${suppression.pos.file}",
                message = "`@file:Suppress($ids)` hides " +
                    "${plural(topHidden.size, "unreachable declaration")} and gives no reason",
                pos = suppression.pos,
                evidence = listOf("hidden: $shown"),
                fix = "delete the hidden declarations, or wire them in and remove the suppression",
                legitIf = "the file is kept for callers kotachi cannot see; " +
                    "then say who in a comment on the line above the annotation",
            )
        }

        return findings
    }

    private fun describe(program: Program, decl: Decl): String {
        val kind = when (decl.kind) {
            DeclKind.CLASS -> "class "
            DeclKind.INTERFACE -> "interface "
            DeclKind.OBJECT -> "object "
            DeclKind.ENUM_CLASS -> "enum class "
            DeclKind.ANNOTATION_CLASS -> "annotation class "
            DeclKind.TYPEALIAS -> "typealias "
            DeclKind.PROPERTY -> "property "
            DeclKind.FUN -> "function "
            else -> ""
        }

        return "$kind`${program.displayName(decl)}`"
    }
}

private class DeadCluster(
    val anchor: Decl,
    val members: List<Decl>,
    val folded: Map<String, List<String>>,
    val internalRefs: Map<String, List<Ref>>,
)

private class UnionFind(keys: Iterable<String>) {
    private val parent = TreeMap<String, String>()

    init {
        for (key in keys) {
            parent[key] = key
        }
    }

    fun find(key: String): String {
        var root = key
        while (parent.getValue(root) != root) {
            root = parent.getValue(root)
        }

        var current = key
        while (current != root) {
            val next = parent.getValue(current)
            parent[current] = root
            current = next
        }

        return root
    }

    fun union(a: String, b: String) {
        val ra = find(a)
        val rb = find(b)
        if (ra == rb) {
            return
        }

        if (ra < rb) {
            parent[rb] = ra
        } else {
            parent[ra] = rb
        }
    }
}

/** Outermost dead ancestor of [key]: folds dead members into their enclosing dead class. */
private fun outermostDead(program: Program, dead: Set<String>, key: String): String {
    var current = key
    while (true) {
        val parent = program.decls[current]?.parent ?: return current
        if (parent !in dead) {
            return current
        }

        current = parent
    }
}

private fun linkDeadRefs(
    program: Program,
    dead: Set<String>,
    topByKey: Map<String, String>,
    uf: UnionFind,
): Map<String, List<Ref>> {
    val internalRefs = TreeMap<String, ArrayList<Ref>>()
    for (key in dead) {
        for (ref in program.outgoing[key].orEmpty()) {
            if (!program.isUse(ref) || ref.to !in dead) {
                continue
            }

            val from = topByKey.getValue(key)
            val to = topByKey.getValue(ref.to)
            if (from == to) {
                continue
            }

            uf.union(from, to)
            internalRefs.getOrPut(to) { ArrayList() }.add(ref)
        }
    }

    return internalRefs
}

private fun deadLegitIf(program: Program, anchor: Decl): String {
    val customAnnos = program.customAnnotations(anchor)
    if (customAnnos.isNotEmpty()) {
        val quoted = customAnnos.joinToString(", ") { "\"$it\"" }
        val key = if (anchor.isType) "entry_annotations" else "binding_annotations"
        return "invoked by a custom framework annotation ($quoted) — add it to `[models.roots] $key` " +
            "in `kotachi.toml`, or add `// kotachi-ignore[unwired-code]: <who calls it>` above it"
    }

    return "code kotachi cannot see calls it (reflection, a framework, an annotation attribute via " +
        "`[models.roots] member_ref_attributes` in `kotachi.toml`, or another build); " +
        "then add `// kotachi-ignore[unwired-code]: <who calls it>` above it"
}
