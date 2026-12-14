package io.github.onemorelint.kotachi.rules

import io.github.onemorelint.kotachi.semantic.Decl
import io.github.onemorelint.kotachi.semantic.DeclKind
import java.util.TreeMap
import java.util.TreeSet

/** Annotations in otherwise inert packages that do make a declaration reachable from outside. */
private val ROOT_ANNOTATIONS = setOf("kotlin.js.JsExport", "kotlin.jvm.JvmStatic", "kotlin.native.CName")

/**
 * Annotations that ask a processor or a compiler plugin for a codec of the class. The codec is used by
 * whoever (de)serializes the type, and that code names it; the annotation itself uses nothing.
 */
private val CODEC_ANNOTATIONS = setOf(
    "kotlinx.serialization.Serializable",
    "com.squareup.moshi.JsonClass",
    "ru.tinkoff.kora.json.common.annotation.Json",
)

/**
 * Annotations that let a dependency injector create the class. Dagger, Hilt and Guice do when an injection site,
 * which names the class, asks for it, so there they make nothing reachable; Spring and Micronaut also look beans up
 * by type. `@Inject` on a function does: the injector calls it.
 */
private val INJECTION_MARKERS = setOf(
    "javax.inject.Inject",
    "jakarta.inject.Inject",
    "com.google.inject.Inject",
    "javax.inject.Singleton",
    "jakarta.inject.Singleton",
    "com.google.inject.Singleton",
    "dagger.Reusable",
    "dagger.assisted.AssistedInject",
    "dagger.assisted.AssistedFactory",
    "dagger.hilt.android.lifecycle.HiltViewModel",
    // Android creates entry points from the manifest and layouts, whose names kotachi reads.
    "dagger.hilt.android.AndroidEntryPoint",
    "dagger.hilt.android.HiltAndroidApp",
)
private val INJECTION_MARKER_PACKAGES = listOf("dagger.hilt.android.scopes.", "dagger.hilt.android.qualifiers.")

/** Packages of frameworks that find and create the class from its annotated members: test runners, JMH. */
private val CREATING_FRAMEWORKS = listOf("org.junit.", "org.testng.", "kotlin.test.", "org.openjdk.jmh.", "io.kotest.")

/** Injectors on a unit's classpath that create a class only for an injection site that names it. */
private val NAMING_INJECTORS = Regex("""(dagger|guice)-\d.*\.jar""")

/** Libraries on a unit's classpath that read and write the fields of any object by reflection. */
private val REFLECTIVE_SERIALIZERS =
    Regex("""(jackson-databind|gson|moshi|firebase-firestore|firebase-database)-.*\.jar""")

