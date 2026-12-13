package io.github.onemorelint.kotachi.rules

import io.github.onemorelint.kotachi.semantic.Decl
import io.github.onemorelint.kotachi.semantic.DeclKind

/**
 * A `var` the program assigns and never reads, tests included: every assignment is dead work,
 * and the property suggests state that nothing depends on. `x += 1` and `x++` count as
 * assignments only; their implicit read feeds the assignment itself (see [Program.reads]).
 */
object WriteOnlyState : Rule {
    override val meta = RuleMeta(
        name = "write-only-state",
        category = "State",
        profile = Profile.EXPERIMENTAL,
        severity = Severity.ERROR,
        summary = "Mutable properties the code assigns but nothing, tests included, ever reads.",
        fix = "delete the property and its assignments, or read it where it was meant to matter",
    )

    /** The value may be read through something other than a reference: a setter, a delegate, an overrider. */
    private val INDIRECT_FLAGS = setOf(
        "override",
        "open",
        "abstract",
        "delegated",
        "custom-getter",
        "custom-setter",
        "const",
        "expect",
        "actual",
        "external",
    )

    override fun check(program: Program): List<Finding> {
        val findings = ArrayList<Finding>()
        for (decl in program.decls.values) {
            if (!isCandidate(program, decl)) {
                continue
            }

            val writes = program.writes(decl)
            if (writes.isEmpty() || program.reads(decl).isNotEmpty()) {
                continue
            }

            val name = program.displayName(decl)
            val production = writes.count { !program.isTestRef(it) }
            val counted = buildString {
                append(plural(production, "production assignment"))
                if (production < writes.size) {
                    append(" and ${plural(writes.size - production, "test assignment")}")
                }
            }
            findings += Finding(
                rule = meta,
                key = decl.key,
                message = "`$name` is assigned but never read",
                pos = decl.pos,
                evidence = listOf(
                    "$counted: ${listed(writes.sortedBy { it.pos }.map { it.pos.toString() })}",
                    "no read, call or `::` reference to `$name` anywhere in the program, tests included",
                ),
                fix = "delete `${decl.name}` and its ${plural(writes.size, "assignment")}; " +
                    "if the value should matter, read it where it does",
                legitIf = "something kotachi cannot see reads it (reflection, a serializer, Java, a debugger); " +
                    "then say so with `// kotachi-ignore[write-only-state]: <who reads it>`",
            )
        }

        return findings
    }

    /** An interface property is stored, and read, by its implementations. */
    private fun readThroughOverride(program: Program, decl: Decl): Boolean =
        decl.modality == "abstract" || program.overriders[decl.key].orEmpty().isNotEmpty()

    private fun isCandidate(program: Program, decl: Decl): Boolean {
        if (decl.kind != DeclKind.PROPERTY || "var" !in decl.flags || decl.flags.any { it in INDIRECT_FLAGS }) {
            return false
        }

        if (readThroughOverride(program, decl)) {
            return false
        }

        if (program.isTest(decl) || program.isGenerated(decl) || program.isOutsideApi(decl)) {
            return false
        }

        // Serializers, ORMs and dependency injection read the properties of the classes they annotate.
        if (program.hasFrameworkAnnotation(decl) ||
            program.ancestors(decl).any { program.hasFrameworkAnnotation(it) }
        ) {
            return false
        }

        // A data class reads its constructor properties in equals, hashCode, toString and componentN.
        val parent = decl.parent?.let { program.decls[it] }
        if (parent != null && "data" in parent.flags && "ctor-property" in decl.flags) {
            return false
        }

        return !program.isJavaPropertyReferenced(decl)
    }
}
