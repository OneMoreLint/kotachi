package io.pfaulabs.kotachi.gradle

import io.pfaulabs.kotachi.api.Configuration
import org.gradle.api.GradleException
import org.gradle.api.IsolatedAction
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.initialization.ProjectDescriptor
import org.gradle.api.initialization.Settings
import org.gradle.api.provider.Property
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters
import java.io.File
import java.nio.file.Files

/**
 * Applied in settings.gradle(.kts). Applies the init script the CLI uses, so every project gets
 * the same `kotachiModel` task, and adds `kotachiCheck` and `kotachiFix` to the root project: they run the
 * analyzer on the model those tasks write, and every `check` task depends on `kotachiCheck`. The `kotachi { }` block
 * there configures it.
 */
class KotachiPlugin : Plugin<Settings> {
    override fun apply(settings: Settings) {
        val gradle = settings.gradle
        val extension = settings.extensions.create("kotachi", KotachiExtension::class.java)
        val buildRoot = settings.rootDir
        val modelDir = File(buildRoot, "build/kotachi/model")
        val extra = gradle.extensions.extraProperties
        // Installed through a value source: files it writes are not configuration cache inputs, so the
        // first build does not invalidate the cache entry it stores.
        val script = settings.providers.of(InitScriptSource::class.java) {
            it.parameters.dir.set(File(gradle.gradleUserHomeDir, "kotachi/${PluginInfo.version}").absolutePath)
        }.get()

        val cacheDir = File(gradle.gradleUserHomeDir, "kotachi/dists")
        val offline = gradle.startParameter.isOffline
        val tomlExclude = settings.providers.of(TomlExcludeSource::class.java) {
            it.parameters.file.set(File(buildRoot, "kotachi.toml").absolutePath)
        }
        // Every project's path comes from settings, since a project may not look at the others
        // (isolated projects).
        gradle.settingsEvaluated { evaluated ->
            val paths = projectPaths(evaluated.rootProject)
            val configuration = extension.toConfiguration()
            val cliExclude = gradle.startParameter.taskRequests.any { req ->
                req.args.any { it == "--exclude" || it.startsWith("--exclude=") }
            }
            val hasTomlExclude = configuration == null && tomlExclude.get()
            val needArtifacts = configuration?.exclude?.isNotEmpty() == true || cliExclude || hasTomlExclude
            extra.set("kotachi.modelDir", modelDir.absolutePath)
            extra.set("kotachi.version", PluginInfo.version)
            extra.set("kotachi.needArtifacts", needArtifacts.toString())
            gradle.apply { it.from(script) }
            gradle.lifecycle.beforeProject(
                AddTasks(buildRoot, modelDir, cacheDir, offline, paths, configuration),
            )
        }
    }
}

private val EXCLUDE_KEY = Regex("""exclude\s*=""")
private val EMPTY_ARRAY = Regex("""^\[\s*]$""")

/** Returns true when [text] sets a non-empty top-level `exclude` key before any `[table]` header. */
internal fun hasTopLevelTomlExclude(text: String): Boolean {
    val lines = text.lineSequence().iterator()
    while (lines.hasNext()) {
        val trimmed = stripTomlComment(lines.next()).trim()
        if (trimmed.isEmpty()) {
            continue
        }

        if (trimmed.startsWith("[")) {
            return false
        }

        val match = EXCLUDE_KEY.matchAt(trimmed, 0) ?: continue
        val rest = StringBuilder(trimmed.substring(match.range.last + 1).trim())
        while (rest.startsWith("[") && !rest.contains("]") && lines.hasNext()) {
            rest.append(' ').append(stripTomlComment(lines.next()).trim())
        }

        if (!EMPTY_ARRAY.matches(rest.toString().trim())) {
            return true
        }
    }

    return false
}

private fun stripTomlComment(line: String): String {
    var quote = '\u0000'
    var i = 0
    while (i < line.length) {
        val c = line[i]
        when {
            quote == '"' && c == '\\' -> i++
            quote != '\u0000' && c == quote -> quote = '\u0000'
            quote == '\u0000' && (c == '"' || c == '\'') -> quote = c
            quote == '\u0000' && c == '#' -> return line.substring(0, i)
        }

        i++
    }

    return line
}

