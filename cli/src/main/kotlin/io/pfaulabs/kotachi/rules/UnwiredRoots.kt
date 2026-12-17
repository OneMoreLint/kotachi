package io.pfaulabs.kotachi.rules

import io.pfaulabs.deslop.jvm.model.FqMatcher
import io.pfaulabs.kotachi.semantic.Decl
import io.pfaulabs.kotachi.semantic.DeclKind
import io.pfaulabs.kotachi.semantic.RefKind
import java.util.TreeMap
import java.util.TreeSet

/**
 * Scope annotations that only bind a lifecycle in naming DI containers (Dagger, Guice), where
 * classes are instantiated only when an injection site names them.
 */
private val DI_SCOPE_ANNOTATIONS = setOf(
    "javax.inject.Singleton",
    "jakarta.inject.Singleton",
    "com.google.inject.Singleton",
)

internal val TYPE_KINDS = setOf(
    DeclKind.CLASS,
    DeclKind.INTERFACE,
    DeclKind.OBJECT,
    DeclKind.ENUM_CLASS,
    DeclKind.ANNOTATION_CLASS,
)

private const val FRAMEWORK = "framework annotation"
internal const val INSTANTIATED = "framework-instantiated type"
private const val DEFERRED_FRAMEWORK = "__deferred__"

/** Why each root of `unwired-code` is a root, also what the evidence line cites, and what comes alive along. */
internal class Roots(val program: Program) {
    val reasons: TreeMap<String, String> = TreeMap()

    /**
     * Properties whose initializer registers them with their class through an inherited member
     * on the implicit `this`, as table DSLs do (`val byName = index(...)`, `val id = integer("id")`):
     * declaring them is the use.
     */
    val selfRegistering = TreeSet<String>()

    /**
     * Members a framework calls or injects on an instance (`@EventHandler`, `@Inject`, `@PostConstruct`)
     * of a class it does not create: they come alive with their class, once something creates or registers it.
     */
    val deferred = TreeSet<String>()

    /**
     * Classes without supertypes: code can only use them by naming them, so generated code that names
     * them (a codec, a row mapper) uses them only if something else does.
     */
    private val nameOnly: Set<String> = program.decls.values
        .filter { it.kind == DeclKind.CLASS && it.supertypes.isEmpty() && !program.isGenerated(it) }
        .mapTo(TreeSet()) { it.key }

    /**
     * Generated subtypes keyed by each project supertype they extend or implement (e.g. Room
     * `Database_Impl` or MapStruct `MapperImpl`): they come alive only once their supertype does,
     * rather than keeping dead project types alive on their own.
     */
    val generatedSubtypes = TreeMap<String, MutableList<String>>()

    /**
     * Constructor properties no runtime reads without a reference: those of plain final classes that no
     * framework, reflective serializer or data-class machinery touches. They are reported like body properties.
     */
    val plainCtorProperties: Set<String>

    private val mainClassesByUnit: Map<String, Set<String>> = program.units.mapValues { (_, unit) ->
        unit.mainClasses.mapTo(TreeSet()) { it.replace('$', '.') }
    }

    init {
        for (decl in program.decls.values) {
            val reason = reason(decl)
            if (reason == DEFERRED_FRAMEWORK) {
                deferred += decl.key
            } else if (reason != null) {
                reasons[decl.key] = reason
            }

            if ("registers-itself" in decl.flags) {
                selfRegistering += decl.key
            }

            if (program.isGenerated(decl) && decl.kind in TYPE_KINDS) {
                for (raw in decl.supertypes) {
                    val superKey = raw.substringBefore('<')
                    if (superKey in program.decls) {
                        generatedSubtypes.getOrPut(superKey) { ArrayList() } += decl.key
                    }
                }
            }
        }

        plainCtorProperties = program.decls.values.filter { isPlainCtorProperty(it) }.mapTo(TreeSet()) { it.key }
    }

