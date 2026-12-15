package io.github.onemorelint.kotachi.rules

import io.github.onemorelint.kotachi.semantic.Decl
import io.github.onemorelint.kotachi.semantic.DeclKind
import io.github.onemorelint.kotachi.semantic.RECEIVER_ARG
import io.github.onemorelint.kotachi.semantic.Ref
import io.github.onemorelint.kotachi.semantic.RefKind
import java.util.TreeMap
import java.util.TreeSet

/**
 * A nullable parameter (`T?`) that no call in the whole program, tests included, ever passes
 * `null` or a nullable value to: the contract admits a case that never happens, and every
 * `?.`/`?:`/null check on it inside the function is dead. The same goes for a nullable extension
 * receiver and for the constructor parameters of a final class.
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

    /** References that construct a class where kotachi cannot see the arguments. */
    private val CLASS_ESCAPES = setOf(RefKind.SUPERTYPE, RefKind.DELEGATE)
    private val KOTLIN_PACKAGES = Regex("""\bkotlin\.(collections\.)?(?=[A-Z])""")

    override fun check(program: Program): List<Finding> {
        val candidates = TreeMap<String, List<Ref>>()
        for (decl in program.decls.values) {
            val calls = if (isCandidate(program, decl)) callsOf(program, decl) else null
            if (calls != null && calls.any { !program.isTestRef(it) }) {
                candidates[decl.key] = calls
            }
        }

        // A parameter that only forwards one already found overwide is non-null once that one is fixed,
        // so the function holding the null handling is found too: repeat until nothing changes.
        val overwide = TreeSet<String>()
        do {
            val before = overwide.size
            for ((key, calls) in candidates) {
                val decl = program.decls.getValue(key)
                slots(program, decl).filter { neverPassedNull(calls, it, overwide) }.forEach { overwide += "$key#$it" }
            }
        } while (overwide.size > before)

        return candidates.flatMap { (key, calls) ->
            val decl = program.decls.getValue(key)
            slots(program, decl).filter { "$key#$it" in overwide }.map { finding(program, decl, it, calls) }
        }
    }

    /** Nullable parameters, by index, and [RECEIVER_ARG] for a nullable extension receiver. */
    private fun slots(program: Program, decl: Decl): List<Int> {
        val params = decl.params.withIndex().filter { (_, param) ->
            param.nullable && !param.isVararg && !isMutableProperty(program, decl, param.name)
        }

        return params.map { it.index } + listOfNotNull(RECEIVER_ARG.takeIf { decl.receiver?.nullable == true })
    }

    /** A `var` constructor property may be set to null after construction. */
    private fun isMutableProperty(program: Program, decl: Decl, name: String): Boolean =
        program.children[decl.key].orEmpty().mapNotNull { program.decls[it] }
            .any { it.name == name && "ctor-property" in it.flags && "var" in it.flags }

    private fun neverPassedNull(calls: List<Ref>, slot: Int, overwide: Set<String>): Boolean {
        val passed = calls.map { call -> call.args.filter { it.param == slot } }
        // A call that leaves out the parameter uses its default, which may be null.
        if (passed.any { it.isEmpty() }) {
            return false
        }

        return calls.zip(passed).all { (call, args) ->
            args.none { arg ->
                arg.nullLiteral || (arg.nullable && "${call.from}#${arg.forwards}" !in overwide)
            }
        }
    }

    /** The calls to [decl], or null if it is also reached some way that may pass null unseen. */
    private fun callsOf(program: Program, decl: Decl): List<Ref>? {
        val refs = program.incoming[decl.key].orEmpty().filter { program.isUse(it) }
        val unseen = if (decl.kind == DeclKind.CLASS) {
            // A class handed to a call as a type may be built by reflection.
            program.handedToCallAsType(decl) || refs.any { it.kind in CLASS_ESCAPES }
        } else {
            // Passed around as a value, called from Java, or reached some way kotachi cannot see.
            refs.any { it.kind != RefKind.CALL }
        }

        return if (unseen) null else refs.filter { it.kind == RefKind.CALL }
    }

    /** Not fixed by a supertype, nor open for overriders. */
    private fun isSignatureOwn(program: Program, decl: Decl): Boolean {
        val fixed = listOf("override", "open", "abstract", "expect", "actual", "external", "operator", "main")
        val parent = decl.parent?.let { program.decls[it] }
        return fixed.none { it in decl.flags } && program.overriders[decl.key].orEmpty().isEmpty() &&
            parent?.kind != DeclKind.INTERFACE
    }

    private fun isCandidate(program: Program, decl: Decl): Boolean {
        val function = decl.kind == DeclKind.FUN
        val construction = decl.kind == DeclKind.CLASS && decl.modality == "final" && "data" !in decl.flags
        if (!function && !construction) {
            return false
        }

        if (decl.params.none { it.nullable } && decl.receiver?.nullable != true) {
            return false
        }

        if (program.isTest(decl) || program.isGenerated(decl) || program.isOutsideApi(decl)) {
            return false
        }

        if (!isSignatureOwn(program, decl)) {
            return false
        }

        // A framework may call or construct it, or fill its constructor properties.
        val properties = program.children[decl.key].orEmpty().mapNotNull { program.decls[it] }
            .filter { "ctor-property" in it.flags }
        if (program.hasFrameworkAnnotation(decl) || properties.any { program.hasFrameworkAnnotation(it) }) {
            return false
        }

        // Java code may call it with null; kotachi does not resolve Java call sites.
        return decl.name !in program.javaIdentifiers
    }

    private fun finding(program: Program, decl: Decl, slot: Int, calls: List<Ref>): Finding {
        val param = if (slot == RECEIVER_ARG) checkNotNull(decl.receiver) else decl.params[slot]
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
        val (subject, change) = if (slot == RECEIVER_ARG) {
            "the receiver" to "change the receiver `$type` to `${type.removeSuffix("?")}`"
        } else {
            "`${param.name}`" to "change `${param.name}: $type` to `${param.name}: ${type.removeSuffix("?")}`"
        }
        val closed = if (decl.kind == DeclKind.CLASS) {
            "`$name` is final, not a data class, has one constructor, is not handed to a call as a type, " +
                "and is not public API of a published module"
        } else {
            "`$name` is not overridable, not passed around as a value, and not public API of a published module"
        }
        return Finding(
            rule = meta,
            key = "${decl.key}#${param.name}",
            message = "$subject of `$name` admits `null`, but no call passes it",
            pos = param.pos,
            evidence = listOf("$counted pass a value whose type rules out `null`: $shown", closed),
            fix = "$change and delete the null handling of ${if (slot == RECEIVER_ARG) "`this`" else subject} " +
                "in `$name`",
            legitIf = "callers kotachi cannot see (Java, reflection, another build) pass null; " +
                "then say so with `// kotachi-ignore[overwide-contract]: <who passes null>`",
            autofix = Autofix.NonNull(decl.key, slot).takeIf { param.typePos != null },
        )
    }
}
