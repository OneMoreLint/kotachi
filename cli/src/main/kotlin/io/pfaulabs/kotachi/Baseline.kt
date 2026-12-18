package io.pfaulabs.kotachi

import io.pfaulabs.kotachi.rules.Finding
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.TreeSet
import kotlin.io.path.readText

private const val BASELINE_VERSION = 1

/**
 * Accepted findings. A fingerprint hashes the rule and the finding's key (a declaration
 * identity), never a line number, so edits elsewhere in a file do not invalidate it.
 */
internal object Baseline {
    fun read(file: Path): Set<String> {
        val text = try {
            file.readText()
        } catch (e: IOException) {
            throw ToolError("cannot read baseline $file: ${e.message}", e)
        }
        val root = try {
            Json.parseToJsonElement(text) as? JsonObject ?: throw ToolError("baseline $file is not valid JSON")
        } catch (e: SerializationException) {
            throw ToolError("baseline $file is not valid JSON", e)
        }
        val version = (root["version"] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
        if (version != BASELINE_VERSION) {
            throw ToolError("baseline $file has version $version; this kotachi reads version $BASELINE_VERSION")
        }

        val entries = root["findings"] as? JsonArray ?: throw ToolError("baseline $file has no `findings` array")
        return entries.mapTo(TreeSet()) { entry ->
            val fp = (entry as? JsonObject)?.get("fingerprint") as? JsonPrimitive
            fp?.takeIf { it.isString }?.content
                ?: throw ToolError("baseline $file has an entry without a fingerprint")
        }
    }

    fun write(file: Path, findings: List<Finding>) {
        val entries = findings
            .map { Triple(it.fingerprint, it.rule.name, it.key) }
            .distinctBy { it.first }
            .sortedWith(compareBy({ it.second }, { it.third }, { it.first }))
        val json = buildJsonObject {
            put("version", BASELINE_VERSION)
            put(
                "findings",
                buildJsonArray {
                    for ((fingerprint, rule, key) in entries) {
                        add(
                            buildJsonObject {
                                put("fingerprint", fingerprint)
                                put("rule", rule)
                                put("key", key)
                            },
                        )
                    }
                },
            )
        }
        try {
            Files.writeString(file, PRETTY.encodeToString(JsonObject.serializer(), json) + "\n")
        } catch (e: IOException) {
            throw ToolError("cannot write baseline $file: ${e.message}", e)
        }
    }
}