    fun suppressed(decl: Decl): Boolean = decl.suppressedBy.any { id ->
        program.suppressions[id]?.ids?.any { it in UnwiredCode.DEAD_CODE_SUPPRESSIONS } == true
    }

    /** [key] is a class in [nameOnly] or one of its members. */
    fun usableOnlyByName(key: String): Boolean {
        var current = program.decls[key]
        while (current != null) {
            if (current.key in nameOnly) {
                return true
            }

            current = current.parent?.let { program.decls[it] }
        }

        return false
    }

    private fun reason(decl: Decl): String? {
        if (program.isTest(decl)) {
            return null
        }

        return entryReason(decl)
            ?: frameworkReason(decl)
            ?: namedReason(program, decl)
            ?: platformReason(decl)
    }

    private fun entryReason(decl: Decl): String? = when {
        "main" in decl.flags -> "main function"
        isApplicationMain(mainClassesByUnit, decl) -> "application main class"
        program.isEffectivelyPublic(decl) -> apiReason(program, decl)
        else -> null
    }

    private fun frameworkReason(decl: Decl): String? = when {
        decl.kind in TYPE_KINDS && hasTypeEntryRoot(decl) -> FRAMEWORK

        decl.kind in TYPE_KINDS && matchesRootMatcher(
            program,
            decl,
            nameOnly,
            program.models.roots().instantiatedAnnotations(),
        ) -> INSTANTIATED

        decl.kind !in TYPE_KINDS && hasMemberEntryRoot(decl) -> FRAMEWORK

        decl.kind !in TYPE_KINDS && hasBindingOrLifecycle(program, decl) ->
            if (decl.parent != null && program.decls[decl.parent]?.kind in TYPE_KINDS) {
                DEFERRED_FRAMEWORK
            } else {
                FRAMEWORK
            }

        decl.kind == DeclKind.PROPERTY && inEntryAnnotatedClass(decl) -> "property of a framework-annotated class"

        else -> null
    }

    private fun hasTypeEntryRoot(decl: Decl): Boolean =
        matchesRootMatcher(program, decl, nameOnly, program.models.roots().entryAnnotations()) ||
            program.hasRuntimeProjectAnnotation(decl) ||
            implementsEntrySupertype(program, decl)

    private fun hasMemberEntryRoot(decl: Decl): Boolean =
        matchesRootMatcher(program, decl, nameOnly, program.models.roots().entryAnnotations()) ||
            program.hasRuntimeProjectAnnotation(decl)

    /** True when an ancestor type is rooted by `entry_annotations` (not merely `instantiated_annotations`). */
    private fun inEntryAnnotatedClass(decl: Decl): Boolean = program.ancestors(decl).any { parent ->
        parent.kind != DeclKind.ANNOTATION_CLASS &&
            (
                matchesRootMatcher(program, parent, nameOnly, program.models.roots().entryAnnotations()) ||
                    program.hasRuntimeProjectAnnotation(parent)
                )
    }

    private fun isPlainCtorProperty(decl: Decl): Boolean {
        val owner = decl.parent?.let { program.decls[it] }
        if (owner == null || "ctor-property" !in decl.flags || "override" in decl.flags) {
            return false
        }

        val machinery = listOf("data", "value", "inline", "expect", "actual", "external")
        if (owner.kind != DeclKind.CLASS || owner.flags.any { it in machinery } ||
            program.hasReflectiveSerializer(owner.unit)
        ) {
            return false
        }

        // A class created by code kotachi cannot see (Java, a resource, a framework) has its constructor fixed by it.
        return owner.key !in reasons &&
            !hasAnyFrameworkMarker(program, owner) &&
            !hasAnyFrameworkMarker(program, decl) &&
            !program.handedToCallAsType(owner) &&
            owner.key !in program.nativeVisible &&
            !program.isJavaPropertyReferenced(decl)
    }
}

private fun namedReason(program: Program, decl: Decl): String? = when {
    program.isBytecodeReferenced(decl) -> "named in compiled sibling bytecode"

    // An override is called through its supertype, and lives with its class.
    decl.visibility != "private" && "override" !in decl.flags && decl.name in program.javaIdentifiers ->
        "named in Java sources or another build variant"

    namedInText(program, decl) -> "named in a resource or string"

    else -> null
}

