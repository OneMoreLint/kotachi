package io.pfaulabs.kotachi.rules

import io.pfaulabs.deslop.jvm.model.LibraryModels
import io.pfaulabs.kotachi.semantic.Decl
import io.pfaulabs.kotachi.semantic.DeclKind
import io.pfaulabs.kotachi.semantic.EXT_PREFIX
import io.pfaulabs.kotachi.semantic.FileFacts
import io.pfaulabs.kotachi.semantic.ProgramFacts
import io.pfaulabs.kotachi.semantic.Ref
import io.pfaulabs.kotachi.semantic.RefKind
import io.pfaulabs.kotachi.semantic.Suppression
import io.pfaulabs.kotachi.semantic.UnitFacts
import java.util.HashMap // determinism: lookup only
import java.util.TreeMap
import java.util.TreeSet

internal val TYPE_KINDS: Set<DeclKind> = setOf(
    DeclKind.CLASS,
    DeclKind.INTERFACE,
    DeclKind.OBJECT,
    DeclKind.ENUM_CLASS,
    DeclKind.ANNOTATION_CLASS,
)

internal val TYPE_NAME = Regex("""[\p{L}_][\p{L}\p{N}_]*(\.[\p{L}_][\p{L}\p{N}_]*)*""")

internal val Decl.isOverride: Boolean get() = "override" in flags
internal val Decl.isCtorProperty: Boolean get() = "ctor-property" in flags
internal val Decl.isAbstract: Boolean get() = modality == "abstract" || "abstract" in flags
internal val Decl.isPrivate: Boolean get() = visibility == "private"
internal val Decl.isType: Boolean get() = kind in TYPE_KINDS

internal val Ref.isExternal: Boolean get() = to.startsWith(EXT_PREFIX)
internal val Ref.externalFqName: String get() = to.removePrefix(EXT_PREFIX)

internal fun String.rawTypeFqName(): String = removeSuffix("?").substringBefore('<')

/**
 * Whole-program index over [ProgramFacts] and declarative [LibraryModels]. Ordered maps and sets
 * only for iterated collections, so every rule sees the same order on every run.
 */
