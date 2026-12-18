package io.pfaulabs.kotachi.rules

import io.pfaulabs.kotachi.semantic.Decl
import io.pfaulabs.kotachi.semantic.DeclKind
import io.pfaulabs.kotachi.semantic.EXT_PREFIX
import io.pfaulabs.kotachi.semantic.Ref
import java.util.TreeSet

/**
 * A setting users can give that changes nothing: a field of a configuration class, or an
 * option of a command-line command, that production code loads and never reads.
 */
internal object InertConfigField : Rule {
    override val meta = RuleMeta(
        name = "inert-config-field",
        category = "Dead & hollow layers",
        profile = Profile.EXPERIMENTAL,
        severity = Severity.ERROR,
        summary = "Fields of configuration classes and command-line options " +
            "that production loads but never reads.",
        fix = "delete the setting, or read it where it should take effect",
    )

    private val CONFIG_NAME = Regex("""(Config|Configuration|Settings|Options|Properties|Preferences|Prefs)$""")

    /** Fields serializers and mappers skip on purpose. */
    private val SKIPPED_FIELD = Regex("""\.(Transient|JsonIgnore|Ignore)$""")

    private val COMPUTED_FLAGS = setOf("custom-getter", "const", "open", "expect", "actual")

    private sealed interface ConfigKind {
        val description: String

        data object Annotated : ConfigKind {
            override val description = "a framework-annotated configuration class"
        }

        data class Command(val delegatePrefix: String) : ConfigKind {
            override val description = "a CLI command"
        }

        data object Named : ConfigKind {
            override val description = "a configuration class (by its name)"
        }

        data object Interface : ConfigKind {
            override val description = "a framework-bound configuration interface"
        }
    }

    override fun check(program: Program): List<Finding> {
        val live = program.productionLive
        val configInterfaces = annotatedConfigInterfaces(program)
        val findings = ArrayList<Finding>()
        for (owner in program.decls.values) {
            if (owner.key !in live) {
                continue
            }

            val kind = if (owner.key in configInterfaces) {
                ConfigKind.Interface
            } else {
                configKind(program, owner) ?: continue
            }
            for (field in program.childDecls(owner.key)) {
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

    /** Interfaces bound from configuration (`[config] annotations`), and nested config interfaces transitively. */
    private fun annotatedConfigInterfaces(program: Program): Set<String> {
        val cfgAnnotations = program.models.config().annotations()
        if (cfgAnnotations.isEmpty()) {
            return emptySet()
        }

        val found = program.decls.values
            .filter { decl ->
                decl.kind == DeclKind.INTERFACE &&
                    !program.isGenerated(decl) &&
                    program.hasAnyAnnotation(decl, cfgAnnotations)
            }
            .mapTo(TreeSet()) { it.key }
        val pending = ArrayDeque(found)
        while (pending.isNotEmpty()) {
            for (child in program.childDecls(pending.removeFirst())) {
                if (!isInterfaceSetting(child)) {
                    continue
                }

                TYPE_NAME.findAll(child.returnType.orEmpty())
                    .flatMap { program.declsByFqName[it.value].orEmpty() }
                    .filter { it.kind == DeclKind.INTERFACE && !program.isGenerated(it) && found.add(it.key) }
                    .forEach { pending += it.key }
            }
        }

        return found
    }

    private fun isInterfaceSetting(member: Decl): Boolean = !member.isOverride &&
        (
            member.kind == DeclKind.PROPERTY ||
                (member.kind == DeclKind.FUN && member.params.isEmpty() && member.receiver == null)
            )

    private fun configKind(program: Program, owner: Decl): ConfigKind? {
        if (owner.kind != DeclKind.CLASS || !program.isProduction(owner)) {
            return null
        }

        if (program.isOutsideApi(owner) || owner.key in program.nativeVisible) {
            return null
        }

        val cfg = program.models.config()
        if (program.hasAnyAnnotation(owner, cfg.annotations())) {
            return ConfigKind.Annotated
        }

        commandPackagePrefix(program, owner)?.let { return ConfigKind.Command(it) }

        val isEntity = program.hasAnyAnnotation(owner, program.models.boilerplate().entityAnnotations())
        return if (!isEntity && CONFIG_NAME.containsMatchIn(owner.name) && !owner.isAbstract) {
            ConfigKind.Named
        } else {
            null
        }
    }

    /**
     * Finds the library root package prefix of a CLI command supertype listed in `[roots] entry_supertypes`
     * (such as `CliktCommand`, `SuspendingCliktCommand`, `CoreCliktCommand`).
     */
    private fun commandPackagePrefix(program: Program, owner: Decl): String? {
        val entrySupers = program.models.roots().entrySupertypes()
        if (entrySupers.isEmpty()) {
            return null
        }

        for (supFq in program.supertypeFqNames(owner)) {
            if (entrySupers.matches(supFq) && supFq.substringAfterLast('.').endsWith("Command")) {
                val pkg = supFq.substringBeforeLast('.', "")
                val parentPkg = pkg.substringBeforeLast('.', pkg)
                if (parentPkg.isNotEmpty()) {
                    return "$EXT_PREFIX$parentPkg."
                }
            }
        }

        return null
    }

    private fun isSetting(program: Program, field: Decl, kind: ConfigKind): Boolean {
        val skipped = field.annotationUses.any { SKIPPED_FIELD.containsMatchIn(it.fqName) }
        if (skipped || program.isJavaPropertyReferenced(field)) {
            return false
        }

        if (kind is ConfigKind.Interface) {
            return isInterfaceSetting(field)
        }

        val computed = field.isOverride || field.isAbstract || field.flags.any { it in COMPUTED_FLAGS }
        if (field.kind != DeclKind.PROPERTY || computed) {
            return false
        }

        return when (kind) {
            is ConfigKind.Command -> field.delegate?.startsWith(kind.delegatePrefix) == true

            // Stored settings only: a delegated or derived property is computed from the others.
            else -> "delegated" !in field.flags && (field.isCtorProperty || "initializer" in field.flags)
        }
    }

    private fun finding(program: Program, owner: Decl, field: Decl, kind: ConfigKind, testReads: List<Ref>): Finding {
        val ownerName = program.displayName(owner)
        val subject = if (kind is ConfigKind.Command) "option" else "setting"
        val loaded = if (kind is ConfigKind.Command) "parsed" else "loaded"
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
