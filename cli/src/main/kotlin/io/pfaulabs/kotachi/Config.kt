package io.pfaulabs.kotachi

import io.pfaulabs.deslop.jvm.model.LibraryModels
import io.pfaulabs.deslop.jvm.model.MetaAnnotationMode
import io.pfaulabs.deslop.jvm.model.ModelException
import io.pfaulabs.deslop.jvm.toml.TomlParseException
import io.pfaulabs.deslop.jvm.toml.TomlReader
import io.pfaulabs.kotachi.rules.Profile
import io.pfaulabs.kotachi.rules.RULES
import io.pfaulabs.kotachi.rules.ruleNamed
import java.io.IOException
import java.nio.file.FileSystems
import java.nio.file.Path
import java.nio.file.PathMatcher
import java.util.TreeMap
import java.util.TreeSet
import java.util.regex.PatternSyntaxException
import kotlin.io.path.isRegularFile
import kotlin.io.path.readText

internal const val CONFIG_FILE = "kotachi.toml"
internal const val SETTINGS_BLOCK = "the kotachi { } block in settings"

/**
 * `kotachi.toml` at the build root. A strict subset of TOML: top-level keys, `[rules.<name>]`
 * tables, `[models]` file specs, and inline `[models.<section>]` overrides. Anything else,
 * including an unknown key, rule, pack, or model section, is an error rather than a silent default.
 */
internal data class Config(
    val profile: String? = null,
    val only: List<String>? = null,
    val ignore: List<String>? = null,
    val exclude: List<String>? = null,
    val excludePaths: List<String> = emptyList(),
    /** Per-rule `enabled = true|false`. */
    val enabled: Map<String, Boolean> = emptyMap(),
    /** Built-in library model pack names to disable. */
    val disableModels: List<String> = emptyList(),
    /** Paths or globs (relative to the build root) of custom `.toml` library model files. */
    val modelFiles: List<String> = emptyList(),
    /** Meta-annotation expansion mode: `all`, `project`, or `off`. */
    val metaAnnotations: String? = null,
    /** Inline `[models.<section>]` string-list overrides. */
    val inlineModels: Map<String, Map<String, List<String>>> = emptyMap(),
    /** Inline `[models.<section>]` boolean flag overrides (`section.key -> value`). */
    val inlineModelFlags: Map<String, Boolean> = emptyMap(),
    /** Where these settings came from, for error messages (`kotachi.toml` or Gradle settings). */
    val source: String = CONFIG_FILE,
) {
    companion object {
        fun load(root: Path): Config {
            val file = root.resolve(CONFIG_FILE)
            if (!file.isRegularFile()) {
                return Config()
            }

            val text = try {
                file.readText()
            } catch (e: IOException) {
                throw ToolError("cannot read $CONFIG_FILE: ${e.message}", e)
            }
            return parse(text, CONFIG_FILE)
        }

        fun parse(text: String, name: String): Config = try {
            parseConfigEntries(text, name)
        } catch (e: TomlParseException) {
            throw ToolError(e.message ?: "$name: invalid TOML", e)
        } catch (e: ModelException) {
            throw ToolError(e.message ?: "$name: invalid library model", e)
        }

        /** The Gradle plugin's [settings], else `kotachi.toml` at [root]; a build may not have both. */
        fun resolve(root: Path, settings: Config?): Config {
            if (settings == null) {
                return load(root)
            }

            if (root.resolve(CONFIG_FILE).isRegularFile()) {
                throw ToolError(
                    "kotachi is configured twice: by $SETTINGS_BLOCK and by $CONFIG_FILE; keep one",
                )
            }

            checkConfigNames(settings, SETTINGS_BLOCK)
            return settings
        }

        /** Loads built-in and user-configured [LibraryModels] for [root]. */
        fun resolveModels(root: Path, config: Config, source: String = config.source): LibraryModels = try {
            val mode = MetaAnnotationMode.parse(config.metaAnnotations, source)
            LibraryModels.load(
                root,
                TreeSet(config.disableModels),
                config.modelFiles,
                config.inlineModels,
                config.inlineModelFlags,
                mode,
            )
        } catch (e: ModelException) {
            throw ToolError(e.message ?: "$source: invalid library model configuration", e)
        } catch (e: TomlParseException) {
            throw ToolError(e.message ?: "$source: invalid TOML in library model file", e)
        }

        fun compileGlob(glob: String, source: String = CONFIG_FILE): PathMatcher = try {
            FileSystems.getDefault().getPathMatcher("glob:$glob")
        } catch (e: PatternSyntaxException) {
            throw ToolError("$source: invalid glob `$glob` in `exclude_paths`: ${e.description}", e)
        } catch (e: IllegalArgumentException) {
            throw ToolError("$source: invalid glob `$glob` in `exclude_paths`: ${e.message}", e)
        }
    }
}

internal fun validateProfile(profile: String, source: String? = null) {
    if (profile != "all" && Profile.entries.none { it.id == profile }) {
        val prefix = if (source == null) "" else "$source: "
        val valid = Profile.entries.joinToString(", ") { it.id }
        throw ToolError("${prefix}unknown profile `$profile`; profiles are $valid and all")
    }
}

