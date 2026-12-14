package io.github.onemorelint.kotachi.gradle

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ArchiveOperations
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileSystemOperations
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.options.Option
import org.gradle.process.ExecOperations
import org.gradle.work.DisableCachingByDefault
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.DigestInputStream
import java.security.MessageDigest
import javax.inject.Inject

/**
 * Runs the kotachi analyzer on the model the `kotachiModel` tasks wrote. The analyzer is the kotachi
 * release of the plugin's version, downloaded once into the Gradle user home and checked against the
 * SHA-256 the plugin was built with; `-Pkotachi.home` points at a local install instead. Fails the
 * build when kotachi reports findings.
 */
@DisableCachingByDefault(because = "a report over the whole build; its inputs are every source and classpath")
abstract class KotachiCheck : DefaultTask() {
    @get:Internal
    abstract val buildRoot: DirectoryProperty

    @get:Internal
    abstract val modelDir: DirectoryProperty

    /** A kotachi install (the directory with `bin/kotachi`) to run instead of the release. */
    @get:Internal
    abstract val distributionHome: Property<String>

    @get:Internal
    abstract val cacheDir: DirectoryProperty

    @get:Internal
    abstract val offline: Property<Boolean>

    /** The `kotachi { }` block of settings as `kotachi.toml` text; absent when the block sets nothing. */
    @get:Input
    @get:Optional
    abstract val config: Property<String>

    @get:Input
    @get:Optional
    @get:Option(option = "format", description = "Output format: text, json or sarif.")
    abstract val format: Property<String>

    // Gradle owns --profile (build profiling), so the rule profile takes a longer name.
    @get:Input
    @get:Optional
    @get:Option(option = "rule-profile", description = "Rule profile: slop, architecture, experimental or all.")
    abstract val ruleProfile: Property<String>

    @get:Input
    @get:Optional
    @get:Option(option = "only", description = "Comma-separated rules to run, whatever the profile.")
    abstract val only: Property<String>

    @get:Input
    @get:Optional
    @get:Option(option = "ignore", description = "Comma-separated rules to skip.")
    abstract val ignore: Property<String>

    @get:Input
    @get:Optional
    @get:Option(option = "exclude", description = "Comma-separated Gradle projects to leave out, e.g. :legacy.")
    abstract val exclude: Property<String>

    @get:Input
    @get:Optional
    @get:Option(option = "baseline", description = "Hide the findings recorded in this baseline file.")
    abstract val baseline: Property<String>

    @get:Input
    @get:Optional
    @get:Option(option = "write-baseline", description = "Record the current findings in this file and pass.")
    abstract val writeBaseline: Property<String>

    @get:Input
    @get:Optional
    @get:Option(option = "output", description = "Write the report to this file instead of the console.")
    abstract val output: Property<String>

    @get:Inject
    protected abstract val exec: ExecOperations

    @get:Inject
    protected abstract val archives: ArchiveOperations

    @get:Inject
    protected abstract val files: FileSystemOperations

    @TaskAction
    fun check() {
        val root = buildRoot.get().asFile
        val settings = config.orNull?.let { writeSettings(root, it) }
        val report = output.map { File(it).takeIf(File::isAbsolute) ?: File(root, it) }.orNull
        val exitCode = (report?.let(::openReport) ?: OutputStream.nullOutputStream()).use { out ->
            exec.exec { spec ->
                spec.executable = launcher().absolutePath
                spec.args(arguments(root) + settings?.let { listOf("--config", it.absolutePath) }.orEmpty())
                spec.workingDir = root
                spec.isIgnoreExitValue = true
                if (report != null) {
                    spec.standardOutput = out
                }
                // The JVM running Gradle is Java 17 or newer, or this plugin would not have loaded.
                if (System.getenv("KOTACHI_JAVA_HOME") == null) {
                    spec.environment("KOTACHI_JAVA_HOME", System.getProperty("java.home"))
                }
            }.exitValue
        }

        report?.let { logger.lifecycle("kotachi report: {}", it) }
        when (exitCode) {
            0 -> Unit
            1 -> throw GradleException("kotachi found problems; see the report ${report?.let { "in $it" } ?: "above"}")
            else -> throw GradleException("kotachi failed with exit code $exitCode; see the error above")
        }
    }

