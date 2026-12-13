package io.github.onemorelint.kotachi.gradle

import org.gradle.api.GradleException
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.initialization.Settings
import org.gradle.api.provider.Property
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters
import org.gradle.api.tasks.Delete
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.Callable

/**
 * Applied in settings.gradle(.kts). Applies the init script the CLI uses, so every project gets
 * the same `kotachiModel` task, and adds `kotachiCheck` to the root project: it runs the analyzer
 * on the model those tasks write, and every `check` task depends on it.
 */
class KotachiPlugin : Plugin<Settings> {
    override fun apply(settings: Settings) {
        val gradle = settings.gradle
        val buildRoot = settings.rootDir
        val modelDir = File(buildRoot, "build/kotachi/model")
        val extra = gradle.extensions.extraProperties
        extra.set("kotachi.modelDir", modelDir.absolutePath)
        extra.set("kotachi.version", PluginInfo.version)
        // Installed through a value source: files it writes are not configuration cache inputs, so the
        // first build does not invalidate the cache entry it stores.
        val script = settings.providers.of(InitScriptSource::class.java) {
            it.parameters.dir.set(File(gradle.gradleUserHomeDir, "kotachi/${PluginInfo.version}").absolutePath)
        }.get()
        gradle.apply { it.from(script) }

        gradle.rootProject { root ->
            root.tasks.register("kotachiCleanModel", Delete::class.java) { it.delete(modelDir) }
            root.tasks.register("kotachiCheck", KotachiCheck::class.java) { task ->
                task.group = "verification"
                task.description = "Runs kotachi, the whole-program Kotlin linter, on this build."
                task.buildRoot.set(buildRoot)
                task.modelDir.set(modelDir)
                task.distributionHome.set(root.providers.gradleProperty("kotachi.home"))
                task.cacheDir.set(File(gradle.gradleUserHomeDir, "kotachi/dists"))
                task.offline.set(gradle.startParameter.isOffline)
                task.dependsOn(Callable { modelTasks(root) })
            }
        }
        gradle.allprojects { project ->
            project.tasks.configureEach { task ->
                when (task.name) {
                    "kotachiModel" -> task.dependsOn(":kotachiCleanModel")
                    "check" -> task.dependsOn(":kotachiCheck")
                }
            }
        }
    }

    private fun modelTasks(root: Project): List<String> =
        root.allprojects.map { "${it.path.removeSuffix(":")}:kotachiModel" }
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
        val temp = File.createTempFile(INIT_SCRIPT, ".tmp", dir)
        temp.writeBytes(text)
        Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        return target.absolutePath
    }

    private companion object {
        const val INIT_SCRIPT = "kotachi-model.init.gradle"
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
