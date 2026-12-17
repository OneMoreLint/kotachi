package io.pfaulabs.kotachi.rules

import io.pfaulabs.kotachi.semantic.Decl
import io.pfaulabs.kotachi.semantic.DeclKind
import io.pfaulabs.kotachi.semantic.Ref
import java.util.SortedSet
import java.util.TreeMap
import java.util.TreeSet

/**
 * Mark-and-sweep reachability from real roots. A live member keeps its class alive; a live
 * class does not keep its members alive. Dead declarations that only reference each other
 * are reported once per cluster.
 */
object UnwiredCode : Rule {
    override val meta = RuleMeta(
        name = "unwired-code",
        category = "Dead code",
        profile = Profile.SLOP,
        severity = Severity.ERROR,
        summary = "Production declarations no entry point reaches (one finding per dead cluster), " +
            "or reached only from tests.",
        fix = "delete the dead cluster, or wire it in from production code",
    )

    /** `@Suppress` ids that mean "this is unused on purpose". */
    val DEAD_CODE_SUPPRESSIONS: Set<String> = setOf(
        "unused",
        "UNUSED",
        "UnusedPrivateMember",
        "UnusedPrivateProperty",
        "UnusedPrivateClass",
        "UnusedPrivateFunction",
    )

    override fun check(program: Program): List<Finding> {
        val roots = Roots(program)
        val prodLive = reach(program, roots, includeTests = false, honorSuppressions = true)
        val allLive = reach(program, roots, includeTests = true, honorSuppressions = true)
        val candidates = program.decls.values.filter { isCandidate(roots, it) }
        val dead = candidates.filter { it.key !in allLive }.mapTo(TreeSet()) { it.key }
        val testOnly = candidates.filter { it.key in allLive && it.key !in prodLive }.mapTo(TreeSet()) { it.key }

        val findings = ArrayList<Finding>()
        findings += deadClusters(program, dead, roots)
        findings += testOnlyFindings(program, testOnly)
        findings += blanketSuppressions(program, roots, prodLive)

        return findings
    }

    /** Declarations production code reaches from its entry points; tests left out. */
    fun productionLive(program: Program): SortedSet<String> =
        reach(program, Roots(program), includeTests = false, honorSuppressions = true)

    private fun isCandidate(roots: Roots, decl: Decl): Boolean {
        val program = roots.program
        if (program.isTest(decl) || program.isGenerated(decl)) {
            return false
        }

        if (decl.kind == DeclKind.ENUM_ENTRY || decl.kind == DeclKind.COMPANION) {
            return false
        }

        if ("ctor-property" in decl.flags && decl.key !in roots.plainCtorProperties) {
            return false
        }

        // An `actual` stands for its `expect` too (they share a key), so it is reported when neither is used.
        val skipFlags = setOf("override", "operator", "external")
        return decl.flags.none { it in skipFlags }
    }

    private fun reach(
        program: Program,
        roots: Roots,
        includeTests: Boolean,
        honorSuppressions: Boolean,
    ): SortedSet<String> {
        val live = TreeSet<String>()
        val work = ArrayDeque<String>()

        fun mark(key: String) {
            if (key in program.decls && live.add(key)) {
                work.addLast(key)
            }
        }

        for (decl in program.decls.values) {
            if (decl.key in roots.reasons) {
                mark(decl.key)
            }

            if (includeTests && program.isTest(decl)) {
                mark(decl.key)
            }

            if (honorSuppressions && roots.suppressed(decl)) {
                mark(decl.key)
            }
        }

        for (ref in program.facts.refs) {
            if (ref.from == null && program.isUse(ref) && (includeTests || !program.isTestRef(ref))) {
                mark(ref.to)
            }
        }

        var beanTargetsByName: Map<String, Set<String>>? = null
        while (work.isNotEmpty()) {
            val key = work.removeFirst()
            val decl = program.decls.getValue(key)
            decl.parent?.let { mark(it) }
            val generated = program.isGenerated(decl)
            for (ref in program.outgoing[key].orEmpty()) {
                // A named argument (`Window(title = ...)`) passes a value in; it reads nothing.
                val uses =
                    program.isUse(ref) && "argument-name" !in ref.flags && (includeTests || !program.isTestRef(ref))
                if (uses && !(generated && roots.usableOnlyByName(ref.to))) {
                    mark(ref.to)
                }
            }

            for (overridden in decl.overrides) mark(overridden)
            for (overrider in program.overriders[key].orEmpty()) {
                val parent = program.decls[overrider]?.parent
                if (parent == null || parent in live) {
                    mark(overrider)
                }
            }

            for (generatedSub in roots.generatedSubtypes[key].orEmpty()) {
                mark(generatedSub)
            }

            beanTargetsByName = enqueueAnnotationTargets(program, roots, decl, beanTargetsByName, ::mark)
            enqueueChildMembers(program, roots, decl, live, ::mark)
        }

        return live
    }

