package io.pfaulabs.kotachi.semantic

import kotlinx.serialization.Serializable

/**
 * Bumped on every change to the shape or meaning of [ProgramFacts]. Facts with another
 * version are never read: they come from another kotachi and are treated as absent.
 */
const val FACTS_FORMAT_VERSION = 16

/** Prefix on [Ref.to], [Decl.overrides], [Decl.supertypes], and [Frame.callee] for targets outside the project. */
const val EXT_PREFIX = "ext|"

/** [Frame.dispatcher] of a dispatcher kotachi cannot follow: a parameter, a `var`, a project function's result. */
const val INJECTED_DISPATCHER = "<injected>"

/** Compiler diagnostic factory names for null handling that the static type already rules out. */
object NullWarnings {
    const val UNNECESSARY_SAFE_CALL = "UNNECESSARY_SAFE_CALL"
    const val UNNECESSARY_NOT_NULL_ASSERTION = "UNNECESSARY_NOT_NULL_ASSERTION"
    const val USELESS_ELVIS = "USELESS_ELVIS"
    const val USELESS_ELVIS_RIGHT_IS_NULL = "USELESS_ELVIS_RIGHT_IS_NULL"
    const val SENSELESS_COMPARISON = "SENSELESS_COMPARISON"
    const val SENSELESS_NULL_IN_WHEN = "SENSELESS_NULL_IN_WHEN"

    val ALL: Set<String> = setOf(
        UNNECESSARY_SAFE_CALL,
        UNNECESSARY_NOT_NULL_ASSERTION,
        USELESS_ELVIS,
        USELESS_ELVIS_RIGHT_IS_NULL,
        SENSELESS_COMPARISON,
        SENSELESS_NULL_IN_WHEN,
    )
}

/**
 * Everything the rules know about a program, extracted in one run from one build model.
 *
 * Pointer-free and totally ordered: every list is sorted by a total key before it leaves
 * the extractor, so two runs over the same sources serialize to identical bytes.
 *
 * Declaration keys have the form `<unit>|<kind>|<qualified name>[(<parameter types>)]`,
 * for example `:core/main|fun|demo.core.over(kotlin.Int)`. The unit prefix keeps equal
 * names in different modules and source sets apart; the parameter list keeps overloads
 * apart. Targets outside the project are `ext|<qualified name>`.
 */
@Serializable
data class ProgramFacts(
    val formatVersion: Int,
    val units: List<UnitFacts>,
    val files: List<FileFacts>,
    val decls: List<Decl>,
    /** References to project declarations, plus [RefKind.CALL] references to external (`ext|...`) targets. */
    val refs: List<Ref>,
    val suppressions: List<Suppression>,
    /** External references from resources, GraphQL schemas, sibling sources, and compiled sibling bytecode. */
    val externalRefs: ExternalRefs = ExternalRefs(),
    /** Functions whose body only returns a constant and that carry a comment; see [Stub]. */
    val stubs: List<Stub>,
)

@Serializable
data class ExternalRefs(
    /** Identifiers in uncompiled sibling sources (Java, Groovy, Scala) and inactive Kotlin variants/targets. */
    val otherLangIdentifiers: List<String> = emptyList(),
    /** Fully-qualified names in resources, SPI/Spring registrations, `plugin.yml`, manifests, and string literals. */
    val resourceFqNames: List<String> = emptyList(),
    /** GraphQL SDL `typeName -> fieldNames` mappings from `*.graphql` / `*.graphqls` / `*.gql`. */
    val graphqlTypeFields: Map<String, List<String>> = emptyMap(),
    /** Types referenced in compiled sibling Java/Groovy/Scala bytecode. */
    val bytecodeTypes: List<String> = emptyList(),
    /** Methods referenced in compiled sibling bytecode (`Owner#name(params)`). */
    val bytecodeMethods: List<String> = emptyList(),
    /** Fields referenced in compiled sibling bytecode (`Owner#field`). */
    val bytecodeFields: List<String> = emptyList(),
    /** Supertype FQCN to implementing class/lambda markers from compiled sibling bytecode. */
    val bytecodeImplementorsBySuperFq: Map<String, List<String>> = emptyMap(),
    /** True when at least one compiled sibling `.class` file was parsed. */
    val scannedOtherBytecode: Boolean = false,
)