internal class Program(
    val facts: ProgramFacts,
    val models: LibraryModels,
    /** Units that modules excluded from analysis depend on: code outside the closed world may use their API. */
    val usedByExcluded: Set<String> = emptySet(),
) {
    val units: Map<String, UnitFacts> = facts.units.associateByTo(TreeMap()) { it.id }
    val files: Map<String, FileFacts> = facts.files.associateByTo(TreeMap()) { it.path }
    val decls: Map<String, Decl> = facts.decls.associateByTo(TreeMap()) { it.key }
    val suppressions: Map<String, Suppression> = facts.suppressions.associateByTo(TreeMap()) { it.id }

    /** Direct members by parent key. */
    val children: Map<String, Set<String>>

    /** Project declarations indexed by FQ name (may have multiple overloads or modules). */
    val declsByFqName: Map<String, List<Decl>>

    /** References into each project declaration, in source order. */
    val incoming: Map<String, List<Ref>>

    /** References out of each declaration, in source order. */
    val outgoing: Map<String, List<Ref>>

    /** Declarations that override each declaration directly. */
    val overriders: Map<String, Set<String>>

    val javaIdentifiers: Set<String> = facts.externalRefs.otherLangIdentifiers.toCollection(TreeSet())
    val resourceNames: Set<String> = facts.externalRefs.resourceFqNames.toCollection(TreeSet())
    val graphqlTypeFields: Map<String, Set<String>> =
        facts.externalRefs.graphqlTypeFields.mapValuesTo(TreeMap()) { (_, fields) -> fields.toCollection(TreeSet()) }
    val allGraphqlFields: Set<String> = graphqlTypeFields.values.flatten().toCollection(TreeSet())
    val bytecodeTypes: Set<String> = facts.externalRefs.bytecodeTypes.toCollection(TreeSet())
    val bytecodeImplementorsBySuperFq: Map<String, Set<String>> =
        facts.externalRefs.bytecodeImplementorsBySuperFq
            .mapValuesTo(TreeMap()) { (_, impls) -> impls.toCollection(TreeSet()) }
    val scannedOtherBytecode: Boolean = facts.externalRefs.scannedOtherBytecode

    val bytecodeMethodsByOwner: Map<String, Set<String>>
    val bytecodeFieldsByOwner: Map<String, Set<String>>
    val reflectiveUnitCache = HashMap<String, Boolean>() // determinism: lookup only
    val diUnitCache = HashMap<String, Boolean>() // determinism: lookup only
    val projectMetaCache = HashMap<String, Set<String>>() // determinism: lookup only
    val supertypeFqCache = HashMap<String, Set<String>>() // determinism: lookup only

    init {
        val childIndex = TreeMap<String, TreeSet<String>>()
        val fqIndex = TreeMap<String, ArrayList<Decl>>()
        val overriderIndex = TreeMap<String, TreeSet<String>>()
        for (decl in facts.decls) {
            decl.parent?.let { childIndex.getOrPut(it) { TreeSet() }.add(decl.key) }
            fqIndex.getOrPut(decl.fqName) { ArrayList() }.add(decl)
            for (overridden in decl.overrides) {
                overriderIndex.getOrPut(overridden) { TreeSet() }.add(decl.key)
            }
        }

        val inIndex = TreeMap<String, ArrayList<Ref>>()
        val outIndex = TreeMap<String, ArrayList<Ref>>()
        for (ref in facts.refs) {
            if (ref.to in decls) {
                inIndex.getOrPut(ref.to) { ArrayList() }.add(ref)
            }

            ref.from?.let { outIndex.getOrPut(it) { ArrayList() }.add(ref) }
        }

        val methodsIndex = HashMap<String, TreeSet<String>>() // determinism: lookup only
        for (method in facts.externalRefs.bytecodeMethods) {
            val hash = method.indexOf('#')
            if (hash > 0) {
                val owner = method.substring(0, hash)
                val name = method.substring(hash + 1).substringBefore('(')
                methodsIndex.getOrPut(owner) { TreeSet() }.add(name)
            }
        }

        val fieldsIndex = HashMap<String, TreeSet<String>>() // determinism: lookup only
        for (field in facts.externalRefs.bytecodeFields) {
            val hash = field.indexOf('#')
            if (hash > 0) {
                val owner = field.substring(0, hash)
                val name = field.substring(hash + 1)
                fieldsIndex.getOrPut(owner) { TreeSet() }.add(name)
            }
        }

        children = childIndex
        declsByFqName = fqIndex
        overriders = overriderIndex
        incoming = inIndex
        outgoing = outIndex
        bytecodeMethodsByOwner = methodsIndex
        bytecodeFieldsByOwner = fieldsIndex
    }

    /**
     * Classes whose values cross into native code: types of `external` functions' parameters and
     * results, and the property types of those, transitively. Native code reads their fields through
     * JNI, where kotachi cannot see.
     */
    val nativeVisible: Set<String> by lazy {
        val found = TreeSet<String>()
        val pending = ArrayDeque<String>()

        fun reach(type: String?) {
            for (name in TYPE_NAME.findAll(type ?: return)) {
                declsByFqName[name.value].orEmpty()
                    .filter { it.kind == DeclKind.CLASS && found.add(it.key) }
                    .forEach { pending += it.key }
            }
        }

        decls.values.filter { "external" in it.flags }.forEach { function ->
            function.params.forEach { reach(it.type) }
            reach(function.returnType)
        }
        while (pending.isNotEmpty()) {
            childDecls(pending.removeFirst())
                .filter { it.kind == DeclKind.PROPERTY }
                .forEach { reach(it.returnType) }
        }

        found
    }

    /**
     * Project-declared annotation classes that code outside annotation applications actually reads
     * (reflection such as `Ann::class.java`, published API, resources, or sibling bytecode).
     */
    val runtimeProjectAnnotations: Set<String> by lazy {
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
    val inertProjectAnnotations: Set<String> by lazy {
        decls.values.filter { decl ->
            decl.kind == DeclKind.ANNOTATION_CLASS &&
                decl.fqName !in runtimeProjectAnnotations &&
                decl.annotationUses.none { matchesAnyModelAnnotation(it) }
        }.mapTo(TreeSet()) { it.fqName }
    }

    val annotationRefs: AnnotationRefResolver by lazy { AnnotationRefResolver(this) }

    val unwiredRoots: Roots by lazy { Roots(this) }

    /** Declarations production code reaches from its entry points; tests left out. */
    val productionLive: Set<String> by lazy {
        Reachability(this, unwiredRoots).live(includeTests = false, honorSuppressions = true)
    }

    fun isTest(decl: Decl): Boolean = units[decl.unit]?.isTest == true

    fun isGenerated(decl: Decl): Boolean = files[decl.pos.file]?.isGenerated == true

    fun isProduction(decl: Decl): Boolean = !isTest(decl) && !isGenerated(decl)

    fun isProduction(file: FileFacts): Boolean = !file.isGenerated && units[file.unit]?.isTest == false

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

    fun isInertAnnotationName(fqName: String): Boolean {
        val annos = models.annotations()
        if (annos.lifecycleAnnotations().matches(fqName)) {
            return false
        }

        return annos.inertAnnotations().matches(fqName) || annos.inertPackages().matches(fqName)
    }
}

internal fun Program.parentOf(decl: Decl): Decl? = decl.parent?.let { decls[it] }

internal fun Program.childDecls(key: String): List<Decl> = children[key].orEmpty().mapNotNull { decls[it] }

/** The chain of enclosing declarations, innermost first, not including [decl]. */
internal fun Program.ancestors(decl: Decl): List<Decl> {
    val result = ArrayList<Decl>()
    var current = parentOf(decl)
    while (current != null) {
        result += current
        current = parentOf(current)
    }

    return result
}

/** Public or protected here and in every enclosing class: reachable by code outside the module. */
internal fun Program.isEffectivelyPublic(decl: Decl): Boolean {
    if (decl.annotationUses.any { it.fqName == "kotlin.PublishedApi" }) {
        return true
    }

    var current: Decl? = decl
    while (current != null) {
        if (current.visibility != "public" && current.visibility != "protected") {
            return false
        }

        current = parentOf(current)
    }

    return true
}

/**
 * Callers kotachi cannot see may use it: public API of a published module, or of a module an excluded one
 * depends on.
 */
internal fun Program.isOutsideApi(decl: Decl): Boolean =
    (units[decl.unit]?.isLibrary == true || decl.unit in usedByExcluded) && isEffectivelyPublic(decl)

/** Short display name: `Outer.member` for members, `name` at top level. */
internal fun Program.displayName(decl: Decl): String {
    val parent = parentOf(decl)
    return if (parent != null) "${parent.name}.${decl.name}" else decl.name
}

/** Transitive supertype FQCNs of [decl], covering both project and external (`ext|`) supertypes. */
internal fun Program.supertypeFqNames(decl: Decl): Set<String> = supertypeFqCache.getOrPut(decl.key) {
    val visited = TreeSet<String>()
    val seenKeys = TreeSet<String>()
    val queue = ArrayDeque<Decl>()
    seenKeys += decl.key
    queue.addLast(decl)
    while (queue.isNotEmpty()) {
        val current = queue.removeFirst()
        for (raw in current.supertypes) {
            val stripped = raw.rawTypeFqName()
            if (stripped.startsWith(EXT_PREFIX)) {
                visited += stripped.removePrefix(EXT_PREFIX)
            } else {
                val target = decls[stripped]
                if (target != null) {
                    visited += target.fqName
                    if (seenKeys.add(target.key)) {
                        queue.addLast(target)
                    }
                }
            }
        }
    }

    visited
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
