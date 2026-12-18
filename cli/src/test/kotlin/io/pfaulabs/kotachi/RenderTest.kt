package io.pfaulabs.kotachi

import io.pfaulabs.kotachi.rules.BlockingInAsync
import io.pfaulabs.kotachi.rules.Finding
import io.pfaulabs.kotachi.rules.RULES
import io.pfaulabs.kotachi.semantic.Pos
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RenderTest {
    private val finding = Finding(
        rule = BlockingInAsync.meta,
        key = ":app/main|fun|demo.Service.poll()",
        message = "suspend function `Service.poll` calls blocking function `java.lang.Thread.sleep`",
        pos = Pos("src/main/kotlin/demo/Service.kt", 16, 17, 16, 21),
        evidence = listOf("`java.lang.Thread.sleep` called at src/main/kotlin/demo/Service.kt:16:17"),
        fix = "use `delay(...)`",
        legitIf = "blocking dispatcher",
    )

    private val report = CheckReport(
        findings = listOf(finding),
        suppressed = 2,
        baselined = 1,
        notes = listOf(Note(Pos("src/main/kotlin/demo/Service.kt", 3, 1, 3, 10), "unused directive")),
    )

    @Test
    fun `JsonRenderer emits schema-conforming finding and note fields`() {
        val root = Json.parseToJsonElement(JsonRenderer.render(report)).jsonObject
        assertEquals(JSON_SCHEMA_VERSION, root.getValue("schema_version").jsonPrimitive.int)
        assertEquals(1, root.getValue("count").jsonPrimitive.int)
        assertEquals(2, root.getValue("suppressed").jsonPrimitive.int)
        assertEquals(1, root.getValue("baselined").jsonPrimitive.int)

        val first = root.getValue("findings").jsonArray.single().jsonObject
        assertEquals("blocking-in-async", first.getValue("rule").jsonPrimitive.content)
        assertEquals(finding.fingerprint, first.getValue("fingerprint").jsonPrimitive.content)
        assertEquals(16, first.getValue("location").jsonObject.getValue("line").jsonPrimitive.int)
        assertEquals(
            "// kotachi-ignore[blocking-in-async]: <reason>",
            first.getValue("suppress").jsonPrimitive.content,
        )
        assertEquals(
            listOf("fix", "legit_if", "suppress", "docs_url"),
            first.keys.toList().takeLast(4),
        )

        val note = root.getValue("notes").jsonArray.single().jsonObject
        assertEquals("unused directive", note.getValue("message").jsonPrimitive.content)
    }

    @Test
    fun `SarifRenderer emits SARIF 2_1_0 with valid rule indices and fingerprints`() {
        val root = Json.parseToJsonElement(SarifRenderer.render(report)).jsonObject
        assertEquals("2.1.0", root.getValue("version").jsonPrimitive.content)

        val run = root.getValue("runs").jsonArray.single().jsonObject
        val rules = run.getValue("tool").jsonObject.getValue("driver").jsonObject.getValue("rules").jsonArray
        assertEquals(RULES.size, rules.size)

        val result = run.getValue("results").jsonArray.single().jsonObject
        val ruleIndex = result.getValue("ruleIndex").jsonPrimitive.int
        assertEquals("blocking-in-async", result.getValue("ruleId").jsonPrimitive.content)
        val rule = rules[ruleIndex].jsonObject
        assertEquals("blocking-in-async", rule.getValue("id").jsonPrimitive.content)
        val help = rule.getValue("help").jsonObject.getValue("text").jsonPrimitive.content
        assertTrue("Suppress with `// kotachi-ignore[blocking-in-async]: <reason>`." in help, help)
        assertEquals(
            finding.fingerprint,
            result.getValue("partialFingerprints").jsonObject.getValue("kotachi/v1").jsonPrimitive.content,
        )
    }
}