@Serializable
data class UnitFacts(
    val id: String,
    val projectPath: String,
    val sourceSet: String,
    val isTest: Boolean,
    val isLibrary: Boolean,
    val mainClasses: List<String>,
    /** File names of the libraries on the unit's classpath, as `jackson-databind-2.17.2.jar`. */
    val libraries: List<String> = emptyList(),
    /** Resolved external Maven dependency coordinates (`group:artifact:version`). */
    val externalArtifacts: List<String> = emptyList(),
)

@Serializable
data class FileFacts(
    val path: String,
    val unit: String,
    val packageName: String,
    val isGenerated: Boolean,
    val directives: List<Directive> = emptyList(),
    /** Lines that hold code, not blank and not only a comment. */
    val codeLines: Int = 0,
)

/** A `kotachi-ignore` comment. */
@Serializable
data class Directive(
    val pos: Pos,
    /** `line` silences the next declaration or code line; `file` silences the whole file. */
    val scope: String,
    val rules: List<String>,
    val reason: String?,
    /** Inclusive 1-based line range a `line` directive covers; `0` when nothing follows it. */
    val startLine: Int = 0,
    val endLine: Int = 0,
)

/** A source range: 1-based lines and columns (UTF-16 units, like the Kotlin compiler). */
@Serializable
data class Pos(val file: String, val line: Int, val col: Int, val endLine: Int, val endCol: Int) : Comparable<Pos> {
    override fun compareTo(other: Pos): Int {
        var cmp = file.compareTo(other.file)
        if (cmp != 0) {
            return cmp
        }

        cmp = line.compareTo(other.line)
        if (cmp != 0) {
            return cmp
        }

        cmp = col.compareTo(other.col)
        if (cmp != 0) {
            return cmp
        }

        cmp = endLine.compareTo(other.endLine)
        if (cmp != 0) {
            return cmp
        }

        return endCol.compareTo(other.endCol)
    }

    override fun toString(): String = "$file:$line:$col"
}

@Serializable
enum class DeclKind {
    CLASS,
    INTERFACE,
    OBJECT,
    COMPANION,
    ENUM_CLASS,
    ANNOTATION_CLASS,
    ENUM_ENTRY,
    FUN,
    PROPERTY,
    TYPEALIAS,
}

@Serializable
data class Decl(
    val key: String,
    val kind: DeclKind,
    val name: String,
    val fqName: String,
    val unit: String,
    /** Enclosing declaration (class for members), or null at top level. */
    val parent: String?,
    /** The name identifier. */
    val pos: Pos,
    /** The whole declaration, its KDoc, annotations and modifiers included; null for a constructor property. */
    val extent: Pos? = null,
    val visibility: String,
    val modality: String,
    /**
     * Sorted markers: override, suspend, abstract, operator, ctor-property, main, var, delegated,
     * custom-getter, custom-setter, pure-initializer (a property whose initializer, if any, has no effects), ...
     */
    val flags: List<String> = emptyList(),
    /** Annotations on this declaration, with transitive meta-annotations and string attributes. */
    val annotationUses: List<AnnotationFact> = emptyList(),
    /** Members this one overrides directly: project keys or `ext|...`. */
    val overrides: List<String> = emptyList(),
    /** Supertypes of a class with their type arguments, as project keys or `ext|...` plus `<args>`. */
    val supertypes: List<String> = emptyList(),
    /** A function's value parameters; a class's primary constructor parameters, when it has no other constructor. */
    val params: List<Param> = emptyList(),
    /** A function's extension receiver, as `Int?` in `fun Int?.percentOf()`, named `this`. */
    val receiver: Param? = null,
    val returnType: String? = null,
    /** Ids of the [Suppression]s in effect for this declaration at any enclosing scope. */
    val suppressedBy: List<String> = emptyList(),
    /**
     * For a delegated property: the innermost call of the delegate expression, as a project key or `ext|...`
     * (`ext|com.github.ajalt.clikt.parameters.options.option` for `by option("--x").int()`).
     */
    val delegate: String? = null,
)

/** One annotation application on a declaration or parameter, with its meta-annotations and string arguments. */
@Serializable
data class AnnotationFact(
    val fqName: String,
    /** Transitive meta-annotation FQ names (excluding `kotlin.annotation.*` and `java.lang.annotation.*`). */
    val metaAnnotations: List<String> = emptyList(),
    /** Named string (and string-array) attribute values, sorted by attribute name. */
    val attrStrings: Map<String, List<String>> = emptyMap(),
) {
    val simpleName: String get() = fqName.substringAfterLast('.')

    fun allStringArgs(): List<String> = attrStrings.values.flatten()
}