    // ---------------------------------------------------------------------- dead

    private fun deadClusters(program: Program, dead: SortedSet<String>, roots: Roots): List<Finding> {
        // Fold members into their outermost dead ancestor: a dead class is reported with its members.
        fun top(key: String): String {
            var current = key
            while (true) {
                val parent = program.decls[current]?.parent ?: return current
                if (parent !in dead) {
                    return current
                }

                current = parent
            }
        }

        val tops = dead.mapTo(TreeSet()) { top(it) }
        val folded = TreeMap<String, MutableList<String>>()
        for (key in dead) {
            val t = top(key)
            if (t != key) {
                folded.getOrPut(t) { ArrayList() }.add(key)
            }
        }

        val unionFind = TreeMap<String, String>()
        tops.forEach { unionFind[it] = it }

        fun find(key: String): String {
            var current = key
            while (unionFind.getValue(current) != current) current = unionFind.getValue(current)
            return current
        }

        fun union(a: String, b: String) {
            val ra = find(a)
            val rb = find(b)
            if (ra == rb) {
                return
            }

            if (ra < rb) {
                unionFind[rb] = ra
            } else {
                unionFind[ra] = rb
            }
        }

        val internalRefs = TreeMap<String, MutableList<Ref>>()
        for (key in dead) {
            for (ref in program.outgoing[key].orEmpty()) {
                if (!program.isUse(ref) || ref.to !in dead) {
                    continue
                }

                val from = top(key)
                val to = top(ref.to)
                if (from == to) {
                    continue
                }

                union(from, to)
                internalRefs.getOrPut(to) { ArrayList() }.add(ref)
            }
        }

        val clusters = TreeMap<String, TreeSet<String>>()
        for (t in tops) clusters.getOrPut(find(t)) { TreeSet() }.add(t)

        val findings = ArrayList<Finding>()
        for (members in clusters.values) {
            val decls = members.map { program.decls.getValue(it) }
            if (decls.size == 1 && decls[0].visibility == "private" && folded[decls[0].key].isNullOrEmpty()) {
                // A lone unused private declaration is the compiler's and detekt's job.
                continue
            }

            val anchor = decls
                .sortedWith(compareBy({ internalRefs[it.key].orEmpty().isNotEmpty() }, { it.pos }))
                .first()
            findings += deadFinding(program, anchor, decls, folded, internalRefs, roots)
        }

        return findings
    }

    private fun deadFinding(
        program: Program,
        anchor: Decl,
        members: List<Decl>,
        folded: Map<String, List<String>>,
        internalRefs: Map<String, List<Ref>>,
        roots: Roots,
    ): Finding {
        val name = describe(program, anchor)
        val nested = members.sumOf { folded[it.key].orEmpty().size }
        val nestedNote = if (nested > 0) " (with ${plural(nested, "member")})" else ""
        val message = if (members.size == 1) {
            "$name is never used: nothing reachable from an entry point refers to it$nestedNote"
        } else {
            "$name and ${plural(members.size - 1, "more declaration")} are never used: " +
                "only dead code refers to them$nestedNote"
        }
        val evidence = ArrayList<String>()
        evidence += "entry points considered: ${rootSummary(program, roots)}"
        if (members.size > 1) {
            val listed = members.sortedBy { it.pos }
            for (member in listed.take(MAX_LISTED)) {
                val via = internalRefs[member.key].orEmpty().firstOrNull()
                val viaText = via?.from?.let { from -> program.decls[from] }?.let {
                    " (used only by `${program.displayName(it)}` at ${via.pos})"
                }.orEmpty()
                evidence += "cluster member ${describe(program, member)} at ${member.pos}$viaText"
            }

            if (listed.size > MAX_LISTED) {
                evidence += "and ${listed.size - MAX_LISTED} more cluster members"
            }
        }

        for (member in members) {
            val nestedKeys = folded[member.key].orEmpty()
            if (nestedKeys.isNotEmpty()) {
                val names = listed(nestedKeys.map { "`${program.decls.getValue(it).name}`" }, MAX_LISTED)
                evidence += "members of `${member.name}` that go with it: $names"
            }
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
            evidence = evidence,
            fix = fix,
            legitIf = deadLegitIf(program, anchor),
            autofix = if (deletable) Autofix.Delete(members.map { it.key }) else null,
        )
    }

