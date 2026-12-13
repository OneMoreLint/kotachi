package io.github.onemorelint.kotachi.rules

import io.github.onemorelint.kotachi.semantic.Decl
import io.github.onemorelint.kotachi.semantic.DeclKind
import io.github.onemorelint.kotachi.semantic.Ref
import java.util.TreeSet

/**
 * A setting users can give that changes nothing: a field of a configuration class, or an
 * option of a command-line command, that production code loads and never reads.
 */
object InertConfigField : Rule {
    override val meta = RuleMeta(
        name = "inert-config-field",
        category = "Dead & hollow layers",
        profile = Profile.EXPERIMENTAL,
        severity = Severity.ERROR,
        summary = "Fields of configuration classes and command-line options " +
            "that production loads but never reads.",
        fix = "delete the setting, or read it where it should take effect",
    )

    private const val SPRING_PROPERTIES = "org.springframework.boot.context.properties.ConfigurationProperties"

    /** Kora binds an interface with one of these from configuration; its settings are its zero-argument members. */
    private val KORA_CONFIG = setOf(
        "ru.tinkoff.kora.config.common.annotation.ConfigSource",
        "ru.tinkoff.kora.config.common.annotation.ConfigValueExtractor",
        "io.koraframework.config.common.annotation.ConfigSource",
        "io.koraframework.config.common.annotation.ConfigMapper",
    )
    private val TYPE_NAME = Regex("""[\p{L}_][\p{L}\p{N}_]*(\.[\p{L}_][\p{L}\p{N}_]*)*""")
    private const val CLIKT = "ext|com.github.ajalt.clikt."
    private val CONFIG_NAME = Regex("""(Config|Configuration|Settings|Options|Properties|Preferences|Prefs)$""")

    /** Fields serializers and mappers skip on purpose. */
    private val SKIPPED_FIELD = Regex("""\.(Transient|JsonIgnore|Ignore)$""")

    private val COMPUTED_FLAGS = setOf("override", "custom-getter", "const", "abstract", "open", "expect", "actual")

    override fun check(program: Program): List<Finding> {
        val live = UnwiredCode.productionLive(program)
        val kora = koraConfigs(program)
        val findings = ArrayList<Finding>()
        for (owner in program.decls.values) {
            if (owner.key !in live) {
                continue
            }

            val kind = if (owner.key in kora) Kind.KORA else configKind(program, owner) ?: continue
            for (childKey in program.children[owner.key].orEmpty()) {
                val field = program.decls.getValue(childKey)
                if (!isSetting(program, field, kind)) {
                    continue
                }

                // Generated code (serializers, `copy`, `toString`, a config implementation) touches every field.
                val overriders = program.overriders[field.key].orEmpty().mapNotNull { program.decls[it] }
                val reads =
                    (listOf(field) + overriders).flatMap { program.reads(it) }.filter { "generated" !in it.flags }
                if (reads.any { !program.isTestRef(it) }) {
                    continue
                }

                findings += finding(program, owner, field, kind, reads)
            }
        }

        return findings
    }

    private enum class Kind(val description: String) {
        SPRING("a Spring `@ConfigurationProperties` class"),
        COMMAND("a Clikt command"),
        NAMED("a configuration class (by its name)"),
        KORA("a Kora configuration interface"),
    }

    /** Interfaces Kora binds from configuration, and the interfaces their settings return, transitively. */
    private fun koraConfigs(program: Program): Set<String> {
        val interfaces = program.decls.values.filter { it.kind == DeclKind.INTERFACE && !program.isGenerated(it) }
        val byName = interfaces.associateBy { it.fqName }
        val found = interfaces.filter { decl -> decl.annotations.any { it in KORA_CONFIG } }.mapTo(TreeSet()) { it.key }
        val pending = ArrayDeque(found)
        while (pending.isNotEmpty()) {
            for (child in program.children[pending.removeFirst()].orEmpty().mapNotNull { program.decls[it] }) {
                if (!isKoraSetting(child)) {
                    continue
                }

                TYPE_NAME.findAll(child.returnType.orEmpty()).mapNotNull { byName[it.value] }
                    .filter { found.add(it.key) }
                    .forEach { pending += it.key }
            }
        }

        return found
    }

    private fun isKoraSetting(member: Decl): Boolean = "override" !in member.flags &&
        (
            member.kind == DeclKind.PROPERTY ||
                (member.kind == DeclKind.FUN && member.params.isEmpty() && member.receiver == null)
            )

    private fun configKind(program: Program, owner: Decl): Kind? {
        if (owner.kind != DeclKind.CLASS || program.isTest(owner) || program.isGenerated(owner)) {
            return null
        }

        if (program.isOutsideApi(owner) || owner.key in program.nativeVisible) {
            return null
        }

        return when {
            SPRING_PROPERTIES in owner.annotations -> Kind.SPRING
            owner.supertypes.any { it.startsWith(CLIKT) } -> Kind.COMMAND
            CONFIG_NAME.containsMatchIn(owner.name) && "abstract" !in owner.flags -> Kind.NAMED
            else -> null
        }
    }

    private fun isSetting(program: Program, field: Decl, kind: Kind): Boolean {
        if (field.annotations.any { SKIPPED_FIELD.containsMatchIn(it) } || program.isJavaPropertyReferenced(field)) {
            return false
        }

        // Every zero-argument member of a Kora interface is bound, a default value or not.
        if (kind == Kind.KORA) {
            return isKoraSetting(field)
        }

        if (field.kind != DeclKind.PROPERTY || field.flags.any { it in COMPUTED_FLAGS }) {
            return false
        }

        return when (kind) {
            Kind.COMMAND -> field.delegate?.startsWith("${CLIKT}parameters.") == true

            // Stored settings only: a delegated or derived property is computed from the others.
            else -> "delegated" !in field.flags && ("ctor-property" in field.flags || "initializer" in field.flags)
        }
    }

    private fun finding(program: Program, owner: Decl, field: Decl, kind: Kind, testReads: List<Ref>): Finding {
        val ownerName = program.displayName(owner)
        val subject = if (kind == Kind.COMMAND) "option" else "setting"
        val loaded = if (kind == Kind.COMMAND) "parsed" else "loaded"
        val reads = if (testReads.isEmpty()) {
            "nothing reads `${field.name}`, in production or tests"
        } else {
            "only tests read `${field.name}`: ${listed(testReads.map { it.pos.toString() })}"
        }

        return Finding(
            rule = meta,
            key = field.key,
            message = "$subject `$ownerName.${field.name}` is $loaded but never read",
            pos = field.pos,
            evidence = listOf(
                "`$ownerName` is ${kind.description}, and production code reaches it",
                reads,
            ),
            fix = "delete `${field.name}` (and its key in config files and docs), " +
                "or read it where the $subject should take effect",
            legitIf = "something kotachi cannot see reads it (reflection, a template, Java, another build); " +
                "then say so with `// kotachi-ignore[inert-config-field]: <who reads it>`",
        )
    }
}
