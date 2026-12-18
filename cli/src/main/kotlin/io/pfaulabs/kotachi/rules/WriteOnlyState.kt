package io.pfaulabs.kotachi.rules

import io.pfaulabs.kotachi.semantic.Decl
import io.pfaulabs.kotachi.semantic.DeclKind
import io.pfaulabs.kotachi.semantic.Ref
import java.util.TreeSet

/**
 * A `var` the program assigns and never reads, tests included: every assignment is dead work,
 * and the property suggests state that nothing depends on. `x += 1` and `x++` count as
 * assignments only; their implicit read feeds the assignment itself (see [Program.reads]).
 */
internal object WriteOnlyState : Rule {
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
        "open",
        "delegated",
        "custom-getter",
        "custom-setter",
        "const",
        "expect",
        "actual",
        "external",
    )

    override fun check(program: Program): List<Finding> {
        val payloadTypes = collectReflectivePayloadTypes(program)
        val findings = ArrayList<Finding>()
        for (decl in program.decls.values) {
            if (!isCandidate(program, decl, payloadTypes)) {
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
                legitIf = legitIf(program, decl),
                autofix = Autofix.DeleteWriteOnly(decl.key).takeIf { removable(decl, writes) },
            )
        }

        return findings
    }

    private fun legitIf(program: Program, decl: Decl): String {
        val customAnnos = program.customAnnotations(decl)
        if (customAnnos.isNotEmpty()) {
            val quoted = customAnnos.joinToString(", ") { "\"$it\"" }
            return "read reflectively via custom annotation ($quoted) — add it to " +
                "`[models.roots] binding_annotations` in `kotachi.toml`, or say so with " +
                "`// kotachi-ignore[write-only-state]: <who reads it>`"
        }

        return "something kotachi cannot see reads it (reflection, a serializer, Java, a debugger); " +
            "then say so with `// kotachi-ignore[write-only-state]: <who reads it>`"
    }

    /**
     * Whether deleting the property and its assignments deletes nothing else: its initializer and every
     * assigned value have no effects, and each assignment is a statement of its own.
     */
    private fun removable(decl: Decl, writes: List<Ref>): Boolean =
        decl.extent != null && "pure-initializer" in decl.flags && writes.all { it.statement != null }

    /**
     * Serializers, ORMs, and field-binding annotations read the properties they mark. A dependency
     * injector (`instantiated_annotations`) only constructs its classes; it reads their state no more
     * than any caller does.
     */
    private fun readByFramework(program: Program, decl: Decl): Boolean {
        val roots = program.models.roots()
        val reflection = program.models.reflection()
        val bp = program.models.boilerplate()
        val cfg = program.models.config()
        val annos = program.models.annotations()

        val propBound = program.hasAnyAnnotation(
            decl,
            roots.bindingAnnotations(),
            roots.entryAnnotations(),
            annos.lifecycleAnnotations(),
        ) || program.hasAnyAnnotation(decl, cfg.fieldAnnotations(), bp.fieldDiAnnotations()) ||
            program.hasRuntimeProjectAnnotation(decl)
        if (propBound) {
            return true
        }

        val reflectiveUnit = program.hasReflectiveSerializer(decl.unit)
        return program.ancestors(decl).any { owner ->
            program.hasAnyAnnotation(owner, reflection.serializerTypeAnnotations()) ||
                program.hasAnyAnnotation(owner, bp.entityAnnotations(), cfg.annotations()) ||
                program.hasRuntimeProjectAnnotation(owner) ||
                (
                    reflectiveUnit && (
                        "java.io.Serializable" in program.supertypeFqNames(owner) ||
                            program.hasAnyAnnotation(owner, roots.entryAnnotations())
                        )
                    )
        }
    }

    private fun collectReflectivePayloadTypes(program: Program): Set<String> {
        val payloadAnnos = program.models.reflection().payloadParamAnnotations()
        if (payloadAnnos.isEmpty()) {
            return emptySet()
        }

        val payloadTypes = TreeSet<String>()
        val queue = ArrayDeque<String>()
        for (decl in program.decls.values) {
            for (param in decl.params) {
                if (param.annotationUses.any { program.annotationMatches(it) { fq -> fq in payloadAnnos } }) {
                    enqueueTypeNames(program, param.type, payloadTypes, queue)
                }
            }
        }

        while (queue.isNotEmpty()) {
            expandPayloadType(program, queue.removeFirst(), payloadTypes, queue)
        }

        return payloadTypes
    }

    private fun enqueueTypeNames(
        program: Program,
        rawType: String?,
        payloadTypes: MutableSet<String>,
        queue: ArrayDeque<String>,
    ) {
        for (match in TYPE_NAME.findAll(rawType ?: return)) {
            val fq = match.value
            if (fq in program.declsByFqName && payloadTypes.add(fq)) {
                queue.addLast(fq)
            }
        }
    }

    private fun expandPayloadType(
        program: Program,
        fq: String,
        payloadTypes: MutableSet<String>,
        queue: ArrayDeque<String>,
    ) {
        for (typeDecl in program.declsByFqName[fq].orEmpty()) {
            if (!typeDecl.isType) {
                continue
            }

            for (supFq in program.supertypeFqNames(typeDecl)) {
                if (supFq in program.declsByFqName && payloadTypes.add(supFq)) {
                    queue.addLast(supFq)
                }
            }

            program.childDecls(typeDecl.key)
                .filter { it.kind == DeclKind.PROPERTY }
                .forEach { enqueueTypeNames(program, it.returnType, payloadTypes, queue) }
        }
    }

    private fun isCandidate(program: Program, decl: Decl, payloadTypes: Set<String>): Boolean {
        val indirect = decl.isOverride || decl.isAbstract || decl.flags.any { it in INDIRECT_FLAGS }
        val eligibleProp = decl.kind == DeclKind.PROPERTY && "var" in decl.flags && !indirect
        if (!eligibleProp || program.overriders[decl.key].orEmpty().isNotEmpty() || readByFramework(program, decl)) {
            return false
        }

        if (!program.isProduction(decl) || program.isOutsideApi(decl)) {
            return false
        }

        if (isExcludedOwner(program, decl, payloadTypes)) {
            return false
        }

        return !program.isJavaPropertyReferenced(decl)
    }

    private fun isExcludedOwner(program: Program, decl: Decl, payloadTypes: Set<String>): Boolean {
        val parent = program.parentOf(decl) ?: return false
        // A data class reads its constructor properties in equals, hashCode, toString and componentN.
        val isDataCtorProp = "data" in parent.flags && decl.isCtorProperty
        return isDataCtorProp || parent.fqName in payloadTypes || parent.key in program.nativeVisible
    }
}
