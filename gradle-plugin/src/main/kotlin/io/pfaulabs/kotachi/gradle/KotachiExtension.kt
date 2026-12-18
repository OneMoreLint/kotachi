package io.pfaulabs.kotachi.gradle

import io.pfaulabs.kotachi.api.Configuration
import org.gradle.api.GradleException
import org.gradle.api.Named
import org.gradle.api.NamedDomainObjectContainer
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import java.util.TreeMap

/**
 * The `kotachi { }` block in settings.gradle(.kts). It holds what `kotachi.toml` holds for the CLI, and
 * `kotachiCheck` options override it the same way the CLI's flags override the file. The analyzer checks
 * the names in it.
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

    /** Built-in library model packs to disable, e.g. `spring`, `jackson`. */
    abstract val disableModels: ListProperty<String>

    /** Paths or globs (relative to the build root) of custom TOML library model files. */
    abstract val modelsFiles: ListProperty<String>

    /** Meta-annotation expansion mode: `all` (default), `project`, or `off`. */
    abstract val metaAnnotations: Property<String>

    /** Rules turned on or off on top of the profile: `rules { register("package-cycle") { enabled = true } }`. */
    abstract val rules: NamedDomainObjectContainer<KotachiRule>

    /** The settings for the analyzer, or null when the block sets nothing. */
    internal fun toConfiguration(): Configuration? {
        val enabled = TreeMap<String, Boolean>()
        for (rule in rules) {
            val value = rule.enabled.orNull ?: throw GradleException(
                "kotachi rule '${rule.name}' in settings must set `enabled = true` or `enabled = false`",
            )
            enabled[rule.name] = value
        }

        fun ListProperty<String>.given(): List<String>? = get().takeIf { it.isNotEmpty() }

        val configuration = Configuration(
            profile.orNull,
            only.given(),
            ignore.given(),
            exclude.given(),
            excludePaths.given(),
            enabled,
            disableModels.given(),
            modelsFiles.given(),
            metaAnnotations.orNull,
        )
        val empty = Configuration(null, null, null, null, null, emptyMap(), null, null, null)
        return configuration.takeIf { it != empty }
    }
}

/** One rule's entry in `kotachi { rules { } }`. */
interface KotachiRule : Named {
    /** Run the rule even when the profile leaves it out (`true`), or skip it (`false`). */
    val enabled: Property<Boolean>
}
