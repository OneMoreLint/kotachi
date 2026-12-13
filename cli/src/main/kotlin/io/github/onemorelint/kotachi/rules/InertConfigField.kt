package io.github.onemorelint.kotachi.rules

import io.github.onemorelint.kotachi.semantic.Decl
import io.github.onemorelint.kotachi.semantic.DeclKind
import io.github.onemorelint.kotachi.semantic.Ref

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
    private const val CLIKT = "ext|com.github.ajalt.clikt."
    private val CONFIG_NAME = Regex("""(Config|Configuration|Settings|Options|Properties|Preferences|Prefs)$""")

    /** Fields serializers and mappers skip on purpose. */
    private val SKIPPED_FIELD = Regex("""\.(Transient|JsonIgnore|Ignore)$""")

    private val COMPUTED_FLAGS = setOf("override", "custom-getter", "const", "abstract", "open", "expect", "actual")

    override fun check(program: Program): List<Finding> {
        val live = UnwiredCode.productionLive(program)
        val findings = ArrayList<Finding>()
        for (owner in program.decls.values) {
            if (owner.key !in live) {
                continue
            }

            val kind = configKind(program, owner) ?: continue
            for (childKey in program.children[owner.key].orEmpty()) {
                val field = program.decls.getValue(childKey)
                if (!isSetting(program, field, kind)) {
                    continue
                }

                // Generated code (serializers, `copy`, `toString`) touches every field.
                val reads = program.reads(field).filter { "generated" !in it.flags }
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
    }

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
        if (field.kind != DeclKind.PROPERTY || field.flags.any { it in COMPUTED_FLAGS }) {
            return false
        }

        if (field.annotations.any { SKIPPED_FIELD.containsMatchIn(it) }) {
            return false
        }

        if (program.isJavaPropertyReferenced(field)) {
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
