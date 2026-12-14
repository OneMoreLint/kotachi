package io.github.onemorelint.kotachi

import io.github.onemorelint.kotachi.rules.Profile
import io.github.onemorelint.kotachi.rules.ruleNamed
import java.nio.file.FileSystems
import java.nio.file.Path
import java.nio.file.PathMatcher
import java.util.TreeMap
import java.util.regex.PatternSyntaxException
import kotlin.io.path.isRegularFile
import kotlin.io.path.readLines

const val CONFIG_FILE = "kotachi.toml"
private const val SETTINGS_BLOCK = "the kotachi { } block in settings"

/**
 * `kotachi.toml` at the build root. A strict subset of TOML: top-level keys, string and
 * boolean values, arrays of strings, and `[rules.<name>]` tables. Anything else, including
 * an unknown key or rule, is an error rather than a silent default.
 */
data class Config(
    val profile: String? = null,
    val only: List<String>? = null,
    val ignore: List<String>? = null,
    val exclude: List<String>? = null,
    val excludePaths: List<String> = emptyList(),
    /** Per-rule `enabled = true|false`. */
    val enabled: Map<String, Boolean> = emptyMap(),
) {
    companion object {
        private val TOP_LEVEL_KEYS = setOf("profile", "only", "ignore", "exclude", "exclude_paths")
        private val RULE_KEYS = setOf("enabled")

        fun load(root: Path): Config {
            val file = root.resolve(CONFIG_FILE)
            if (!file.isRegularFile()) {
                return Config()
            }

            return parse(file.readLines(), CONFIG_FILE)
        }

        fun parse(lines: List<String>, name: String): Config {
            var config = Config()
            val enabled = TreeMap<String, Boolean>()
            var table: String? = null
            var index = 0
            fun fail(message: String): Nothing = throw ToolError("$name:${index + 1}: $message")

            while (index < lines.size) {
                var line = stripComment(lines[index]).trim()
                if (line.isEmpty()) {
                    index++
                    continue
                }

                if (line.startsWith("[")) {
                    val header = Regex("""^\[rules\.([A-Za-z0-9-]+)]$""").find(line)
                        ?: fail("unsupported table `$line`; only [rules.<rule>] tables are allowed")
                    val rule = header.groupValues[1]
                    if (ruleNamed(rule) == null) {
                        fail("unknown rule `$rule`")
                    }

                    table = rule
                    index++
                    continue
                }

                val eq = line.indexOf('=')
                if (eq < 0) {
                    fail("expected `key = value`")
                }

                val key = line.substring(0, eq).trim()
                var value = line.substring(eq + 1).trim()
                // Arrays may span lines.
                while (value.startsWith("[") && !value.endsWith("]")) {
                    index++
                    if (index >= lines.size) {
                        fail("unterminated array for `$key`")
                    }

                    line = stripComment(lines[index]).trim()
                    value += " $line"
                }

                if (table != null) {
                    if (key !in RULE_KEYS) {
                        fail("unknown key `$key` in [rules.$table]; allowed: ${RULE_KEYS.joinToString(", ")}")
                    }

                    enabled[table] = parseBool(value) ?: fail("`enabled` must be true or false")
                } else {
                    if (key !in TOP_LEVEL_KEYS) {
                        fail("unknown key `$key`; allowed: ${TOP_LEVEL_KEYS.sorted().joinToString(", ")}")
                    }

                    fun array(): List<String> = parseArray(value) ?: fail("`$key` must be an array of strings")

                    config = when (key) {
                        "profile" -> config.copy(profile = parseString(value) ?: fail("`profile` must be a string"))
                        "only" -> config.copy(only = array())
                        "ignore" -> config.copy(ignore = array())
                        "exclude" -> config.copy(exclude = array())
                        else -> config.copy(excludePaths = array())
                    }
                }

                index++
            }

            checkNames(config, name)
            return config.copy(enabled = enabled)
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

            checkNames(settings, SETTINGS_BLOCK)
            return settings
        }

        /** Profiles, rules and globs named in the file must be valid. */
        private fun checkNames(config: Config, name: String) {
            val profile = config.profile
            if (profile != null && profile != "all" && Profile.entries.none { it.id == profile }) {
                throw ToolError("$name: unknown profile `$profile`")
            }

            for (rule in config.only.orEmpty() + config.ignore.orEmpty() + config.enabled.keys) {
                if (ruleNamed(rule) == null) {
                    throw ToolError("$name: unknown rule `$rule`")
                }
            }

            for (glob in config.excludePaths) {
                compileGlob(glob, name)
            }
        }

        fun compileGlob(glob: String, source: String = CONFIG_FILE): PathMatcher = try {
            FileSystems.getDefault().getPathMatcher("glob:$glob")
        } catch (e: PatternSyntaxException) {
            throw ToolError("$source: invalid glob `$glob` in `exclude_paths`: ${e.description}", e)
        } catch (e: IllegalArgumentException) {
            throw ToolError("$source: invalid glob `$glob` in `exclude_paths`: ${e.message}", e)
        }

        private fun stripComment(line: String): String {
            var inString = false
            for ((i, c) in line.withIndex()) {
                if (c == '"') {
                    inString = !inString
                }

                if (c == '#' && !inString) {
                    return line.substring(0, i)
                }
            }

            return line
        }

        private fun parseBool(value: String): Boolean? = when (value) {
            "true" -> true
            "false" -> false
            else -> null
        }

        private fun parseString(value: String): String? = Regex("""^"([^"\\]*)"$""").find(value)?.groupValues?.get(1)

        private fun parseArray(value: String): List<String>? {
            if (!value.startsWith("[") || !value.endsWith("]")) {
                return null
            }

            val body = value.substring(1, value.length - 1).trim()
            if (body.isEmpty()) {
                return emptyList()
            }

            val items = ArrayList<String>()
            var index = 0
            while (index < body.length) {
                if (body[index] != '"') {
                    return null
                }

                val end = body.indexOf('"', index + 1)
                if (end < 0 || '\\' in body.substring(index + 1, end)) {
                    return null
                }

                items += body.substring(index + 1, end)
                index = skipSpaces(body, end + 1)
                if (index < body.length) {
                    if (body[index] != ',') {
                        return null
                    }

                    index = skipSpaces(body, index + 1)
                }
            }

            return items
        }

        private fun skipSpaces(text: String, from: Int): Int {
            var index = from
            while (index < text.length && text[index].isWhitespace()) {
                index++
            }

            return index
        }
    }
}
