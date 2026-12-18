package io.pfaulabs.kotachi.rules

import io.pfaulabs.kotachi.semantic.Decl
import io.pfaulabs.kotachi.semantic.DeclKind
import io.pfaulabs.kotachi.semantic.EXT_PREFIX
import io.pfaulabs.kotachi.semantic.Ref
import java.util.TreeSet

/** Mark-and-sweep BFS reachability from [Roots] over a [Program]. */
internal class Reachability(private val program: Program, private val roots: Roots) {
    fun live(includeTests: Boolean, honorSuppressions: Boolean): Set<String> {
        val live = TreeSet<String>()
        val work = ArrayDeque<String>()

        fun mark(key: String) {
            if (key in program.decls && live.add(key)) {
                work.addLast(key)
            }
        }

        seed(includeTests, honorSuppressions, ::mark)
        while (work.isNotEmpty()) {
            val decl = program.decls.getValue(work.removeFirst())
            expand(decl, includeTests, live, ::mark)
        }

        return live
    }

    private fun seed(includeTests: Boolean, honorSuppressions: Boolean, mark: (String) -> Unit) {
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
            if (ref.from == null && isRelevantRef(program, ref, includeTests)) {
                mark(ref.to)
            }
        }
    }

    private fun expand(decl: Decl, includeTests: Boolean, live: Set<String>, mark: (String) -> Unit) {
        decl.parent?.let(mark)
        enqueueOutgoingRefs(decl, includeTests, mark)
        enqueueOverridesAndSubtypes(decl, live, mark)
        if (decl.annotationUses.isNotEmpty()) {
            program.annotationRefs.enqueueMemberRefs(decl, mark)
            program.annotationRefs.enqueueExprRefs(decl, mark)
        }

        enqueueChildMembers(decl, live, mark)
    }

    private fun enqueueOutgoingRefs(decl: Decl, includeTests: Boolean, mark: (String) -> Unit) {
        val generated = program.isGenerated(decl)
        for (ref in program.outgoing[decl.key].orEmpty()) {
            // A named argument (`Window(title = ...)`) passes a value in; it reads nothing.
            val used = isRelevantRef(program, ref, includeTests) && "argument-name" !in ref.flags
            if (used && !(generated && roots.usableOnlyByName(ref.to))) {
                mark(ref.to)
            }
        }
    }

    private fun enqueueOverridesAndSubtypes(decl: Decl, live: Set<String>, mark: (String) -> Unit) {
        for (overridden in decl.overrides) {
            mark(overridden)
        }

        for (overrider in program.overriders[decl.key].orEmpty()) {
            val parent = program.decls[overrider]?.parent
            if (parent == null || parent in live) {
                mark(overrider)
            }
        }

        for (generatedSub in roots.generatedSubtypes[decl.key].orEmpty()) {
            mark(generatedSub)
        }
    }

    private fun enqueueChildMembers(decl: Decl, live: Set<String>, mark: (String) -> Unit) {
        val directGraphqlFields = if (decl.isType) {
            program.graphqlTypeFields[decl.name].orEmpty()
        } else {
            emptySet()
        }
        val rootOverridesLive = roots.keepsOverrides(decl.key) && !program.isGenerated(decl)
        for (member in program.childDecls(decl.key)) {
            // A class invoked through an external boundary (entry point, SPI, Java) is used through its supertypes.
            // DI-instantiated beans and generated adapters only keep overrides of live or external supertypes alive.
            val frameworkUse = rootOverridesLive && member.isOverride
            val graphqlUse = program.allGraphqlFields.isNotEmpty() &&
                matchesGraphqlField(member, program.allGraphqlFields, directGraphqlFields)
            val alongWith = member.key in roots.selfRegistering || member.key in roots.deferred ||
                comesAliveWithParent(member, live)
            if (frameworkUse || graphqlUse || alongWith) {
                mark(member.key)
            }
        }
    }

    private fun comesAliveWithParent(member: Decl, live: Set<String>): Boolean = member.kind == DeclKind.ENUM_ENTRY ||
        member.kind == DeclKind.COMPANION ||
        (member.isCtorProperty && member.key !in roots.plainCtorProperties) ||
        "operator" in member.flags ||
        member.overrides.any { it.startsWith(EXT_PREFIX) || it in live }
}

private fun isRelevantRef(program: Program, ref: Ref, includeTests: Boolean): Boolean =
    program.isUse(ref) && (includeTests || !program.isTestRef(ref))

private fun matchesGraphqlField(
    member: Decl,
    allGraphqlFields: Set<String>,
    directGraphqlFields: Set<String>,
): Boolean {
    if (member.isPrivate) {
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