private fun apiReason(program: Program, decl: Decl): String? = when {
    program.units[decl.unit]?.isLibrary == true -> "public API of a published module"
    decl.unit in program.usedByExcluded -> "public API used by excluded modules"
    else -> null
}

private fun hasBindingOrLifecycle(program: Program, decl: Decl): Boolean =
    program.hasMatchingAnnotation(decl, program.models.roots().bindingAnnotations()) ||
        program.hasMatchingAnnotation(decl, program.models.annotations().lifecycleAnnotations())

private fun matchesRootMatcher(program: Program, decl: Decl, nameOnly: Set<String>, matcher: FqMatcher): Boolean {
    if (matcher.isEmpty() || decl.annotationUses.isEmpty()) {
        return false
    }

    val daggerOrGuice = program.hasDiContainer(decl.unit)
    val serializers = program.models.reflection().serializerTypeAnnotations()
    for (annotation in decl.annotationUses) {
        if (daggerOrGuice && decl.kind != DeclKind.FUN &&
            program.annotationMatchesAny(annotation, DI_SCOPE_ANNOTATIONS)
        ) {
            continue
        }

        if (decl.key in nameOnly && !serializers.isEmpty() && program.annotationMatchesAny(annotation, serializers)) {
            continue
        }

        if (program.annotationMatchesAny(annotation, matcher)) {
            return true
        }
    }

    return false
}

private fun implementsEntrySupertype(program: Program, decl: Decl): Boolean {
    val entrySupers = program.models.roots().entrySupertypes()
    if (entrySupers.isEmpty()) {
        return false
    }

    return program.supertypeFqNames(decl).any { entrySupers.matches(it) }
}

private fun hasAnyFrameworkMarker(program: Program, decl: Decl): Boolean {
    val roots = program.models.roots()
    val reflection = program.models.reflection()
    val bp = program.models.boilerplate()
    val cfg = program.models.config()
    return program.hasMatchingAnnotation(decl, roots.entryAnnotations()) ||
        program.hasMatchingAnnotation(decl, roots.instantiatedAnnotations()) ||
        program.hasMatchingAnnotation(decl, roots.bindingAnnotations()) ||
        program.hasMatchingAnnotation(decl, reflection.serializerTypeAnnotations()) ||
        program.hasMatchingAnnotation(decl, bp.entityAnnotations()) ||
        program.hasMatchingAnnotation(decl, cfg.annotations()) ||
        program.hasMatchingAnnotation(decl, cfg.fieldAnnotations()) ||
        program.hasRuntimeProjectAnnotation(decl)
}

private fun isApplicationMain(mainClassesByUnit: Map<String, Set<String>>, decl: Decl): Boolean {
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

private fun platformReason(decl: Decl): String? = when {
    // An `expect` shares its key with its `actual`, so the uses of either count, except for an `actual typealias`,
    // whose `expect class` has a key of another kind.
    "external" in decl.flags || ("actual" in decl.flags && decl.kind == DeclKind.TYPEALIAS) -> "platform declaration"

    "operator" in decl.flags && decl.parent == null -> "top-level operator"

    else -> null
}

private fun namedInText(program: Program, decl: Decl): Boolean {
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

internal fun Program.handedToCallAsType(decl: Decl): Boolean = incoming[decl.key].orEmpty().any {
    it.kind == RefKind.CALLABLE_REF || (it.kind != RefKind.CALL && it.argOf != null)
}

internal fun fileFacadeName(decl: Decl): String {
    val pkg = decl.fqName.removeSuffix(decl.name).removeSuffix(".")
    val facade =
        decl.pos.file.substringAfterLast('/').removeSuffix(".kt").replaceFirstChar { it.uppercase() } + "Kt"
    return listOf(pkg, facade).filter { it.isNotEmpty() }.joinToString(".")
}
