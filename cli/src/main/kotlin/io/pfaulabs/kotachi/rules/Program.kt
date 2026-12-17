package io.pfaulabs.kotachi.rules

import io.pfaulabs.deslop.jvm.model.LibraryModels
import io.pfaulabs.deslop.jvm.model.MetaAnnotationMode
import io.pfaulabs.kotachi.semantic.Decl
import io.pfaulabs.kotachi.semantic.DeclKind
import io.pfaulabs.kotachi.semantic.FileFacts
import io.pfaulabs.kotachi.semantic.ProgramFacts
import io.pfaulabs.kotachi.semantic.Ref
import io.pfaulabs.kotachi.semantic.RefKind
import io.pfaulabs.kotachi.semantic.Suppression
import io.pfaulabs.kotachi.semantic.UnitFacts
import java.util.HashMap // determinism: lookup only
import java.util.SortedMap
import java.util.SortedSet
import java.util.TreeMap
import java.util.TreeSet

/**
 * Whole-program index over [ProgramFacts] and declarative [LibraryModels]. Ordered maps and sets
 * only for iterated collections, so every rule sees the same order on every run.
 */
class Program(
    val facts: ProgramFacts,
    val models: LibraryModels = defaultLibraryModels(),
    /** Units that modules excluded from analysis depend on: code outside the closed world may use their API. */
    val usedByExcluded: Set<String> = emptySet(),
) {
    val units: SortedMap<String, UnitFacts> = facts.units.associateByTo(TreeMap()) { it.id }
    val files: SortedMap<String, FileFacts> = facts.files.associateByTo(TreeMap()) { it.path }
    val decls: SortedMap<String, Decl> = facts.decls.associateByTo(TreeMap()) { it.key }
    val suppressions: SortedMap<String, Suppression> = facts.suppressions.associateByTo(TreeMap()) { it.id }

    /** Direct members by parent key. */
    val children: SortedMap<String, SortedSet<String>> = TreeMap()

    /** Project declarations indexed by FQ name (may have multiple overloads or modules). */
    val declsByFqName: SortedMap<String, MutableList<Decl>> = TreeMap()

    /** References into each project declaration, in source order. */
    val incoming: SortedMap<String, MutableList<Ref>> = TreeMap()

    /** References out of each declaration, in source order. */
    val outgoing: SortedMap<String, MutableList<Ref>> = TreeMap()

    /** Declarations that override each declaration directly. */
    val overriders: SortedMap<String, SortedSet<String>> = TreeMap()

    val javaIdentifiers: SortedSet<String> = facts.externalRefs.otherLangIdentifiers.toCollection(TreeSet())
    val serviceProviders: SortedSet<String> = facts.externalRefs.serviceProviders.toCollection(TreeSet())
    val resourceNames: SortedSet<String> =
        (facts.externalRefs.resourceFqNames + facts.externalRefs.serviceProviders).toCollection(TreeSet())
    val graphqlTypeFields: Map<String, Set<String>> =
        facts.externalRefs.graphqlTypeFields.mapValuesTo(TreeMap()) { (_, fields) -> fields.toCollection(TreeSet()) }
    val allGraphqlFields: Set<String> = graphqlTypeFields.values.flatten().toCollection(TreeSet())
    val bytecodeTypes: SortedSet<String> = facts.externalRefs.bytecodeTypes.toCollection(TreeSet())
    val bytecodeImplementorsBySuperFq: Map<String, SortedSet<String>> =
        facts.externalRefs.bytecodeImplementorsBySuperFq
            .mapValuesTo(TreeMap()) { (_, impls) -> impls.toCollection(TreeSet()) }
    val scannedOtherBytecode: Boolean = facts.externalRefs.scannedOtherBytecode

    internal val bytecodeMethodsByOwner = HashMap<String, MutableSet<String>>() // determinism: lookup only
    internal val bytecodeFieldsByOwner = HashMap<String, MutableSet<String>>() // determinism: lookup only
    internal val reflectiveUnitCache = HashMap<String, Boolean>() // determinism: lookup only
    internal val diUnitCache = HashMap<String, Boolean>() // determinism: lookup only
    internal val projectMetaCache = HashMap<String, Set<String>>() // determinism: lookup only
    internal val supertypeFqCache = HashMap<String, Set<String>>() // determinism: lookup only

    init {
        for (decl in facts.decls) {
            decl.parent?.let { children.getOrPut(it) { TreeSet() }.add(decl.key) }
            declsByFqName.getOrPut(decl.fqName) { ArrayList() }.add(decl)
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

        for (method in facts.externalRefs.bytecodeMethods) {
            val hash = method.indexOf('#')
            if (hash > 0) {
                val owner = method.substring(0, hash)
                val name = method.substring(hash + 1).substringBefore('(')
                bytecodeMethodsByOwner.getOrPut(owner) { TreeSet() }.add(name)
            }
        }

        for (field in facts.externalRefs.bytecodeFields) {
            val hash = field.indexOf('#')
            if (hash > 0) {
                val owner = field.substring(0, hash)
                val name = field.substring(hash + 1)
                bytecodeFieldsByOwner.getOrPut(owner) { TreeSet() }.add(name)
            }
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

    /**
     * Project-declared annotation classes that code outside annotation applications actually reads
     * (reflection such as `Ann::class.java`, published API, resources, or sibling bytecode).
     */
    val runtimeProjectAnnotations: SortedSet<String> by lazy {
        decls.values.filter { decl ->
            decl.kind == DeclKind.ANNOTATION_CLASS &&
                !isInertAnnotationName(decl.fqName) &&
                (
                    isOutsideApi(decl) ||
                        incoming[decl.key].orEmpty().any {
                            it.kind != RefKind.ANNOTATION && it.kind != RefKind.IMPORT
                        } ||
                        decl.name in javaIdentifiers ||
                        decl.fqName in resourceNames ||
                        decl.fqName in bytecodeTypes
                    )
        }.mapTo(TreeSet()) { it.fqName }
    }

    /** Project-declared annotation classes that nothing reads and that carry no framework meta-annotation. */
    internal val inertProjectAnnotations: SortedSet<String> by lazy {
        decls.values.filter { decl ->
            decl.kind == DeclKind.ANNOTATION_CLASS &&
                decl.fqName !in runtimeProjectAnnotations &&
                !hasKnownModelAnnotation(decl)
        }.mapTo(TreeSet()) { it.fqName }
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

    /** Short display name: `Outer.member` for members, `name` at top level. */
    fun displayName(decl: Decl): String {
        val parent = decl.parent?.let { decls[it] }
        return if (parent != null) "${parent.name}.${decl.name}" else decl.name
    }
}

/** Default built-in [LibraryModels] with all packs enabled and `ALL` meta-annotation expansion. */
fun defaultLibraryModels(): LibraryModels =
    LibraryModels.load(null, emptySet(), emptyList(), emptyMap(), emptyMap(), MetaAnnotationMode.ALL)

private val TYPE_NAME = Regex("""[\p{L}_][\p{L}\p{N}_]*(\.[\p{L}_][\p{L}\p{N}_]*)*""")