@Serializable
data class Param(
    val name: String,
    val type: String,
    val nullable: Boolean,
    val hasDefault: Boolean,
    val isVararg: Boolean,
    val pos: Pos,
    /** The declared type, as `String?` in `name: String? = null`. */
    val typePos: Pos? = null,
    /** The default value, as `null` in `name: String? = null`. */
    val defaultPos: Pos? = null,
    /** Annotations on this parameter (for reflective payload detection, etc.). */
    val annotationUses: List<AnnotationFact> = emptyList(),
)

@Serializable
enum class RefKind { CALL, READ, WRITE, TYPE, CALLABLE_REF, SUPERTYPE, IMPORT, ANNOTATION, DELEGATE, OPERATOR }

@Serializable
data class Ref(
    /** Enclosing non-local declaration, or null for file-level positions (imports). */
    val from: String?,
    val to: String,
    val kind: RefKind,
    val pos: Pos,
    /**
     * `test`: from a test unit. `generated`: from generated code or to a plugin-generated member.
     * Calls: `polling` (in the body of a `while`/`do-while` loop, of a `for` loop that `break`s,
     * or of a `repeat` that `return`s), plus declarative model flags (`blocking`, `sleep`, `wall-clock`).
     * `argument-name`: the name of a named argument, as `port` in `Config(port = 1)`; it passes a value in.
     * `value-used`: a `++`/`--` whose result is used, as in `"thread${count++}"`; it reads as well as writes.
     */
    val flags: List<String> = emptyList(),
    /**
     * For calls to project functions or constructors that have at least one nullable parameter or extension
     * receiver: the arguments that were passed (absent ones used defaults). Empty otherwise.
     */
    val args: List<Arg> = emptyList(),
    /** For [RefKind.CALL] references: lambdas, local functions and object literals up to [from], innermost first. */
    val frames: List<Frame> = emptyList(),
    /**
     * For project-target references and external test calls: the function whose argument contains the reference
     * (the value flows into that call), or whose type argument it is (`mockk<Service>()`).
     */
    val argOf: String? = null,
    /**
     * For external calls in test units: every call the result flows into within its statement, innermost first,
     * through arguments, operators, nested calls and receivers, and the calls a fluent chain is built from:
     * `[plus, isAfter, assertThat]` for `Instant.now` in `assertThat(x).isAfter(Instant.now().plus(ttl))`.
     */
    val flowsInto: List<String> = emptyList(),
    /**
     * For a write: the statement that makes it (`x = 1`, `this.x += 2`, `x++`), when it stands alone in a block
     * and nothing in it has an effect besides the write, so deleting it deletes nothing else.
     */
    val statement: Pos? = null,
) : Comparable<Ref> {
    override fun compareTo(other: Ref): Int {
        var cmp = pos.compareTo(other.pos)
        if (cmp != 0) {
            return cmp
        }

        cmp = to.compareTo(other.to)
        if (cmp != 0) {
            return cmp
        }

        cmp = kind.compareTo(other.kind)
        if (cmp != 0) {
            return cmp
        }

        cmp = compareNullable(from, other.from)
        if (cmp != 0) {
            return cmp
        }

        cmp = compareList(flags, other.flags, String::compareTo)
        if (cmp != 0) {
            return cmp
        }

        cmp = compareList(args, other.args, ::compareArg)
        if (cmp != 0) {
            return cmp
        }

        cmp = compareList(frames, other.frames, ::compareFrame)
        if (cmp != 0) {
            return cmp
        }

        cmp = compareNullable(argOf, other.argOf)
        if (cmp != 0) {
            return cmp
        }

        cmp = compareList(flowsInto, other.flowsInto, String::compareTo)
        if (cmp != 0) {
            return cmp
        }

        return compareNullable(statement, other.statement)
    }
}

@Serializable
data class Arg(
    /** Index into the callee's [Decl.params], or [RECEIVER_ARG] for its extension receiver. */
    val param: Int,
    /** The argument's type admits null (nullable or a platform type). */
    val nullable: Boolean,
    val nullLiteral: Boolean,
    val pos: Pos,
    /** The argument is the caller's own parameter at this index, passed on as it is (`put(item)` in `putOne(item)`). */
    val forwards: Int? = null,
)

/** [Arg.param] of the extension receiver: `x` in `x.f()`. */
const val RECEIVER_ARG = -1

