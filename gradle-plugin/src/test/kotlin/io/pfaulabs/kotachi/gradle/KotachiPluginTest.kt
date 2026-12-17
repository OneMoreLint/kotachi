package io.pfaulabs.kotachi.gradle

import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Path
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.copyToRecursively
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteExisting
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Runs the plugin on the unwired-code fixture: its report must be the one the CLI gives. */
@OptIn(ExperimentalPathApi::class)
class KotachiPluginTest {
    @TempDir
    lateinit var build: Path

    /** The Gradle that builds kotachi, and the last Gradle 8. */
    @ParameterizedTest
    @ValueSource(strings = ["", "8.14.9"])
    fun `kotachiCheck reports what the CLI reports`(gradleVersion: String) {
        copyFixture()
        val script = build.resolve("build.gradle.kts")
        script.writeText(script.readText() + NAMES_TASK_TYPE)
        val runner = onGradle(gradleVersion, runner("kotachiCheck", "--only=unwired-code"))

        val result = runner.buildAndFail()

        assertEquals(TaskOutcome.FAILED, result.task(":kotachiCheck")?.outcome, result.output)
        assertTrue(expectedReport() in result.output, result.output)
        assertTrue("kotachi found problems; see the report above" in result.output, result.output)
    }

    /** The second run reuses the entry the first stored, and still reports. */
    @ParameterizedTest
    @ValueSource(strings = ["", "8.14.9"])
    fun `kotachiCheck works with the configuration cache`(gradleVersion: String) {
        copyFixture()
        val runner = onGradle(gradleVersion, runner("kotachiCheck", "--only=unwired-code", "--configuration-cache"))

        val first = runner.buildAndFail()
        val second = runner.buildAndFail()

        assertTrue("Configuration cache entry stored" in first.output, first.output)
        assertTrue("Configuration cache entry reused" in second.output, second.output)
        assertTrue(expectedReport() in second.output, second.output)
    }

    /** Every project's model task reads only that project; the report is the same. */
    @Test
    fun `kotachiCheck works with isolated projects`() {
        copyFixture()
        // The fixture's own `subprojects { }` would break isolation: repositories go to settings.
        val script = build.resolve("build.gradle.kts")
        script.writeText(script.readText().replace(SUBPROJECT_REPOSITORIES, ""))
        val settings = build.resolve("settings.gradle.kts")
        settings.writeText(settings.readText() + SETTINGS_REPOSITORIES)
        // TestKit injects the plugin under test into the build's class loaders; with isolated projects the
        // Kotlin Gradle plugin's usage statistics then fail to load. A build that resolves kotachi as
        // usual (includeBuild, the Plugin Portal) does not need this.
        build.resolve("gradle.properties").writeText("kotlin.internal.collectFUSMetrics=false\n")
        val runner = runner("kotachiCheck", "--only=unwired-code", "-Dorg.gradle.isolated-projects=true")

        val first = runner.buildAndFail()
        val second = runner.buildAndFail()

        assertEquals(TaskOutcome.FAILED, first.task(":kotachiCheck")?.outcome, first.output)
        assertTrue(expectedReport() in first.output, first.output)
        assertTrue("Configuration cache entry reused" in second.output, second.output)
    }

    /** The `kotachi { }` block reaches the analyzer, in the Kotlin DSL of both Gradle lines. */
    @ParameterizedTest
    @ValueSource(strings = ["", "8.14.9"])
    fun `the kotachi block in settings configures kotachiCheck`(gradleVersion: String) {
        copyFixture()
        val settings = build.resolve("settings.gradle.kts")
        settings.writeText(settings.readText() + SETTINGS_BLOCK)
        // As with isolated projects: once settings use the injected plugin, the Kotlin Gradle plugin's
        // usage statistics fail to load from the configuration cache under TestKit.
        val runner = onGradle(
            gradleVersion,
            runner("kotachiCheck", "--configuration-cache"),
            properties = "kotlin.internal.collectFUSMetrics=false\n",
        )

        val result = runner.buildAndFail()

        assertTrue("class `Formatter` is never used" in result.output, result.output)
        assertTrue("ShortHandler" !in result.output, result.output)
        assertTrue("error[package-cycle]" !in result.output, result.output)
    }

    @Test
    fun `the kotachi block propagates modelsFiles, disableModels, and metaAnnotations`() {
        copyFixture()
        val modelFile = build.resolve("models/custom.toml")
        modelFile.parent.createDirectories()
        modelFile.writeText(
            """
            [library]
            name = "acme"

            [roots]
            entry_annotations = ["demo.core.CustomEntry"]
            """.trimIndent(),
        )
        build.resolve("core/src/main/kotlin/demo/core/CustomEntry.kt").writeText(
            """
            package demo.core
            annotation class CustomEntry

            @CustomEntry
            class CustomEntryTarget
            """.trimIndent(),
        )
        val settings = build.resolve("settings.gradle.kts")
        settings.writeText(settings.readText() + MODELS_SETTINGS_BLOCK)

        val result = runner("kotachiCheck", "--only=unwired-code").buildAndFail()

        assertTrue("framework annotation `CustomEntryTarget`" in result.output, result.output)
        assertTrue("class `CustomEntryTarget` is never used" !in result.output, result.output)
    }

