package io.pfaulabs.kotachi

import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ConfigTest {
    private fun parse(toml: String): Config = Config.parse(toml.trimIndent(), "kotachi.toml")

    @Test
    fun `parses multiline arrays, comments and brace globs`() {
        val config = parse(
            """
            # top-level configuration
            profile = "slop"
            exclude = [
                ":legacy", # inline comment
                ":samples",
            ]
            exclude_paths = ["src/{legacy,generated}/**", "src/main/kotlin/#keep/**"]

            [rules.package-cycle]
            enabled = true
            """,
        )
        assertEquals("slop", config.profile)
        assertEquals(listOf(":legacy", ":samples"), config.exclude)
        assertEquals(mapOf("package-cycle" to true), config.enabled)

        val matcher = Config.compileGlob(config.excludePaths.first())
        assertTrue(matcher.matches(Path.of("src/legacy/Old.kt")))
        assertTrue(matcher.matches(Path.of("src/generated/Gen.kt")))
        assertFalse(matcher.matches(Path.of("src/main/App.kt")))
    }

    @Test
    fun `rejects invalid syntax, unknown names and malformed globs`() {
        val badConfigs = listOf(
            """unknown_key = "x"""",
            """profile = "no-such-profile"""",
            """only = ["no-such-rule"]""",
            """only = ["unwired-code", , "blocking-in-async"]""",
            """only = ["unwired-code"""",
            """exclude_paths = ["src/[unclosed/**"]""",
            "[other.table]\nenabled = true",
            """
                profile = "slop"
                profile = "architecture"
            """.trimIndent(),
        )
        for (bad in badConfigs) {
            assertFailsWith<ToolError>(bad) { parse(bad) }
        }
    }

    @Test
    fun `the plugin's settings replace kotachi toml, which may not be there too`(@TempDir dir: Path) {
        val settings = Config(profile = "slop")
        assertEquals(settings, Config.resolve(dir, settings))

        val unknownRule = Config(enabled = mapOf("no-such-rule" to true))
        val unknown = assertFailsWith<ToolError> { Config.resolve(dir, unknownRule) }
        assertTrue("kotachi { } block" in unknown.message.orEmpty(), unknown.message)

        dir.resolve(CONFIG_FILE).writeText("""profile = "architecture"""")
        assertEquals("architecture", Config.resolve(dir, null).profile)
        val twice = assertFailsWith<ToolError> { Config.resolve(dir, settings) }
        assertTrue("configured twice" in twice.message.orEmpty(), twice.message)
    }

    @Test
    fun `parses library model settings, glob files, and inline model overrides`(@TempDir dir: Path) {
        val modelDir = dir.resolve("models")
        modelDir.toFile().mkdirs()
        modelDir.resolve("custom.toml").writeText(
            """
            [library]
            name = "acme"

            [roots]
            entry_annotations = ["com.acme.Handler"]
            member_ref_attributes = ["com.acme.Workflow#onFailure"]
            """.trimIndent(),
        )
        val config = parse(
            """
            disable_models = ["spring", "jackson"]
            meta_annotations = "project"

            [models]
            files = ["models/*.toml"]

            [models.roots]
            instantiated_annotations = ["com.acme.Bean"]
            expr_ref_attributes = ["com.acme.Guard#expr"]

            [models.reflection]
            reflective_serializer = true
            proxy_type_annotations = ["com.acme.Proxied"]
            """,
        )
        assertEquals(listOf("spring", "jackson"), config.disableModels)
        assertEquals("project", config.metaAnnotations)
        assertEquals(listOf("models/*.toml"), config.modelFiles)
        assertEquals(mapOf("reflection.reflective_serializer" to true), config.inlineModelFlags)

        val models = Config.resolveModels(dir, config)
        assertTrue(models.roots().entryAnnotations().matches("com.acme.Handler"))
        assertTrue(models.roots().instantiatedAnnotations().matches("com.acme.Bean"))
        assertEquals(setOf("onFailure"), models.roots().memberRefAttributes()["com.acme.Workflow"])
        assertEquals(setOf("expr"), models.roots().exprRefAttributes()["com.acme.Guard"])
        assertTrue(models.reflection().proxyTypeAnnotations().matches("com.acme.Proxied"))
        assertTrue(models.hasReflectiveSerializer(emptyList(), emptyList()))
        assertFalse(models.roots().instantiatedAnnotations().matches("org.springframework.stereotype.Service"))
    }

    @Test
    fun `rejects unknown model packs, sections, keys, and meta_annotations modes`() {
        val badConfigs = listOf(
            """disable_models = ["no-such-pack"]""",
            """meta_annotations = "bogus"""",
            "[models]\nunknown = []",
            "[models.unknown]\nentry_annotations = []",
            "[models.roots]\nunknown_key = []",
            """[models.roots]
di_container = "yes"""",
        )
        for (bad in badConfigs) {
            assertFailsWith<ToolError>(bad) { parse(bad) }
        }
    }
}
