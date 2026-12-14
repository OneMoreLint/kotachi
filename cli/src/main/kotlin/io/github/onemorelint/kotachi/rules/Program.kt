package io.github.onemorelint.kotachi.rules

import io.github.onemorelint.kotachi.semantic.Decl
import io.github.onemorelint.kotachi.semantic.DeclKind
import io.github.onemorelint.kotachi.semantic.FileFacts
import io.github.onemorelint.kotachi.semantic.ProgramFacts
import io.github.onemorelint.kotachi.semantic.Ref
import io.github.onemorelint.kotachi.semantic.RefKind
import io.github.onemorelint.kotachi.semantic.Suppression
import io.github.onemorelint.kotachi.semantic.UnitFacts
import java.util.SortedMap
import java.util.SortedSet
import java.util.TreeMap
import java.util.TreeSet

/**
 * Whole-program index over [ProgramFacts]. Ordered maps and sets only, so every rule that
 * iterates it sees the same order on every run.
 */
class Program(
    val facts: ProgramFacts,
    /** Units that modules excluded from analysis depend on: code outside the closed world may use their API. */
    val usedByExcluded: Set<String> = emptySet(),
) {
    val units: SortedMap<String, UnitFacts> = facts.units.associateByTo(TreeMap()) { it.id }
    val files: SortedMap<String, FileFacts> = facts.files.associateByTo(TreeMap()) { it.path }
    val decls: SortedMap<String, Decl> = facts.decls.associateByTo(TreeMap()) { it.key }
    val suppressions: SortedMap<String, Suppression> = facts.suppressions.associateByTo(TreeMap()) { it.id }

    /** Direct members by parent key. */
    val children: SortedMap<String, SortedSet<String>> = TreeMap()

    /** References into each project declaration, in source order. */
    val incoming: SortedMap<String, MutableList<Ref>> = TreeMap()

    /** References out of each declaration, in source order. */
    val outgoing: SortedMap<String, MutableList<Ref>> = TreeMap()

    /** Declarations that override each declaration directly. */
    val overriders: SortedMap<String, SortedSet<String>> = TreeMap()

    val javaIdentifiers: SortedSet<String> = facts.javaIdentifiers.toCollection(TreeSet())
    val resourceNames: SortedSet<String> = facts.resourceNames.toCollection(TreeSet())

    init {
        for (decl in facts.decls) {
            decl.parent?.let { children.getOrPut(it) { TreeSet() }.add(decl.key) }
            for (overridden in decl.overrides) {
                overriders.getOrPut(overridden) { TreeSet() }.add(decl.key)
            }
        }

        for (ref in facts.refs) {
            if (ref.to in decls) {
                incoming.getOrPut(ref.to) { ArrayList() }.add(ref)
            }

            ref.from?.let { outgoing.getOrPut(it) { ArrayList() }.add(ref) }
        }
    }

    /**
     * Classes whose values cross into native code: types of `external` functions' parameters and
     * results, and the property types of those, transitively. Native code reads their fields through
     * JNI, where kotachi cannot see.
     */
    val nativeVisible: SortedSet<String> by lazy {
        val classes = decls.values.filter { it.kind == DeclKind.CLASS }.groupBy { it.fqName }
        val found = TreeSet<String>()
        val pending = ArrayDeque<String>()
        fun reach(type: String?) {
            for (name in TYPE_NAME.findAll(type ?: return)) {
                classes[name.value].orEmpty().filter { found.add(it.key) }.forEach { pending += it.key }
            }
        }

        decls.values.filter { "external" in it.flags }.forEach { function ->
            function.params.forEach { reach(it.type) }
            reach(function.returnType)
        }
        while (pending.isNotEmpty()) {
            children[pending.removeFirst()].orEmpty().mapNotNull { decls[it] }
                .filter { it.kind == DeclKind.PROPERTY }
                .forEach { reach(it.returnType) }
        }

        found
    }

    fun isTest(decl: Decl): Boolean = units[decl.unit]?.isTest == true

    fun isGenerated(decl: Decl): Boolean = files[decl.pos.file]?.isGenerated == true

    fun isTestRef(ref: Ref): Boolean = "test" in ref.flags

    /** Kinds of reference that are uses; imports are not. */
    fun isUse(ref: Ref): Boolean = ref.kind != RefKind.IMPORT

    /**
     * Uses of a property that take its value out. An assignment (`x = 1`, `x += 1`, `x++` as a
     * statement) is not one, nor is the name of a named argument (`Config(port = 1)`), which passes
     * a value in. An increment whose result is used (`"t${n++}"`) is one.
     */
    fun reads(decl: Decl): List<Ref> = incoming[decl.key].orEmpty().filter { ref ->
        isUse(ref) && "argument-name" !in ref.flags && (ref.kind != RefKind.WRITE || "value-used" in ref.flags)
    }

    /** Assignments to a property: `x = 1`, `x += 1`, `x++`. */
    fun writes(decl: Decl): List<Ref> = incoming[decl.key].orEmpty().filter { it.kind == RefKind.WRITE }

    /** The chain of enclosing declarations, innermost first, not including [decl]. */
    fun ancestors(decl: Decl): List<Decl> {
        val result = ArrayList<Decl>()
        var current = decl.parent?.let { decls[it] }
        while (current != null) {
            result += current
            current = current.parent?.let { decls[it] }
        }

        return result
    }

    /** Public or protected here and in every enclosing class: reachable by code outside the module. */
    fun isEffectivelyPublic(decl: Decl): Boolean =
        (listOf(decl) + ancestors(decl)).all { it.visibility == "public" || it.visibility == "protected" } ||
            "kotlin.PublishedApi" in decl.annotations

    /**
     * Callers kotachi cannot see may use it: public API of a published module, or of a module an excluded one
     * depends on.
     */
    fun isOutsideApi(decl: Decl): Boolean =
        (units[decl.unit]?.isLibrary == true || decl.unit in usedByExcluded) && isEffectivelyPublic(decl)

    /**
     * Annotation classes declared here that nothing can act on: their own annotations are inert
     * (`@Retention`, `@Target`), and no code, Java or resource names them except to annotate.
     * A framework knows only its own annotations and those meta-annotated with them.
     */
    internal val inertProjectAnnotations: SortedSet<String> by lazy {
        decls.values.filter { decl ->
            decl.kind == DeclKind.ANNOTATION_CLASS && !isOutsideApi(decl) &&
                decl.annotations.none { isFrameworkAnnotationName(it) } &&
                incoming[decl.key].orEmpty().all { it.kind == RefKind.ANNOTATION || it.kind == RefKind.IMPORT } &&
                decl.name !in javaIdentifiers && decl.fqName !in resourceNames
        }.mapTo(TreeSet()) { it.fqName }
    }

    /** Annotations other than Kotlin's and the JDK's own: a framework may call or construct the declaration. */
    fun hasFrameworkAnnotation(decl: Decl): Boolean = decl.annotations.any { isFrameworkAnnotation(it) }

    /** Short display name: `Outer.member` for members, `name` at top level. */
    fun displayName(decl: Decl): String {
        val parent = decl.parent?.let { decls[it] }
        return if (parent != null) "${parent.name}.${decl.name}" else decl.name
    }
}

