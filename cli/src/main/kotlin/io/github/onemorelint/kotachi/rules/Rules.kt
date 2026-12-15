package io.github.onemorelint.kotachi.rules

import io.github.onemorelint.kotachi.semantic.Pos
import io.github.onemorelint.kotachi.semantic.RECEIVER_ARG
import java.security.MessageDigest

enum class Profile(val id: String, val description: String) {
    SLOP("slop", "the most precise AI-slop rules"),
    ARCHITECTURE("architecture", "package and file structure; disputable on idiomatic code"),
    EXPERIMENTAL("experimental", "rules still being tuned below the slop profile's precision bar"),
}

enum class Severity(val id: String, val sarifLevel: String) {
    ERROR("error", "error"),
    WARNING("warning", "warning"),
}

/**
 * Everything kotachi says about a rule outside its implementation. One entry here plus the
 * implementation is all a new rule needs: the CLI, `--help`, JSON, SARIF and the docs link
 * read from this table.
 */
data class RuleMeta(
    val name: String,
    val category: String,
    val profile: Profile,
    val severity: Severity,
    val summary: String,
    /** Generic fix guidance; each finding also carries a specific `= fix:`. */
    val fix: String,
) {
    val docsPath: String get() = "docs/rules/$name.md"
    val docsUrl: String get() = "$DOCS_BASE/$docsPath"

    /** The comment that silences a finding of this rule, with the reason left to fill in. */
    val suppression: String get() = "// kotachi-ignore[$name]: <reason>"
}

const val DOCS_BASE = "https://github.com/OneMoreLint/kotachi/blob/main"

data class Finding(
    val rule: RuleMeta,
    /** Stable identity of what is reported (a declaration key); the baseline fingerprint hashes it. */
    val key: String,
    val message: String,
    val pos: Pos,
    val evidence: List<String>,
    val fix: String,
    val legitIf: String,
    /** The change `kotachi fix` makes for it, or null when only a person can fix it. */
    val autofix: Autofix? = null,
) {
    val fingerprint: String get() = fingerprint(rule.name, key)
}

/** A change `kotachi fix` can make by itself, described by the facts it acts on. */
sealed interface Autofix {
    /** Delete these declarations, the comments above them and the imports of them. */
    data class Delete(val keys: List<String>) : Autofix

    /** Make parameter [slot] of [key] non-null; [RECEIVER_ARG] is its receiver. */
    data class NonNull(val key: String, val slot: Int) : Autofix

    /** Delete the property [key] and every assignment to it. */
    data class DeleteWriteOnly(val key: String) : Autofix
}

/** 128 bits: collisions are out of reach for any realistic number of findings. */
private const val FINGERPRINT_BYTES = 16

fun fingerprint(rule: String, key: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest("$rule\u0000$key".toByteArray(Charsets.UTF_8))
    return digest.take(FINGERPRINT_BYTES).joinToString("") { "%02x".format(it) }
}

/** Total order for diagnostics: rule, key, file, line, column, message. */
val FINDING_ORDER: Comparator<Finding> =
    compareBy<Finding>({ it.rule.name }, { it.key }, { it.pos.file }, { it.pos.line }, { it.pos.col }, { it.message })

interface Rule {
    val meta: RuleMeta

    fun check(program: Program): List<Finding>
}

/** The rule table. Order here is the order `--help` lists them in. */
val RULES: List<Rule> = listOf(
    UnwiredCode,
    OverwideContract,
    BlockingInAsync,
    SingleImplAbstraction,
    InertConfigField,
    FakeImplementation,
    WriteOnlyState,
    TimeInTest,
    PackageCycle,
    LongFile,
    WideDirectory,
)

/** `a, b, c, d and 3 more`: the first [max] items in the given order. */
fun listed(items: List<String>, max: Int = 4): String {
    val more = if (items.size > max) " and ${items.size - max} more" else ""
    return items.take(max).joinToString(", ") + more
}

fun ruleNamed(name: String): Rule? = RULES.firstOrNull { it.meta.name == name }

/** A rule whose name was already validated against [RULES]. */
fun ruleCalled(name: String): Rule = checkNotNull(ruleNamed(name)) { "rule `$name` was not validated" }

/** `mockk` for `ext|io.mockk.mockk` and for `:test|fun|demo.mockk<T:kotlin.Any>()`: a key's simple name. */
fun simpleName(key: String): String =
    key.substringAfterLast('|').substringBefore('(').substringBefore('<').substringAfterLast('.')
