package io.pfaulabs.kotachi.rules

import io.pfaulabs.deslop.jvm.model.FqMatcher
import io.pfaulabs.kotachi.semantic.Decl
import io.pfaulabs.kotachi.semantic.DeclKind
import java.util.TreeMap
import java.util.TreeSet

/** `@Suppress` ids that mean "this is unused on purpose". */
internal val DEAD_CODE_SUPPRESSIONS: Set<String> = setOf(
    "unused",
    "UNUSED",
    "UnusedPrivateMember",
    "UnusedPrivateProperty",
    "UnusedPrivateClass",
    "UnusedPrivateFunction",
)

/**
 * Scope annotations that only bind a lifecycle in naming DI containers (Dagger, Guice), where
 * classes are instantiated only when an injection site names them.
 */
private val DI_SCOPE_ANNOTATIONS = setOf(
    "javax.inject.Singleton",
    "jakarta.inject.Singleton",
    "com.google.inject.Singleton",
)

internal sealed interface RootClassification {
    data class Root(val label: String, val keepsOverrides: Boolean = true) : RootClassification

    data object Deferred : RootClassification
}

private val FRAMEWORK = RootClassification.Root("framework annotation")
private val INSTANTIATED = RootClassification.Root("framework-instantiated type", keepsOverrides = false)

/** Why each root of `unwired-code` is a root, also what the evidence line cites, and what comes alive along. */
internal class Roots(val program: Program) {
    val reasons: Map<String, RootClassification.Root>

    /**
     * Properties whose initializer registers them with their class through an inherited member
     * on the implicit `this`, as table DSLs do (`val byName = index(...)`, `val id = integer("id")`):
     * declaring them is the use.
     */
    val selfRegistering: Set<String>

    /**
     * Members a framework calls or injects on an instance (`@EventHandler`, `@Inject`, `@PostConstruct`)
     * of a class it does not create: they come alive with their class, once something creates or registers it.
     */
    val deferred: Set<String>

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
    val generatedSubtypes: Map<String, List<String>>

    /**
     * Constructor properties no runtime reads without a reference: those of plain final classes that no
     * framework, reflective serializer or data-class machinery touches. They are reported like body properties.
     */
    val plainCtorProperties: Set<String>

    private val mainClassesByUnit: Map<String, Set<String>> = program.units.mapValues { (_, unit) ->
        unit.mainClasses.mapTo(TreeSet()) { it.replace('$', '.') }
    }

    init {
        val reasonMap = TreeMap<String, RootClassification.Root>()
        val selfRegSet = TreeSet<String>()
        val deferredSet = TreeSet<String>()
        val genSubtypesMap = TreeMap<String, ArrayList<String>>()
        for (decl in program.decls.values) {
            when (val classification = classify(decl)) {
                is RootClassification.Deferred -> deferredSet += decl.key
                is RootClassification.Root -> reasonMap[decl.key] = classification
                null -> Unit
            }

            if ("registers-itself" in decl.flags) {
                selfRegSet += decl.key
            }

            if (program.isGenerated(decl) && decl.isType) {
                for (raw in decl.supertypes) {
                    val superKey = raw.rawTypeFqName()
                    if (superKey in program.decls) {
                        genSubtypesMap.getOrPut(superKey) { ArrayList() } += decl.key
                    }
                }
            }
        }

        reasons = reasonMap
        selfRegistering = selfRegSet
        deferred = deferredSet
        generatedSubtypes = genSubtypesMap
        plainCtorProperties = program.decls.values.filter { isPlainCtorProperty(it) }.mapTo(TreeSet()) { it.key }
    }

    fun keepsOverrides(key: String): Boolean = reasons[key]?.keepsOverrides == true

    fun suppressed(decl: Decl): Boolean = decl.suppressedBy.any { id ->
        program.suppressions[id]?.ids?.any { it in DEAD_CODE_SUPPRESSIONS } == true
    }

    /** [key] is a class in [nameOnly] or one of its members. */
    fun usableOnlyByName(key: String): Boolean {
        var current = program.decls[key]
        while (current != null) {
            if (current.key in nameOnly) {
                return true
            }

            current = program.parentOf(current)
        }

        return false
    }

    private fun classify(decl: Decl): RootClassification? {
        if (program.isTest(decl)) {
            return null
        }

        return entryRoot(decl)
            ?: frameworkClassification(decl)
            ?: namedRoot(program, decl)
            ?: platformRoot(decl)
    }

    private fun entryRoot(decl: Decl): RootClassification.Root? = when {
        "main" in decl.flags -> RootClassification.Root("main function")
        isApplicationMain(mainClassesByUnit, decl) -> RootClassification.Root("application main class")
        program.isEffectivelyPublic(decl) -> apiRoot(program, decl)
        else -> null
    }