    private fun launcher(): File {
        val home = distributionHome.map { File(it) }.orNull ?: release()
        val windows = System.getProperty("os.name").lowercase().contains("windows")
        val launcher = File(home, if (windows) "bin/kotachi.bat" else "bin/kotachi")
        if (!launcher.isFile) {
            throw GradleException("no kotachi launcher at $launcher; is $home a kotachi install?")
        }

        return launcher
    }

    private fun arguments(root: File): List<String> {
        val options = listOf(
            "--format" to format,
            "--profile" to ruleProfile,
            "--only" to only,
            "--ignore" to ignore,
            "--exclude" to exclude,
            "--baseline" to baseline,
            "--write-baseline" to writeBaseline,
        )
        return listOf("check", root.absolutePath, "--model", modelDir.get().asFile.absolutePath) +
            options.flatMap { (flag, value) -> value.orNull?.let { listOf(flag, it) }.orEmpty() }
    }

    /** Writes the `kotachi { }` settings where the analyzer reads them; they may not compete with `kotachi.toml`. */
    private fun writeSettings(root: File, text: String): File {
        if (File(root, CONFIG_FILE).isFile) {
            throw GradleException(
                "kotachi is configured twice: by the kotachi { } block in settings and by $CONFIG_FILE; keep one",
            )
        }

        val file = File(modelDir.get().asFile.parentFile, "settings.toml")
        file.parentFile.mkdirs()
        file.writeText(text)
        return file
    }

    private fun openReport(report: File): OutputStream {
        report.parentFile.mkdirs()
        return report.outputStream()
    }

    /** The release install in the Gradle user home, downloaded and unpacked on first use. */
    private fun release(): File {
        val version = PluginInfo.version
        if (PluginInfo.sha256.isEmpty()) {
            throw GradleException(
                "this development build of the kotachi plugin has no release to download; " +
                    "run it with -Pkotachi.home=<a kotachi install>",
            )
        }

        val cache = cacheDir.get().asFile
        val home = File(cache, "kotachi-$version")
        if (File(home, "bin/kotachi").isFile) {
            return home
        }

        if (offline.get()) {
            throw GradleException("kotachi $version is not downloaded yet and Gradle runs offline")
        }

        cache.mkdirs()
        val archive = download(version, cache.toPath())
        val staging = Files.createTempDirectory(cache.toPath(), "unpack-")
        try {
            files.copy { spec ->
                spec.from(archives.tarTree(archives.gzip(archive.toFile())))
                spec.into(staging.toFile())
            }
            Files.move(staging.resolve("kotachi-$version"), home.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } catch (raced: IOException) {
            // Another build unpacked the same release first.
            if (!File(home, "bin/kotachi").isFile) {
                throw raced
            }
        } finally {
            files.delete { it.delete(staging.toFile(), archive.toFile()) }
        }

        return home
    }

    private fun download(version: String, dir: Path): Path {
        val name = "kotachi-$version.tar.gz"
        val uri = URI.create("$RELEASES/v$version/$name")
        logger.lifecycle("Downloading {}", uri)
        val archive = Files.createTempFile(dir, name, ".part")
        val digest = MessageDigest.getInstance("SHA-256")
        DigestInputStream(uri.toURL().openStream(), digest).use {
            Files.copy(it, archive, StandardCopyOption.REPLACE_EXISTING)
        }

        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        if (actual != PluginInfo.sha256) {
            Files.delete(archive)
            throw GradleException("checksum mismatch for $uri: expected ${PluginInfo.sha256}, got $actual")
        }

        return archive
    }

    private companion object {
        const val RELEASES = "https://github.com/OneMoreLint/kotachi/releases/download"
        const val CONFIG_FILE = "kotachi.toml"
    }
}
