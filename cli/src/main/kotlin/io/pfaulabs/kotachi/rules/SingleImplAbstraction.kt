package io.pfaulabs.kotachi.rules

import io.pfaulabs.kotachi.semantic.Decl
import io.pfaulabs.kotachi.semantic.DeclKind
import io.pfaulabs.kotachi.semantic.Ref
import io.pfaulabs.kotachi.semantic.RefKind
import java.util.TreeSet

/**
 * An interface or abstract class with exactly one implementation, a class or object in the same
 * Gradle project, and no test double: an indirection every reader pays for and nothing uses. The second
 * implementation it was written for never came.
 */
object SingleImplAbstraction : Rule {
    override val meta = RuleMeta(
        name = "single-impl-abstraction",
        category = "Hollow layers",
        profile = Profile.EXPERIMENTAL,
        severity = Severity.WARNING,
        summary = "Interfaces and abstract classes with one implementation in their own module " +
            "and no test double.",
        fix = "delete the abstraction and use its only implementation directly",
    )

    /** `mockk<T>()`, `mock(T::class.java)`, `spyk(...)`, `Mockito.spy(...)`. */
    private val MOCK_CALL =
        Regex("""^(mock|mockk|mockkClass|relaxedMock|spy|spyk|stub|fake)""", RegexOption.IGNORE_CASE)

    private val SKIP_FLAGS = setOf("fun-interface", "sealed", "expect", "actual", "external")

    /** One implementation: a class or object ([decl]), or an object expression (no [decl]). */
    private class Impl(val decl: Decl?, val ref: Ref)

    override fun check(program: Program): List<Finding> {
        val live = UnwiredCode.productionLive(program)
        val mockedTypes = mockFieldTypes(program)
        val findings = ArrayList<Finding>()
        for (decl in program.decls.values) {
            if (!isCandidate(program, decl)) {
                continue
            }

            val impl = soleImplementation(program, decl) ?: continue
            if (live.isNotEmpty() && impl.key !in live) {
                continue
            }

            if (decl.fqName in mockedTypes || isMockCalled(program, decl)) {
                continue
            }

            findings += finding(program, decl, impl)
        }

        return findings
    }

    /** The one production class or object that implements [decl], final and in its Gradle project. */
    private fun soleImplementation(program: Program, decl: Decl): Decl? {
        if (program.bytecodeImplementorsBySuperFq[decl.fqName].orEmpty().isNotEmpty()) {
            return null
        }

        val impl = implementations(program, decl).singleOrNull() ?: return null
        // An object expression is a function with names; an abstraction it implements costs little.
        val implDecl = impl.decl ?: return null
        if (program.isTestRef(impl.ref) || "generated" in impl.ref.flags) {
            return null
        }

        // A subtype that is itself abstract or open stands for a hierarchy, not one implementation.
        if (implDecl.kind == DeclKind.INTERFACE || implDecl.modality != "final") {
            return null
        }

        // A proxied sole implementation (`@Transactional`, `@Async`, `@PreAuthorize`, etc.) needs its interface seam.
        if (program.hasProxyTypeAnnotation(implDecl)) {
            return null
        }

        // An interface in one project and its implementation in another inverts a dependency.
        return implDecl.takeIf { projectOf(program, it.unit) == projectOf(program, decl.unit) }
    }

    private fun isCandidate(program: Program, decl: Decl): Boolean {
        val abstractClass = decl.kind == DeclKind.CLASS && decl.modality == "abstract"
        if (decl.kind != DeclKind.INTERFACE && !abstractClass) {
            return false
        }

        if (decl.flags.any { it in SKIP_FLAGS } || program.isTest(decl) || program.isGenerated(decl)) {
            return false
        }

        // An empty marker interface (no members, no supertypes) tags types for generics or reflection.
        val emptyMarker = decl.kind == DeclKind.INTERFACE &&
            program.children[decl.key].isNullOrEmpty() &&
            decl.supertypes.isEmpty()
        if (emptyMarker) {
            return false
        }

        // Outside callers may implement it; a framework, proxy, or sibling language may implement it.
        if (program.isOutsideApi(decl) || hasFrameworkAbstractionAnnotation(program, decl)) {
            return false
        }

        return decl.name !in program.javaIdentifiers &&
            decl.fqName !in program.resourceNames &&
            decl.fqName !in program.bytecodeTypes
    }