internal val TYPE_KINDS = setOf(
    DeclKind.CLASS,
    DeclKind.INTERFACE,
    DeclKind.OBJECT,
    DeclKind.ENUM_CLASS,
    DeclKind.ANNOTATION_CLASS,
)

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
     * Members a framework calls on an instance (`@EventHandler`, `@Scheduled`) of a class it does not
     * create: they come alive with their class, once something creates or registers it.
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
     * Constructor properties no runtime reads without a reference: those of plain final classes that no
     * framework, reflective serializer or data-class machinery touches. They are reported like body properties.
     */
    val plainCtorProperties: Set<String>

    private val mainClassesByUnit: Map<String, Set<String>> = program.units.mapValues { (_, unit) ->
        unit.mainClasses.mapTo(TreeSet()) { it.replace('$', '.') }
    }

    private val reflectiveUnits: Set<String> = program.units.filterValues { unit ->
        unit.libraries.any { REFLECTIVE_SERIALIZERS.matches(it) }
    }.keys

    private val namingInjectorUnits: Set<String> = program.units.filterValues { unit ->
        unit.libraries.any { NAMING_INJECTORS.matches(it) }
    }.keys

    init {
        for (decl in program.decls.values) {
            val reason = reason(decl)
            if (reason == FRAMEWORK && isInstanceMember(decl)) {
                deferred += decl.key
            } else if (reason != null) {
                reasons[decl.key] = reason
            }

            if ("registers-itself" in decl.flags) {
                selfRegistering += decl.key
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

        return when {
            "main" in decl.flags -> "main function"
            isApplicationMain(decl) -> "application main class"
            program.isGenerated(decl) -> "generated code"
            program.isEffectivelyPublic(decl) && apiReason(decl) != null -> apiReason(decl)
            hasRootAnnotation(decl) -> FRAMEWORK
            decl.kind == DeclKind.PROPERTY && inAnnotatedClass(decl) -> "property of a framework-annotated class"
            else -> namedReason(decl) ?: platformReason(decl)
        }
    }

    private fun namedReason(decl: Decl): String? = when {
        // An override is called through its supertype, and lives with its class.
        decl.visibility != "private" && "override" !in decl.flags && decl.name in program.javaIdentifiers ->
            "named in Java sources or another build variant"

        namedInText(program, decl) -> "named in a resource or string"

        else -> null
    }

    private fun apiReason(decl: Decl): String? = when {
        program.units[decl.unit]?.isLibrary == true -> "public API of a published module"
        decl.unit in program.usedByExcluded -> "public API used by excluded modules"
        else -> null
    }

    /** A member of a class that carries no framework annotation itself, nor one whose framework creates it. */
    private fun isInstanceMember(decl: Decl): Boolean {
        val parent = decl.parent?.let { program.decls[it] } ?: return false
        val creates = decl.annotations.any { name -> CREATING_FRAMEWORKS.any { name.startsWith(it) } }
        return parent.kind == DeclKind.CLASS && !creates && !hasRootAnnotation(parent) && !inAnnotatedClass(parent)
    }

    private fun hasRootAnnotation(decl: Decl): Boolean = decl.annotations.any { annotation ->
        (annotation in ROOT_ANNOTATIONS || program.isFrameworkAnnotation(annotation)) &&
            !(annotation in CODEC_ANNOTATIONS && decl.key in nameOnly) &&
            !(isInjectionMarker(annotation) && decl.kind != DeclKind.FUN && decl.unit in namingInjectorUnits)
    }

    private fun inAnnotatedClass(decl: Decl): Boolean = program.ancestors(decl).any { parent ->
        hasRootAnnotation(parent) && parent.kind != DeclKind.ANNOTATION_CLASS
    }

    private fun isPlainCtorProperty(decl: Decl): Boolean {
        val owner = decl.parent?.let { program.decls[it] }
        if (owner == null || "ctor-property" !in decl.flags || "override" in decl.flags) {
            return false
        }

        val machinery = listOf("data", "value", "inline", "expect", "actual", "external")
        if (owner.kind != DeclKind.CLASS || owner.flags.any { it in machinery } || owner.unit in reflectiveUnits) {
            return false
        }

        // A class created by code kotachi cannot see (Java, a resource, a framework) has its constructor fixed by it.
        return owner.key !in reasons &&
            !program.hasFrameworkAnnotation(owner) && !program.hasFrameworkAnnotation(decl) &&
            !program.handedToCallAsType(owner) && owner.key !in program.nativeVisible &&
            !program.isJavaPropertyReferenced(decl)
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

    private companion object {
        const val FRAMEWORK = "framework annotation"
    }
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

private fun fileFacadeName(decl: Decl): String {
    val pkg = decl.fqName.removeSuffix(decl.name).removeSuffix(".")
    val facade =
        decl.pos.file.substringAfterLast('/').removeSuffix(".kt").replaceFirstChar { it.uppercase() } + "Kt"
    return listOf(pkg, facade).filter { it.isNotEmpty() }.joinToString(".")
}

private fun isInjectionMarker(annotation: String): Boolean =
    annotation in INJECTION_MARKERS || INJECTION_MARKER_PACKAGES.any { annotation.startsWith(it) }
