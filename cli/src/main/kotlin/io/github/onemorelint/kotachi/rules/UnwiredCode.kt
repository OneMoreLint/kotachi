package io.github.onemorelint.kotachi.rules

import io.github.onemorelint.kotachi.semantic.Decl
import io.github.onemorelint.kotachi.semantic.DeclKind
import io.github.onemorelint.kotachi.semantic.Ref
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

    /** Annotations in otherwise inert packages that do make a declaration reachable from outside. */
    private val ROOT_ANNOTATIONS = setOf("kotlin.js.JsExport", "kotlin.jvm.JvmStatic", "kotlin.native.CName")

    override fun check(program: Program): List<Finding> {
        val roots = Roots(program)
        val prodLive = reach(program, roots, includeTests = false, honorSuppressions = true)
        val allLive = reach(program, roots, includeTests = true, honorSuppressions = true)
        val candidates = program.decls.values.filter { isCandidate(program, it) }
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

    fun isCandidate(program: Program, decl: Decl): Boolean {
        if (program.isTest(decl) || program.isGenerated(decl)) {
            return false
        }

        if (decl.kind == DeclKind.ENUM_ENTRY || decl.kind == DeclKind.COMPANION) {
            return false
        }

        val skipFlags = setOf("ctor-property", "override", "operator", "expect", "actual", "external")
        return decl.flags.none { it in skipFlags }
    }

    /** Why each root is a root; also what the evidence line cites. */
    private class Roots(val program: Program) {
        val reasons: TreeMap<String, String> = TreeMap()

        /**
         * Properties whose initializer registers them with their class through an inherited member
         * on the implicit `this`, as table DSLs do (`val byName = index(...)`, `val id = integer("id")`):
         * declaring them is the use.
         */
        val selfRegistering = TreeSet<String>()
        private val mainClassesByUnit: Map<String, Set<String>> = program.units.mapValues { (_, unit) ->
            unit.mainClasses.mapTo(TreeSet()) { it.replace('$', '.') }
        }

        init {
            for (decl in program.decls.values) {
                reason(decl)?.let { reasons[decl.key] = it }
                if ("registers-itself" in decl.flags) {
                    selfRegistering += decl.key
                }
            }
        }

        fun suppressed(decl: Decl): Boolean =
            decl.suppressedBy.any { id -> program.suppressions[id]?.ids?.any { it in DEAD_CODE_SUPPRESSIONS } == true }

        private fun reason(decl: Decl): String? {
            if (program.isTest(decl)) {
                return null
            }

            val unit = program.units[decl.unit]
            return when {
                "main" in decl.flags -> "main function"

                isApplicationMain(decl) -> "application main class"

                program.isGenerated(decl) -> "generated code"

                unit?.isLibrary == true && program.isEffectivelyPublic(decl) -> "public API of a published module"

                program.openWorld && program.isEffectivelyPublic(decl) -> "public API used by excluded modules"

                decl.annotations.any { isRootAnnotation(it) } -> "framework annotation"

                decl.kind == DeclKind.PROPERTY && inAnnotatedClass(program, decl) ->
                    "property of a framework-annotated class"

                decl.visibility != "private" && decl.name in program.javaIdentifiers ->
                    "named in Java sources or another build variant"

                namedInText(decl) -> "named in a resource or string"

                decl.flags.any { it in setOf("expect", "actual", "external") } -> "platform declaration"

                "operator" in decl.flags && decl.parent == null -> "top-level operator"

                else -> null
            }
        }

        private fun isApplicationMain(decl: Decl): Boolean {
            val mainClasses = mainClassesByUnit[decl.unit].orEmpty()
            if (mainClasses.isEmpty()) {
                return false
            }

            if (decl.kind in TYPE_KINDS) {
                return decl.fqName in mainClasses
            }

            return decl.kind == DeclKind.FUN && decl.parent == null && decl.name == "main" &&
                fileFacadeName(decl) in mainClasses
        }

        private fun namedInText(decl: Decl): Boolean {
            if (decl.fqName in program.resourceNames) {
                return true
            }

            if (decl.parent == null && decl.kind !in TYPE_KINDS) {
                val jvmName = "${fileFacadeName(decl)}.${decl.name}"
                if (jvmName in program.resourceNames) {
                    return true
                }
            }

            return false
        }

        private fun fileFacadeName(decl: Decl): String {
            val pkg = decl.fqName.removeSuffix(decl.name).removeSuffix(".")
            val facade =
                decl.pos.file.substringAfterLast('/').removeSuffix(".kt").replaceFirstChar { it.uppercase() } + "Kt"
            return listOf(pkg, facade).filter { it.isNotEmpty() }.joinToString(".")
        }

        private fun inAnnotatedClass(program: Program, decl: Decl): Boolean = program.ancestors(decl).any { parent ->
            parent.annotations.any { isRootAnnotation(it) } && parent.kind != DeclKind.ANNOTATION_CLASS
        }

        fun isRootAnnotation(name: String): Boolean = name in ROOT_ANNOTATIONS || isFrameworkAnnotation(name)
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

        while (work.isNotEmpty()) {
            val key = work.removeFirst()
            val decl = program.decls.getValue(key)
            decl.parent?.let { mark(it) }
            for (ref in program.outgoing[key].orEmpty()) {
                if (program.isUse(ref) && (includeTests || !program.isTestRef(ref))) {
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

            for (child in program.children[key].orEmpty()) {
                val member = program.decls.getValue(child)
                // A class the runtime instantiates (framework, service loader, Java) is used through its supertypes.
                val frameworkUse = key in roots.reasons && "override" in member.flags
                if (frameworkUse || child in roots.selfRegistering || comesAliveWithParent(member, live)) {
                    mark(child)
                }
            }
        }

        return live
    }

    /** Members a live class needs no reference to: the runtime, the compiler or a supertype calls them. */
    private fun comesAliveWithParent(member: Decl, live: Set<String>): Boolean = member.kind == DeclKind.ENUM_ENTRY ||
        member.kind == DeclKind.COMPANION ||
        "ctor-property" in member.flags ||
        "operator" in member.flags ||
        member.overrides.any { it.startsWith("ext|") || it in live }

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
            legitIf = "code kotachi cannot see calls it (reflection, a framework, another build); " +
                "then add `// kotachi-ignore[unwired-code]: <who calls it>` above it",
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
                suppression.id in decl.suppressedBy && isCandidate(program, decl) &&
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
    private val TYPE_KINDS = setOf(
        DeclKind.CLASS,
        DeclKind.INTERFACE,
        DeclKind.OBJECT,
        DeclKind.ENUM_CLASS,
        DeclKind.ANNOTATION_CLASS,
    )
}

fun plural(count: Int, noun: String): String = if (count == 1) "1 $noun" else "$count ${pluralNoun(noun)}"

private fun pluralNoun(noun: String): String = when {
    noun.endsWith("y") && !noun.endsWith("ey") -> noun.dropLast(1) + "ies"
    noun.endsWith("s") || noun.endsWith("sh") || noun.endsWith("ch") -> noun + "es"
    else -> noun + "s"
}