    @Test
    fun `the kotachi block and kotachi toml together are an error`() {
        copyFixture()
        val settings = build.resolve("settings.gradle.kts")
        settings.writeText(settings.readText() + SETTINGS_BLOCK)
        build.resolve("kotachi.toml").writeText("""profile = "slop"""" + "\n")

        val result = runner("kotachiCheck").buildAndFail()

        assertTrue("kotachi is configured twice" in result.output, result.output)
    }

    @Test
    fun `--output writes the report to a file`() {
        copyFixture()

        val result = runner("kotachiCheck", "--only=unwired-code", "--format=json", "--output=build/kotachi.json")
            .buildAndFail()

        val report = build.resolve("build/kotachi.json").readText()
        assertTrue(""""rule": "unwired-code"""" in report, report)
        assertTrue(""""suppress": "// kotachi-ignore[unwired-code]: <reason>"""" in report, report)
        assertTrue("kotachi found problems; see the report in" in result.output, result.output)
    }

    @Test
    fun `every check task runs kotachiCheck`() {
        copyFixture()

        val output = runner("check", "--dry-run").build().output

        assertTrue(":kotachiCheck SKIPPED" in output, output)
        assertTrue(":core:kotachiModel SKIPPED" in output, output)
    }

    @Test
    fun `a removed project leaves no model behind`() {
        copyFixture()
        runner("kotachiCheck", "--only=unwired-code").buildAndFail()
        val settings = build.resolve("settings.gradle.kts")
        settings.writeText(settings.readText().replace(""", ":tool"""", ""))

        runner("kotachiCheck", "--only=unwired-code").buildAndFail()

        val models = build.resolve("build/kotachi/model").listDirectoryEntries().map { it.name }.sorted()
        assertEquals(listOf("_root.json", "app.json", "core.json"), models)
    }

    @Test
    fun `kotachiFix refuses a build git does not track, and a dry run changes nothing`() {
        copyFixture()
        val sources = build.resolve("app/src/main/kotlin")
        val before = snapshot(sources)

        val refused = runner("kotachiFix", "--only=unwired-code").buildAndFail()
        val dryRun = runner("kotachiFix", "--only=unwired-code", "--preview", "--allow-dirty").build()

        assertTrue("pass --allow-dirty to fix anyway" in refused.output, refused.output)
        assertTrue("kotachi could not fix this build" in refused.output, refused.output)
        assertTrue("kotachi: would fix " in dryRun.output, dryRun.output)
        assertTrue("the `kotachiCheck` task lists them" in dryRun.output, dryRun.output)
        assertEquals(before, snapshot(sources))
    }

    private fun snapshot(dir: Path): Map<String, String> =
        dir.toFile().walk().filter { it.isFile }.associate { it.path to it.readText() }

    /** The CLI's report, which names the CLI's fix command where the plugin names its task. */
    private fun expectedReport(): String =
        FIXTURE.resolve("expected.txt").readText().replace("`kotachi fix` can", "the `kotachiFix` task can")

    private fun runner(vararg args: String): GradleRunner = GradleRunner.create()
        .withProjectDir(build.toFile())
        .withPluginClasspath()
        .withArguments(*args, "-Pkotachi.home=${System.getProperty("kotachi.home")}")

    /** [runner] on [gradleVersion] (empty: the Gradle that builds kotachi), with [properties] in the build. */
    private fun onGradle(gradleVersion: String, runner: GradleRunner, properties: String = ""): GradleRunner {
        var text = properties
        if (gradleVersion.isNotEmpty()) {
            runner.withGradleVersion(gradleVersion)
            // Gradle 8 runs on Java 24 at most, whatever JDK runs these tests.
            text += "org.gradle.java.home=${System.getProperty("kotachi.gradle8JavaHome")}\n"
        }
        if (text.isNotEmpty()) {
            build.resolve("gradle.properties").writeText(text)
        }
        return runner
    }

    /** The fixture with the plugin applied in its settings. */
    private fun copyFixture() {
        build.createDirectories()
        FIXTURE.copyToRecursively(build, followLinks = false, overwrite = true)
        build.resolve("expected.txt").deleteExisting()
        val settings = build.resolve("settings.gradle.kts")
        settings.writeText(APPLY_PLUGIN + settings.readText())
    }

    private companion object {
        const val APPLY_PLUGIN = """plugins { id("io.pfaulabs.kotachi") }
"""

        // A build script that names the task type reads the plugin's Kotlin metadata.
        const val NAMES_TASK_TYPE = """tasks.named<io.pfaulabs.kotachi.gradle.KotachiCheck>("kotachiCheck") {
    format.set("text")
}
"""

        // The architecture rules, all ignored, and unwired-code turned on: only unwired-code runs.
        const val SETTINGS_BLOCK = """
kotachi {
    profile = "architecture"
    ignore = listOf("long-file", "package-cycle", "wide-directory")
    excludePaths = listOf("core/src/main/kotlin/demo/core/Handlers.kt")
    rules {
        register("unwired-code") { enabled = true }
    }
}
"""

        const val MODELS_SETTINGS_BLOCK = """
kotachi {
    disableModels = listOf("spring")
    modelsFiles = listOf("models/*.toml")
    metaAnnotations = "project"
}
"""

        const val SUBPROJECT_REPOSITORIES = """subprojects {
    repositories { mavenCentral() }
}
"""

        const val SETTINGS_REPOSITORIES = """dependencyResolutionManagement { repositories { mavenCentral() } }
"""

        val FIXTURE: Path = Path.of(System.getProperty("kotachi.repoRoot"), "tests/fixtures/unwired-code/reported")
    }
}
