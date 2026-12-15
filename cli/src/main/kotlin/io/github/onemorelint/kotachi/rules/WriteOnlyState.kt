package io.github.onemorelint.kotachi.rules

import io.github.onemorelint.kotachi.semantic.Decl
import io.github.onemorelint.kotachi.semantic.DeclKind
import io.github.onemorelint.kotachi.semantic.Ref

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

    /** Class annotations of dependency injectors: they construct the class and inject through its constructor. */
    private val CONSTRUCTING_ANNOTATIONS = setOf(
        "org.springframework.stereotype.Component",
        "org.springframework.stereotype.Service",
        "org.springframework.stereotype.Repository",
        "org.springframework.stereotype.Controller",
        "org.springframework.web.bind.annotation.RestController",
        "ru.tinkoff.kora.common.Component",
        "ru.tinkoff.kora.common.annotation.Root",
        "javax.inject.Singleton",
        "jakarta.inject.Singleton",
        "com.google.inject.Singleton",
        "org.koin.core.annotation.Single",
        "org.koin.core.annotation.Factory",
        "dagger.hilt.android.lifecycle.HiltViewModel",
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
                autofix = Autofix.DeleteWriteOnly(decl.key).takeIf { removable(decl, writes) },
            )
        }

        return findings
    }

    /**
     * Whether deleting the property and its assignments deletes nothing else: its initializer and every
     * assigned value have no effects, and each assignment is a statement of its own.
     */
    private fun removable(decl: Decl, writes: List<Ref>): Boolean =
        decl.extent != null && "pure-initializer" in decl.flags && writes.all { it.statement != null }

    /** An interface property is stored, and read, by its implementations. */
    private fun readThroughOverride(program: Program, decl: Decl): Boolean =
        decl.modality == "abstract" || program.overriders[decl.key].orEmpty().isNotEmpty()

    /**
     * Serializers and ORMs read the properties of the classes they annotate. A dependency injector
     * only constructs its classes; it reads their state no more than any caller does.
     */
    private fun readByFramework(program: Program, decl: Decl): Boolean =
        program.hasFrameworkAnnotation(decl) || program.ancestors(decl).any { owner ->
            owner.annotations.any { program.isFrameworkAnnotation(it) && it !in CONSTRUCTING_ANNOTATIONS }
        }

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

        if (readByFramework(program, decl)) {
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