    private fun frameworkClassification(decl: Decl): RootClassification? = when {
        decl.isType && hasTypeEntryRoot(decl) -> FRAMEWORK

        decl.isType && matchesRootMatcher(
            program,
            decl,
            nameOnly,
            program.models.roots().instantiatedAnnotations(),
        ) -> INSTANTIATED

        !decl.isType && hasMemberEntryRoot(decl) -> FRAMEWORK

        !decl.isType && hasBindingOrLifecycle(program, decl) ->
            if (program.parentOf(decl)?.isType == true) {
                RootClassification.Deferred
            } else {
                FRAMEWORK
            }

        decl.kind == DeclKind.PROPERTY && inEntryAnnotatedClass(decl) ->
            RootClassification.Root("property of a framework-annotated class")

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
        val owner = program.parentOf(decl)
        if (owner == null || !decl.isCtorProperty || decl.isOverride) {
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

private fun namedRoot(program: Program, decl: Decl): RootClassification.Root? = when {
    program.isBytecodeReferenced(decl) -> RootClassification.Root("named in compiled sibling bytecode")

    // An override is called through its supertype, and lives with its class.
    !decl.isPrivate && !decl.isOverride && decl.name in program.javaIdentifiers ->
        RootClassification.Root("named in Java sources or another build variant")

    namedInText(program, decl) -> RootClassification.Root("named in a resource or string")

    else -> null
}

private fun apiRoot(program: Program, decl: Decl): RootClassification.Root? = when {
    program.units[decl.unit]?.isLibrary == true -> RootClassification.Root("public API of a published module")
    decl.unit in program.usedByExcluded -> RootClassification.Root("public API used by excluded modules")
    else -> null
}

private fun hasBindingOrLifecycle(program: Program, decl: Decl): Boolean = program.hasAnyAnnotation(
    decl,
    program.models.roots().bindingAnnotations(),
    program.models.annotations().lifecycleAnnotations(),
)

private fun matchesRootMatcher(program: Program, decl: Decl, nameOnly: Set<String>, matcher: FqMatcher): Boolean {
    if (matcher.isEmpty() || decl.annotationUses.isEmpty()) {
        return false
    }

    val daggerOrGuice = program.hasDiContainer(decl.unit)
    val serializers = program.models.reflection().serializerTypeAnnotations()
    for (annotation in decl.annotationUses) {
        if (daggerOrGuice && decl.kind != DeclKind.FUN &&
            program.annotationMatches(annotation) { it in DI_SCOPE_ANNOTATIONS }
        ) {
            continue
        }

        if (decl.key in nameOnly && !serializers.isEmpty() &&
            program.annotationMatches(annotation, serializers::matches)
        ) {
            continue
        }

        if (program.annotationMatches(annotation, matcher::matches)) {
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
    return program.hasRuntimeProjectAnnotation(decl) ||
        program.hasAnyAnnotation(
            decl,
            roots.entryAnnotations(),
            roots.instantiatedAnnotations(),
            roots.bindingAnnotations(),
            reflection.serializerTypeAnnotations(),
        ) ||
        program.hasAnyAnnotation(decl, bp.entityAnnotations(), cfg.annotations(), cfg.fieldAnnotations())
}

private fun isApplicationMain(mainClassesByUnit: Map<String, Set<String>>, decl: Decl): Boolean {
    val mainClasses = mainClassesByUnit[decl.unit].orEmpty()
    if (mainClasses.isEmpty()) {
        return false
    }

    if (decl.isType) {
        return decl.fqName in mainClasses
    }

    return decl.kind == DeclKind.FUN && decl.parent == null && decl.name == "main" &&
        fileFacadeName(decl) in mainClasses
}

private fun platformRoot(decl: Decl): RootClassification.Root? = when {
    // An `expect` shares its key with its `actual`, so the uses of either count, except for an `actual typealias`,
    // whose `expect class` has a key of another kind.
    "external" in decl.flags || ("actual" in decl.flags && decl.kind == DeclKind.TYPEALIAS) ->
        RootClassification.Root("platform declaration")

    "operator" in decl.flags && decl.parent == null -> RootClassification.Root("top-level operator")

    else -> null
}

private fun namedInText(program: Program, decl: Decl): Boolean {
    if (decl.fqName in program.resourceNames) {
        return true
    }

    if (decl.parent == null && !decl.isType) {
        val jvmName = "${fileFacadeName(decl)}.${decl.name}"
        if (jvmName in program.resourceNames) {
            return true
        }
    }

    return false
}