internal fun validateRule(name: String, source: String? = null) {
    if (ruleNamed(name) == null) {
        val prefix = if (source == null) "" else "$source: "
        val valid = RULES.joinToString(", ") { it.meta.name }
        throw ToolError("${prefix}unknown rule `$name`; rules are $valid")
    }
}

private class InlineModelAccumulator {
    val lists = TreeMap<String, MutableMap<String, List<String>>>()
    val flags = TreeMap<String, Boolean>()
}

private fun parseConfigEntries(text: String, name: String): Config {
    var config = Config(source = name)
    val seenTopLevel = TreeSet<String>()
    val enabled = TreeMap<String, Boolean>()
    val modelFiles = ArrayList<String>()
    val inline = InlineModelAccumulator()

    for (entry in TomlReader.readEntries(text, name)) {
        val table = entry.table()
        when {
            table.isEmpty() -> {
                if (!seenTopLevel.add(entry.key())) {
                    throw ToolError("$name:${entry.line()}: duplicate config key `${entry.key()}`")
                }

                config = parseTopLevelEntry(config, entry, name)
            }

            table.startsWith("rules.") -> parseRuleEntry(entry, name, enabled)

            table == "models" -> {
                if (entry.key() != "files") {
                    throw ToolError("$name:${entry.line()}: unknown key `${entry.key()}` in [models]")
                }

                modelFiles += TomlReader.parseStringList(entry.rawValue(), name, entry.line())
            }

            table.startsWith("models.") -> parseInlineModelEntry(entry, name, inline)

            else -> throw ToolError("$name:${entry.line()}: unknown table `[$table]`")
        }
    }

    val parsed = config.copy(
        enabled = enabled,
        modelFiles = modelFiles,
        inlineModels = inline.lists,
        inlineModelFlags = inline.flags,
    )
    checkConfigNames(parsed, name)
    return parsed
}

private fun parseTopLevelEntry(config: Config, entry: TomlReader.Entry, name: String): Config {
    val raw = entry.rawValue()
    val line = entry.line()
    return when (val key = entry.key()) {
        "profile" -> config.copy(profile = TomlReader.parseString(raw, name, line))
        "only" -> config.copy(only = TomlReader.parseStringList(raw, name, line))
        "ignore" -> config.copy(ignore = TomlReader.parseStringList(raw, name, line))
        "exclude" -> config.copy(exclude = TomlReader.parseStringList(raw, name, line))
        "exclude_paths" -> config.copy(excludePaths = TomlReader.parseStringList(raw, name, line))
        "disable_models" -> config.copy(disableModels = TomlReader.parseStringList(raw, name, line))
        "meta_annotations" -> config.copy(metaAnnotations = TomlReader.parseString(raw, name, line))
        else -> throw ToolError("$name:$line: unknown config key `$key`")
    }
}

private fun parseRuleEntry(entry: TomlReader.Entry, name: String, enabled: MutableMap<String, Boolean>) {
    val table = entry.table()
    val line = entry.line()
    val rule = unquoteRuleName(table.removePrefix("rules.").trim(), table, name, line)
    validateRule(rule, "$name:$line")

    if (entry.key() != "enabled") {
        throw ToolError("$name:$line: unknown key `${entry.key()}` in [rules.$rule]; allowed: enabled")
    }

    enabled[rule] = TomlReader.parseBool(entry.rawValue(), name, line)
}

private fun parseInlineModelEntry(entry: TomlReader.Entry, name: String, out: InlineModelAccumulator) {
    val table = entry.table()
    val key = entry.key()
    val line = entry.line()
    val section = table.removePrefix("models.").trim()
    if (!LibraryModels.isKnownModelSection(section)) {
        throw ToolError("$name:$line: unknown model section `[$table]`")
    }

    when {
        LibraryModels.isKnownBoolKey(section, key) -> {
            out.flags["$section.$key"] = TomlReader.parseBool(entry.rawValue(), name, line)
        }

        LibraryModels.isKnownListKey(section, key) -> {
            val values = TomlReader.parseStringList(entry.rawValue(), name, line)
            val secMap = out.lists.getOrPut(section) { TreeMap() }
            secMap[key] = secMap[key].orEmpty() + values
        }

        else -> throw ToolError("$name:$line: unknown key `$key` in `[$table]`")
    }
}

private fun unquoteRuleName(raw: String, table: String, name: String, line: Int): String {
    val doubleQuoted = raw.length >= 2 && raw.startsWith("\"") && raw.endsWith("\"")
    val singleQuoted = raw.length >= 2 && raw.startsWith("'") && raw.endsWith("'")
    val unquoted = if (doubleQuoted || singleQuoted) raw.substring(1, raw.length - 1) else raw
    if (unquoted.isEmpty() || '.' in unquoted) {
        throw ToolError("$name:$line: invalid rule table `[$table]`")
    }

    return unquoted
}

private fun checkConfigNames(config: Config, name: String) {
    config.profile?.let { validateProfile(it, name) }

    for (rule in config.only.orEmpty() + config.ignore.orEmpty() + config.enabled.keys) {
        validateRule(rule, name)
    }

    for (glob in config.excludePaths) {
        Config.compileGlob(glob, name)
    }

    try {
        MetaAnnotationMode.parse(config.metaAnnotations, name)
        LibraryModels.resolveDisabledPacks(config.disableModels, name)
    } catch (e: ModelException) {
        throw ToolError(e.message ?: "$name: invalid library model configuration", e)
    }
}
