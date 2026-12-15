package io.github.onemorelint.kotachi

import io.github.onemorelint.kotachi.rules.Finding
import io.github.onemorelint.kotachi.rules.RULES
import io.github.onemorelint.kotachi.rules.RuleMeta
import io.github.onemorelint.kotachi.rules.plural
import io.github.onemorelint.kotachi.semantic.Pos
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

const val JSON_SCHEMA_VERSION = 1

data class Outcome(val findings: List<Finding>, val suppressed: Int, val baselined: Int, val notes: List<Note>)

class TextRenderer(
    private val sources: SourceCache,
    private val color: Boolean,
    /** How the reader runs the fixer, for the line that says what it can fix. */
    private val fixCommand: String = "`kotachi fix`",
) {
    private fun paint(code: String, text: String) = if (color) "\u001b[${code}m$text\u001b[0m" else text

    fun render(outcome: Outcome): String {
        val out = StringBuilder()
        for (finding in outcome.findings) {
            out.append(paint("1;31", "${finding.rule.severity.id}[${finding.rule.name}]")).append(
                paint("1", ": ${finding.message}"),
            ).append('\n')
            snippet(out, finding.pos)
            for (line in finding.evidence) out.append(label("evidence")).append(line).append('\n')
            out.append(label("fix")).append(finding.fix).append('\n')
            out.append(label("legit if")).append(finding.legitIf).append('\n')
            out.append('\n')
        }

        for (note in outcome.notes) {
            out.append(paint("1;36", "note")).append(": ").append(note.message).append('\n')
            note.pos?.let { out.append(paint("34", "  --> ")).append(it.toString()).append('\n') }
        }

        if (outcome.notes.isNotEmpty()) {
            out.append('\n')
        }

        out.append(summary(outcome)).append('\n')
        fixHint(outcome, fixCommand)?.let { out.append(it).append('\n') }
        return out.toString()
    }

    private fun label(name: String): String = "   ${paint("34", "=")} ${paint("1", "$name:")} "

    private fun snippet(out: StringBuilder, pos: Pos) {
        val lines = sources.lines(pos.file)
        val source = lines?.getOrNull(pos.line - 1)
        val width = pos.line.toString().length
        val gutter = " ".repeat(width)
        out.append(gutter).append(paint("34", "--> ")).append(pos.toString()).append('\n')
        if (source == null) {
            return
        }

        out.append(gutter).append(paint("34", " |")).append('\n')
        out.append(paint("34", "${pos.line} |")).append(' ').append(source.trimEnd()).append('\n')
        val start = (pos.col - 1).coerceIn(0, source.length)
        val end = if (pos.endLine == pos.line) {
            (pos.endCol - 1).coerceIn(start + 1, maxOf(start + 1, source.length))
        } else {
            maxOf(start + 1, source.trimEnd().length)
        }
        val pad = source.substring(0, start).map { if (it == '\t') '\t' else ' ' }.joinToString("")
        val caret = paint("1;31", "^".repeat(end - start))
        out.append(gutter).append(paint("34", " |")).append(' ').append(pad).append(caret).append('\n')
    }

    companion object {
        /** How many findings, and unused suppressions, `kotachi fix` can take; null when none. */
        fun fixHint(outcome: Outcome, fixCommand: String): String? {
            val fixable = outcome.findings.count { it.autofix != null }
            val unused = outcome.notes.count { it.unused != null }
            val findings = when (fixable) {
                0 -> null
                outcome.findings.size -> "fix all of them"
                else -> "fix $fixable of them"
            }
            val suppressions = if (unused > 0) "remove ${plural(unused, "unused suppression")}" else null
            val what = listOfNotNull(findings, suppressions).joinToString(" and ").ifEmpty { return null }
            return "kotachi: $fixCommand can $what by itself"
        }

        fun summary(outcome: Outcome): String {
            val extras = ArrayList<String>()
            if (outcome.suppressed > 0) {
                extras += "${outcome.suppressed} suppressed"
            }

            if (outcome.baselined > 0) {
                extras += "${outcome.baselined} baselined"
            }

            val tail = if (extras.isEmpty()) "" else " (${extras.joinToString(", ")})"
            if (outcome.findings.isEmpty()) {
                return "kotachi: no findings$tail"
            }

            val files = outcome.findings.map { it.pos.file }.toSortedSet().size
            return "${plural(outcome.findings.size, "finding")} in ${plural(files, "file")}$tail"
        }
    }
}