    private fun hasFrameworkAbstractionAnnotation(program: Program, decl: Decl): Boolean {
        val roots = program.models.roots()
        val reflection = program.models.reflection()
        val bp = program.models.boilerplate()
        return program.hasMatchingAnnotation(decl, roots.entryAnnotations()) ||
            program.hasMatchingAnnotation(decl, roots.instantiatedAnnotations()) ||
            program.hasMatchingAnnotation(decl, reflection.serializerTypeAnnotations()) ||
            program.hasProxyTypeAnnotation(decl) ||
            program.hasMatchingAnnotation(decl, bp.entityAnnotations()) ||
            program.hasMatchingAnnotation(decl, bp.beanAnnotations()) ||
            program.hasRuntimeProjectAnnotation(decl)
    }

    /**
     * Subtypes by their supertype references: a class or object that lists [decl] in its header, and every
     * object expression. A class that lists it once and also holds object expressions of it counts each.
     */
    private fun implementations(program: Program, decl: Decl): List<Impl> {
        val impls = ArrayList<Impl>()
        val supertypeRefs = program.incoming[decl.key].orEmpty().filter { it.kind == RefKind.SUPERTYPE }
        for ((from, refs) in supertypeRefs.groupBy { it.from.orEmpty() }.toSortedMap()) {
            val owner = program.decls[from]
            val named = owner != null && owner.supertypes.any { it.substringBefore('<') == decl.key }
            for ((index, ref) in refs.withIndex()) {
                impls += Impl(owner.takeIf { named && index == 0 }, ref)
            }
        }

        return impls
    }

    private fun projectOf(program: Program, unit: String): String? = program.units[unit]?.projectPath

    /** Tests stand in for it with a mocking call: `mockk<T>()`, `mock(T::class.java)`. */
    private fun isMockCalled(program: Program, decl: Decl): Boolean = program.incoming[decl.key].orEmpty().any { ref ->
        val callee = ref.argOf?.let { simpleName(it) }
        program.isTestRef(ref) && callee != null && MOCK_CALL.containsMatchIn(callee)
    }

    /** Types of test fields a mocking library fills in: `@MockK lateinit var repo: Repo`. */
    private fun mockFieldTypes(program: Program): Set<String> {
        val mockAnnos = program.models.test().mockAnnotations()
        if (mockAnnos.isEmpty()) {
            return emptySet()
        }

        return program.decls.values
            .filter { field ->
                program.isTest(field) &&
                    field.kind == DeclKind.PROPERTY &&
                    program.hasMatchingAnnotation(field, mockAnnos)
            }
            .mapNotNullTo(TreeSet()) { it.returnType?.removeSuffix("?")?.substringBefore('<') }
    }

    private fun finding(program: Program, decl: Decl, impl: Decl): Finding {
        val name = program.displayName(decl)
        val implName = program.displayName(impl)
        val what = if (decl.kind == DeclKind.INTERFACE) "interface" else "abstract class"
        val uses = program.incoming[decl.key].orEmpty().count { program.isUse(it) && it.kind != RefKind.SUPERTYPE }
        val fix = if (decl.kind == DeclKind.INTERFACE) {
            "delete interface `$name` and use `$implName` directly " +
                "(rename it to `${decl.name}` if that name reads better); " +
                "extract the interface again when a second implementation appears"
        } else {
            "merge abstract class `$name` into its only subclass `$implName`"
        }

        return Finding(
            rule = meta,
            key = decl.key,
            message = "$what `$name` has one implementation, `$implName`, and no test double",
            pos = decl.pos,
            evidence = listOf(
                "the only implementation: `$implName` at ${impl.pos}, in the same Gradle project",
                "no other class, object or object expression implements `$name`, in production or tests, " +
                    "and no test mocks it",
                "`$name` is referenced ${plural(uses, "time")} besides its implementation, " +
                    "and it is not public API of a published module",
            ),
            fix = fix,
            legitIf = "something kotachi cannot see implements it (Java, generated code, another build), " +
                "or it is a boundary you keep on purpose; then say so with " +
                "`// kotachi-ignore[single-impl-abstraction]: <why>`",
        )
    }
}
