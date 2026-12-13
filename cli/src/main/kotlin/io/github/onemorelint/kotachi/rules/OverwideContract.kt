package io.github.onemorelint.kotachi.rules

import io.github.onemorelint.kotachi.semantic.Decl
import io.github.onemorelint.kotachi.semantic.DeclKind
import io.github.onemorelint.kotachi.semantic.Ref
import io.github.onemorelint.kotachi.semantic.RefKind

/**
 * A nullable parameter (`T?`) that no call in the whole program, tests included, ever passes
 * `null` or a nullable value to: the contract admits a case that never happens, and every
 * `?.`/`?:`/null check on it inside the function is dead.
 */
object OverwideContract : Rule {
    override val meta = RuleMeta(
        name = "overwide-contract",
        category = "Overwide interfaces",
        profile = Profile.SLOP,
        severity = Severity.ERROR,
        summary = "Nullable parameters (`T?`) of internal functions " +
            "that no call, tests included, passes null or a nullable value to.",
        fix = "make the parameter non-nullable and delete the null handling inside the function",
    )

    private const val MAX_SHOWN_CALLS = 4
    private val KOTLIN_PACKAGES = Regex("""\bkotlin\.(collections\.)?(?=[A-Z])""")

    override fun check(program: Program): List<Finding> {
        val findings = ArrayList<Finding>()
        for (decl in program.decls.values) {
            if (!isCandidate(program, decl)) {
                continue
            }

            val refs = program.incoming[decl.key].orEmpty().filter { program.isUse(it) }
            // Passed around as a value, called from Java, or reached some way kotachi cannot see.
            if (refs.any { it.kind != RefKind.CALL }) {
                continue
            }

            val calls = refs
            if (calls.none { !program.isTestRef(it) }) {
                continue
            }

            for ((index, param) in decl.params.withIndex()) {
                if (!param.nullable || param.isVararg) {
                    continue
                }

                val passed = calls.map { call -> call.args.filter { it.param == index } }
                if (passed.flatten().any { it.nullable || it.nullLiteral }) {
                    continue
                }

                // A call that leaves out the parameter uses its default, which may be null.
                if (passed.any { it.isEmpty() }) {
                    continue
                }

                findings += finding(program, decl, index, calls)
            }
        }

        return findings
    }

    private fun isCandidate(program: Program, decl: Decl): Boolean {
        if (decl.kind != DeclKind.FUN || decl.params.none { it.nullable }) {
            return false
        }

        if (program.isTest(decl) || program.isGenerated(decl) || program.isOutsideApi(decl)) {
            return false
        }

        // The signature is fixed by a supertype, or open for overriders and outside callers.
        val fixed = listOf("override", "open", "abstract", "expect", "actual", "external", "operator", "main")
        if (fixed.any { it in decl.flags }) {
            return false
        }

        if (program.overriders[decl.key].orEmpty().isNotEmpty()) {
            return false
        }

        val parent = decl.parent?.let { program.decls[it] }
        if (parent != null && parent.kind == DeclKind.INTERFACE) {
            return false
        }

        if (program.hasFrameworkAnnotation(decl)) {
            return false
        }

        // Java code may call it with null; kotachi does not resolve Java call sites.
        if (decl.name in program.javaIdentifiers) {
            return false
        }

        return true
    }

    private fun finding(program: Program, decl: Decl, index: Int, calls: List<Ref>): Finding {
        val param = decl.params[index]
        val name = program.displayName(decl)
        val type = param.type.replace(KOTLIN_PACKAGES, "")
        val production = calls.count { !program.isTestRef(it) }
        val tests = calls.size - production
        val shown = listed(calls.sortedBy { it.pos }.map { it.pos.toString() }, MAX_SHOWN_CALLS)
        val counted = buildString {
            append(plural(production, "production call"))
            if (tests > 0) {
                append(" and ${plural(tests, "test call")}")
            }
        }
        return Finding(
            rule = meta,
            key = "${decl.key}#${param.name}",
            message = "`${param.name}` of `$name` admits `null`, but no call passes it",
            pos = param.pos,
            evidence = listOf(
                "$counted pass a value whose type rules out `null`: $shown",
                "`$name` is not overridable, not passed around as a value, and not public API of a published module",
            ),
            fix = "change `${param.name}: $type` to `${param.name}: ${type.removeSuffix("?")}` " +
                "and delete the null handling of `${param.name}` in `$name`",
            legitIf = "callers kotachi cannot see (Java, reflection, another build) pass null; " +
                "then say so with `// kotachi-ignore[overwide-contract]: <who passes null>`",
        )
    }
}