@Serializable
data class Frame(
    /** `lambda`, `local-fun` or `object`. */
    val kind: String,
    /** For a lambda passed to a call: the callee, as a project key or `ext|...`. */
    val callee: String? = null,
    /** Names in the callee's other arguments (`Dispatchers.IO`), resolved; a parameter or local as `local|<name>`. */
    val calleeArgs: List<String> = emptyList(),
    /**
     * The dispatcher the callee or its arguments select, followed through `val`s: an `ext|` property or the call
     * that made it (`ext|kotlinx.coroutines.asCoroutineDispatcher`), or [INJECTED_DISPATCHER]. Null if none.
     */
    val dispatcher: String? = null,
    val suspend: Boolean = false,
    /** The callee is inline and runs the lambda in place, in the caller's context. */
    val inline: Boolean = false,
    /**
     * Calls applied to the callee's result, and `arg:`-prefixed targets of their arguments; for a dispatcher,
     * where it comes from, as in [dispatcher] (`flowOn(Dispatchers.IO)`).
     */
    val chained: List<String> = emptyList(),
    /** Source span of the lambda, local function or object expression. */
    val pos: Pos? = null,
)

/** One `@Suppress` / `@SuppressWarnings` annotation. */
@Serializable
data class Suppression(
    val id: String,
    val pos: Pos,
    val ids: List<String>,
    /** `file` for `@file:Suppress`, otherwise `declaration` (an annotated expression included). */
    val scope: String,
    /** Comment next to the annotation that says why, if any. */
    val reason: String?,
    /** What the annotation applies to: the file, the declaration or the expression. */
    val covers: Pos,
)

/**
 * A function whose whole body is a constant: `= null`, `return emptyList()`, `Result.success(Unit)`, an
 * enum entry, a constructor call with constant arguments, or nothing at all for a `Unit` function. Only
 * calls that log, print or wait may come before it. Recorded only when the function has a comment, on it,
 * inside it, or on its class.
 */
@Serializable
data class Stub(
    val decl: String,
    /** The constant as written; empty for a `Unit` function that does nothing. */
    val returns: String,
    /** The function's own comments (above it, inside it, after it), cleaned of comment markers, in source order. */
    val comments: List<String>,
    /** The body. */
    val pos: Pos,
    /** The comments above its class and the class's KDoc: they describe the class, not only this function. */
    val classComments: List<String> = emptyList(),
)

private fun <T : Comparable<T>> compareNullable(a: T?, b: T?): Int = when {
    a === b -> 0
    a == null -> -1
    b == null -> 1
    else -> a.compareTo(b)
}

private inline fun <T> compareList(a: List<T>, b: List<T>, compare: (T, T) -> Int): Int {
    val common = minOf(a.size, b.size)
    for (i in 0 until common) {
        val cmp = compare(a[i], b[i])
        if (cmp != 0) {
            return cmp
        }
    }

    return a.size.compareTo(b.size)
}

private fun compareArg(a: Arg, b: Arg): Int {
    var cmp = a.param.compareTo(b.param)
    if (cmp != 0) {
        return cmp
    }

    cmp = a.nullable.compareTo(b.nullable)
    if (cmp != 0) {
        return cmp
    }

    cmp = a.nullLiteral.compareTo(b.nullLiteral)
    if (cmp != 0) {
        return cmp
    }

    cmp = a.pos.compareTo(b.pos)
    if (cmp != 0) {
        return cmp
    }

    return compareNullable(a.forwards, b.forwards)
}

private fun compareFrame(a: Frame, b: Frame): Int {
    var cmp = a.kind.compareTo(b.kind)
    if (cmp != 0) {
        return cmp
    }

    cmp = compareNullable(a.callee, b.callee)
    if (cmp != 0) {
        return cmp
    }

    cmp = compareList(a.calleeArgs, b.calleeArgs, String::compareTo)
    if (cmp != 0) {
        return cmp
    }

    cmp = compareNullable(a.dispatcher, b.dispatcher)
    if (cmp != 0) {
        return cmp
    }

    cmp = a.suspend.compareTo(b.suspend)
    if (cmp != 0) {
        return cmp
    }

    cmp = a.inline.compareTo(b.inline)
    if (cmp != 0) {
        return cmp
    }

    cmp = compareList(a.chained, b.chained, String::compareTo)
    if (cmp != 0) {
        return cmp
    }

    return compareNullable(a.pos, b.pos)
}