/** [name] is not Kotlin's or the JDK's, nor declared here for no one to act on. */
internal fun Program.isFrameworkAnnotation(name: String): Boolean =
    isFrameworkAnnotationName(name) && name !in inertProjectAnnotations

/** Handed to a call as a type or a class literal (`fromJson<Page>()`, `Page::class.java`): reflection may use it. */
internal fun Program.handedToCallAsType(decl: Decl): Boolean = incoming[decl.key].orEmpty().any {
    it.kind == RefKind.CALLABLE_REF || (it.kind != RefKind.CALL && it.argOf != null)
}

/** Java or inactive-variant sources name [decl] or its JVM getter (`getFoo`, `isFoo`). */
internal fun Program.isJavaPropertyReferenced(decl: Decl): Boolean {
    val capitalized = decl.name.replaceFirstChar { it.uppercase() }
    return listOf(decl.name, "get$capitalized", "is$capitalized").any { it in javaIdentifiers }
}

private fun isFrameworkAnnotationName(name: String): Boolean = name in LIFECYCLE_ANNOTATIONS ||
    (name !in INERT_ANNOTATIONS && INERT_ANNOTATION_PACKAGES.none { name.startsWith(it) })

/** Annotations in otherwise inert packages that a container acts on: it calls or injects the declaration. */
private val LIFECYCLE_ANNOTATIONS = setOf(
    "javax.annotation.PostConstruct",
    "javax.annotation.PreDestroy",
    "javax.annotation.Resource",
    "jakarta.annotation.PostConstruct",
    "jakarta.annotation.PreDestroy",
    "jakarta.annotation.Resource",
)

/** Annotation packages that say nothing about who calls a declaration. */
private val INERT_ANNOTATION_PACKAGES = listOf(
    "kotlin.",
    "java.lang.",
    "org.jetbrains.annotations.",
    "javax.annotation.",
    "jakarta.annotation.",
    "androidx.annotation.",
    "com.google.errorprone.annotations.",
    "org.jspecify.",
    "edu.umd.cs.findbugs.annotations.",
    "com.google.common.annotations.",
    "kotlinx.coroutines.",
    // Compose's own annotations (`@Composable`, `@Stable`) mark how code runs, not who calls it.
    "androidx.compose.runtime.",
    "android.annotation.",
)

/** Individual non-framework annotations in packages that also hold framework entry points (`@Serializable`). */
private val INERT_ANNOTATIONS = setOf(
    "kotlinx.serialization.ExperimentalSerializationApi",
)

private val TYPE_NAME = Regex("""[\p{L}_][\p{L}\p{N}_]*(\.[\p{L}_][\p{L}\p{N}_]*)*""")