private fun projectPaths(project: ProjectDescriptor): List<String> =
    listOf(project.path) + project.children.sortedBy { it.path }.flatMap { projectPaths(it) }

private fun modelFileName(path: String): String =
    if (path == ":") "_root.json" else "${path.substring(1).replace(":", "__")}.json"

/**
 * Runs in each project before its build script: `kotachiCheck` and `kotachiFix` in the root
 * project, and the task dependency of `check`. Gradle copies it into every project, so it holds
 * only plain values.
 */
private class AddTasks(
    private val buildRoot: File,
    private val modelDir: File,
    private val cacheDir: File,
    private val offline: Boolean,
    private val projectPaths: List<String>,
    private val settings: Configuration?,
) : IsolatedAction<Project> {
    override fun execute(project: Project) {
        if (project.path == ":") {
            project.tasks.register("kotachiCheck", KotachiCheck::class.java) { task ->
                task.group = "verification"
                task.description = "Runs kotachi, the whole-program Kotlin linter, on this build."
                configure(project, task)
            }
            project.tasks.register("kotachiFix", KotachiFix::class.java) { task ->
                task.group = "verification"
                task.description = "Makes the mechanical changes kotachi's findings ask for, if they compile."
                configure(project, task)
            }
        }

        project.tasks.configureEach { task ->
            if (task.name == "check") {
                task.dependsOn(":kotachiCheck")
            }
        }
    }

    private fun configure(project: Project, task: KotachiTask) {
        task.buildRoot.set(buildRoot)
        task.modelDir.set(modelDir)
        task.expectedModelFiles.set(projectPaths.map(::modelFileName))
        task.distributionHome.set(project.providers.gradleProperty("kotachi.home"))
        task.cacheDir.set(cacheDir)
        task.offline.set(offline)
        task.kotachiOpts.set(project.providers.environmentVariable("KOTACHI_OPTS"))
        task.settings.set(settings)
        task.dependsOn(projectPaths.map { "${it.removeSuffix(":")}:kotachiModel" })
    }
}

/** Writes the bundled init script where Gradle can apply it, unless the same text is already there. */
abstract class InitScriptSource : ValueSource<String, InitScriptSource.Parameters> {
    interface Parameters : ValueSourceParameters {
        val dir: Property<String>
    }

    override fun obtain(): String {
        val text = InitScriptSource::class.java.getResourceAsStream(INIT_SCRIPT)?.use { it.readBytes() }
            ?: throw GradleException("the kotachi plugin is incomplete: $INIT_SCRIPT is missing")
        val dir = File(parameters.dir.get())
        val target = File(dir, INIT_SCRIPT)
        if (target.isFile && target.readBytes().contentEquals(text)) {
            return target.absolutePath
        }

        dir.mkdirs()
        val temp = File.createTempFile(INIT_SCRIPT, ".tmp", dir).toPath()
        try {
            Files.write(temp, text)
            moveAtomicallyOrFallback(temp, target.toPath())
        } finally {
            Files.deleteIfExists(temp)
        }

        return target.absolutePath
    }

    private companion object {
        const val INIT_SCRIPT = "kotachi-model.init.gradle"
    }
}

/** Checks whether `kotachi.toml` sets a non-empty top-level `exclude`, without fingerprinting the whole file. */
internal abstract class TomlExcludeSource : ValueSource<Boolean, TomlExcludeSource.Parameters> {
    interface Parameters : ValueSourceParameters {
        val file: Property<String>
    }

    override fun obtain(): Boolean {
        val file = File(parameters.file.get())
        if (!file.isFile) {
            return false
        }

        return hasTopLevelTomlExclude(file.readText())
    }
}

/** The kotachi release this plugin runs, and the SHA-256 of its archive (empty in a development build). */
internal object PluginInfo {
    private val properties = java.util.Properties().apply {
        val stream = PluginInfo::class.java.getResourceAsStream("kotachi-plugin.properties")
            ?: throw GradleException("the kotachi plugin is incomplete: kotachi-plugin.properties is missing")
        stream.use { load(it) }
    }

    val version: String = properties.getProperty("version")
    val sha256: String = properties.getProperty("sha256", "")
}