object JsonRenderer {
    fun render(outcome: Outcome): String {
        val json = buildJsonObject {
            put("schema_version", JSON_SCHEMA_VERSION)
            putJsonObject("tool") {
                put("name", "kotachi")
                put("version", Version.current)
            }
            put("count", outcome.findings.size)
            put("suppressed", outcome.suppressed)
            put("baselined", outcome.baselined)
            putJsonArray("findings") {
                for (finding in outcome.findings) {
                    addJsonObject {
                        put("rule", finding.rule.name)
                        put("severity", finding.rule.severity.id)
                        put("profile", finding.rule.profile.id)
                        put("category", finding.rule.category)
                        put("fingerprint", finding.fingerprint)
                        put("message", finding.message)
                        put("location", location(finding.pos))
                        putJsonArray("evidence") {
                            finding.evidence.forEach { add(it) }
                        }
                        put("fixable", finding.autofix != null)
                        put("fix", finding.fix)
                        put("legit_if", finding.legitIf)
                        put("suppress", finding.rule.suppression)
                        put("docs_url", finding.rule.docsUrl)
                    }
                }
            }
            putJsonArray("notes") {
                for (note in outcome.notes) {
                    addJsonObject {
                        put("message", note.message)
                        note.pos?.let { put("location", location(it)) }
                    }
                }
            }
        }

        return PRETTY.encodeToString(JsonObject.serializer(), json) + "\n"
    }

    fun location(pos: Pos): JsonObject = buildJsonObject {
        put("file", pos.file)
        put("line", pos.line)
        put("column", pos.col)
        put("end_line", pos.endLine)
        put("end_column", pos.endCol)
    }
}

/** SARIF 2.1.0, in the shape GitHub code scanning accepts. */
object SarifRenderer {
    fun render(outcome: Outcome): String {
        val rules = RULES.map { it.meta }
        val json = buildJsonObject {
            put("\$schema", "https://json.schemastore.org/sarif-2.1.0.json")
            put("version", "2.1.0")
            putJsonArray("runs") {
                addJsonObject {
                    putJsonObject("tool") {
                        putJsonObject("driver") {
                            put("name", "kotachi")
                            put("version", Version.current)
                            put("semanticVersion", Version.current)
                            put("informationUri", "https://github.com/OneMoreLint/kotachi")
                            putJsonArray("rules") {
                                for (rule in rules) {
                                    addJsonObject {
                                        put("id", rule.name)
                                        put(
                                            "name",
                                            rule.name.split('-').joinToString("") {
                                                it.replaceFirstChar(Char::uppercase)
                                            },
                                        )
                                        putJsonObject("shortDescription") { put("text", rule.summary) }
                                        putJsonObject("fullDescription") { put("text", rule.summary) }
                                        put("helpUri", rule.docsUrl)
                                        putJsonObject("help") { put("text", helpText(rule)) }
                                        putJsonObject("defaultConfiguration") { put("level", rule.severity.sarifLevel) }
                                        putJsonObject("properties") {
                                            putJsonArray("tags") {
                                                add(rule.category)
                                                add(rule.profile.id)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    putJsonArray("results") {
                        for (finding in outcome.findings) {
                            addJsonObject {
                                put("ruleId", finding.rule.name)
                                put("ruleIndex", rules.indexOf(finding.rule))
                                put("level", finding.rule.severity.sarifLevel)
                                putJsonObject("message") {
                                    val details = finding.evidence.joinToString("") { "\nevidence: $it" }
                                    put(
                                        "text",
                                        "${finding.message}$details\nfix: ${finding.fix}\nlegit if: ${finding.legitIf}",
                                    )
                                }
                                putJsonArray("locations") {
                                    addJsonObject {
                                        putJsonObject("physicalLocation") {
                                            putJsonObject("artifactLocation") {
                                                put("uri", finding.pos.file)
                                                put("uriBaseId", "%SRCROOT%")
                                            }
                                            putJsonObject("region") {
                                                put("startLine", finding.pos.line)
                                                put("startColumn", finding.pos.col)
                                                put("endLine", finding.pos.endLine)
                                                put("endColumn", finding.pos.endCol)
                                            }
                                        }
                                    }
                                }
                                putJsonObject("partialFingerprints") { put("kotachi/v1", finding.fingerprint) }
                            }
                        }
                    }
                    put("columnKind", "utf16CodeUnits")
                }
            }
        }

        return PRETTY.encodeToString(JsonObject.serializer(), json) + "\n"
    }

    private fun helpText(rule: RuleMeta): String =
        "${rule.summary} Fix: ${rule.fix}. Suppress with `${rule.suppression}`. See ${rule.docsUrl}"
}