    private fun rootSummary(program: Program, roots: Roots): String {
        val byReason = TreeMap<String, MutableList<Decl>>()
        for ((key, reason) in roots.reasons) {
            val decl = program.decls.getValue(key)
            if (decl.parent != null && decl.parent in roots.reasons) {
                continue
            }

            byReason.getOrPut(reason) { ArrayList() }.add(decl)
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

            if (decl.annotations.any { it.endsWith(".VisibleForTesting") }) {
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

        val prodLiveWithout = reach(program, roots, includeTests = false, honorSuppressions = false)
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

    private const val MAX_LISTED = 5
}

fun plural(count: Int, noun: String): String = if (count == 1) "1 $noun" else "$count ${pluralNoun(noun)}"

private fun pluralNoun(noun: String): String = when {
    noun.endsWith("y") && !noun.endsWith("ey") -> noun.dropLast(1) + "ies"
    noun.endsWith("s") || noun.endsWith("sh") || noun.endsWith("ch") -> noun + "es"
    else -> noun + "s"
}

private fun enqueueAnnotationTargets(
    program: Program,
    roots: Roots,
    decl: Decl,
    beanTargetsByName: Map<String, Set<String>>?,
    mark: (String) -> Unit,
): Map<String, Set<String>>? {
    if (decl.annotationUses.isEmpty()) {
        return beanTargetsByName
    }

    AnnotationRefResolver.enqueueMemberRefs(program, decl) { targetKey ->
        roots.reasons.putIfAbsent(targetKey, "annotation reference")
        mark(targetKey)
    }
    return AnnotationRefResolver.enqueueExprRefs(program, decl, beanTargetsByName) { targetKey ->
        roots.reasons.putIfAbsent(targetKey, "annotation expression")
        mark(targetKey)
    }
}

private fun enqueueChildMembers(
    program: Program,
    roots: Roots,
    decl: Decl,
    live: Set<String>,
    mark: (String) -> Unit,
) {
    val directGraphqlFields = if (decl.kind in TYPE_KINDS) {
        program.graphqlTypeFields[decl.name].orEmpty()
    } else {
        emptySet()
    }
    val reason = roots.reasons[decl.key]
    val rootOverridesLive = reason != null && reason != INSTANTIATED && !program.isGenerated(decl)
    for (child in program.children[decl.key].orEmpty()) {
        val member = program.decls.getValue(child)
        // A class invoked through an external boundary (entry point, SPI, Java) is used through its supertypes.
        // DI-instantiated beans and generated adapters only keep overrides of live or external supertypes alive.
        val frameworkUse = rootOverridesLive && "override" in member.flags
        val graphqlUse = program.allGraphqlFields.isNotEmpty() &&
            matchesGraphqlField(member, program.allGraphqlFields, directGraphqlFields)
        val alongWith = child in roots.selfRegistering || child in roots.deferred ||
            comesAliveWithParent(roots, member, live)
        if (frameworkUse || graphqlUse || alongWith) {
            mark(child)
        }
    }
}

private fun comesAliveWithParent(roots: Roots, member: Decl, live: Set<String>): Boolean =
    member.kind == DeclKind.ENUM_ENTRY ||
        member.kind == DeclKind.COMPANION ||
        ("ctor-property" in member.flags && member.key !in roots.plainCtorProperties) ||
        "operator" in member.flags ||
        member.overrides.any { it.startsWith("ext|") || it in live }

private fun matchesGraphqlField(
    member: Decl,
    allGraphqlFields: Set<String>,
    directGraphqlFields: Set<String>,
): Boolean {
    if (member.visibility == "private") {
        return false
    }

    val name = member.name
    if (member.kind == DeclKind.PROPERTY) {
        return name in directGraphqlFields || (member.visibility == "public" && name in allGraphqlFields)
    }

    if (member.kind != DeclKind.FUN || member.visibility != "public") {
        return false
    }

    if (member.params.isEmpty() && member.returnType != null && member.returnType != "kotlin.Unit") {
        return name in allGraphqlFields ||
            matchesPrefixedProperty(name, "get", allGraphqlFields) ||
            matchesPrefixedProperty(name, "is", allGraphqlFields)
    }

    return member.params.size == 1 && matchesPrefixedProperty(name, "set", allGraphqlFields)
}

private fun matchesPrefixedProperty(methodName: String, prefix: String, fieldNames: Set<String>): Boolean {
    if (methodName.length <= prefix.length || !methodName.startsWith(prefix)) {
        return false
    }

    val first = methodName[prefix.length]
    if (!first.isUpperCase()) {
        return false
    }

    val rest = methodName.substring(prefix.length)
    val prop = first.lowercaseChar() + rest.substring(1)
    return prop in fieldNames || rest in fieldNames
}

private fun deadLegitIf(program: Program, anchor: Decl): String {
    val customAnnos = program.customAnnotations(anchor)
    if (customAnnos.isNotEmpty()) {
        val quoted = customAnnos.joinToString(", ") { "\"$it\"" }
        val key = if (anchor.kind in TYPE_KINDS) "entry_annotations" else "binding_annotations"
        return "invoked by a custom framework annotation ($quoted) — add it to `[models.roots] $key` " +
            "in `kotachi.toml`, or add `// kotachi-ignore[unwired-code]: <who calls it>` above it"
    }

    return "code kotachi cannot see calls it (reflection, a framework, an annotation attribute via " +
        "`[models.roots] member_ref_attributes` in `kotachi.toml`, or another build); " +
        "then add `// kotachi-ignore[unwired-code]: <who calls it>` above it"
}
