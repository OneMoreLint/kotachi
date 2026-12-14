package io.github.onemorelint.kotachi.gradle

import org.gradle.api.GradleException
import org.gradle.api.Named
import org.gradle.api.NamedDomainObjectContainer
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property

/**
 * The `kotachi { }` block in settings.gradle(.kts). It holds what `kotachi.toml` holds for the CLI, and
 * `kotachiCheck` options override it the same way the CLI's flags override the file.
 */
abstract class KotachiExtension {
    /** `slop`, `architecture`, `experimental` or `all` (the default). */
    abstract val profile: Property<String>

    /** Run exactly these rules, whatever the profile. */
    abstract val only: ListProperty<String>

    /** Skip these rules. */
    abstract val ignore: ListProperty<String>

    /** Gradle projects to leave out, e.g. `:samples`. */
    abstract val exclude: ListProperty<String>

    /** Globs, relative to the build root, of files whose findings are dropped. */
    abstract val excludePaths: ListProperty<String>

    /** Rules turned on or off on top of the profile: `rules { register("package-cycle") { enabled = true } }`. */
    abstract val rules: NamedDomainObjectContainer<KotachiRule>

    /** The settings as `kotachi.toml` text for the analyzer, or null when the block sets nothing. */
    internal fun toToml(): String? {
        val lines = ArrayList<String>()
        profile.orNull?.let { lines += "profile = ${quote(it)}" }
        val lists = listOf("only" to only, "ignore" to ignore, "exclude" to exclude, "exclude_paths" to excludePaths)
        for ((key, values) in lists) {
            val list = values.get().takeIf { it.isNotEmpty() } ?: continue
            lines += "$key = [${list.joinToString(", ") { quote(it) }}]"
        }

        for (rule in rules.sortedBy { it.name }) {
            if (!RULE_NAME.matches(rule.name)) {
                throw GradleException("kotachi { rules }: `${rule.name}` is not a rule name")
            }

            rule.enabled.orNull?.let { lines += "[rules.${rule.name}]\nenabled = $it" }
        }

        return lines.takeIf { it.isNotEmpty() }?.joinToString("\n", prefix = HEADER, postfix = "\n")
    }

    private fun quote(value: String): String {
        if ('"' in value || '\\' in value || '\n' in value) {
            throw GradleException("kotachi { }: `$value` may not contain a quote, a backslash or a line break")
        }

        return "\"$value\""
    }

    private companion object {
        val RULE_NAME = Regex("[A-Za-z0-9-]+")
        const val HEADER = "# Written by the kotachi Gradle plugin from the kotachi { } block in settings.\n"
    }
}

/** One rule's entry in `kotachi { rules { } }`. */
interface KotachiRule : Named {
    /** Run the rule even when the profile leaves it out (`true`), or skip it (`false`). */
    val enabled: Property<Boolean>
}
