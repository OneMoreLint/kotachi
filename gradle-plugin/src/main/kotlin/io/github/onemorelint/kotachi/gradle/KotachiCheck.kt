package io.github.onemorelint.kotachi.gradle

import io.github.onemorelint.kotachi.api.Configuration
import io.github.onemorelint.kotachi.api.Outcome
import io.github.onemorelint.kotachi.api.Request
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
import org.gradle.work.DisableCachingByDefault
import org.gradle.workers.WorkerExecutor
import java.io.File
import java.io.IOException
import java.io.ObjectInputStream
import java.lang.management.ManagementFactory
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.DigestInputStream
import java.security.MessageDigest
import javax.inject.Inject

/**
 * Runs the kotachi analyzer on the model the `kotachiModel` tasks wrote, in a worker process (see
 * [KotachiWork]). The analyzer is the kotachi release of the plugin's version, downloaded once into the
 * Gradle user home and checked against the SHA-256 the plugin was built with; `-Pkotachi.home` points
 * at a local install instead. Fails the build when kotachi reports findings.
 */
@DisableCachingByDefault(because = "a report over the whole build; its inputs are every source and classpath")
abstract class KotachiCheck : DefaultTask() {
    @get:Internal
    abstract val buildRoot: DirectoryProperty

    @get:Internal
    abstract val modelDir: DirectoryProperty

    /** A kotachi install (the directory with `bin` and `lib`) to run instead of the release. */
    @get:Internal
    abstract val distributionHome: Property<String>

    @get:Internal
    abstract val cacheDir: DirectoryProperty

    @get:Internal
    abstract val offline: Property<Boolean>

    /** The `kotachi { }` block of settings; absent when the block sets nothing. */
    @get:Input
    @get:Optional
    abstract val settings: Property<Configuration>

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
    protected abstract val workers: WorkerExecutor

    @get:Inject
    protected abstract val archives: ArchiveOperations

    @get:Inject
    protected abstract val files: FileSystemOperations

    @TaskAction
    fun check() {
        val root = buildRoot.get().asFile
        val home = distributionHome.map { File(it) }.orNull ?: release()
        if (!File(home, CLASSPATH_JAR).isFile) {
            throw GradleException("no kotachi install at $home: $CLASSPATH_JAR is missing")
        }

        val result = File(temporaryDir, "outcome.bin")
        val queue = workers.processIsolation { spec ->
            spec.forkOptions { fork ->
                val extra = System.getenv("KOTACHI_OPTS").orEmpty().split(' ').filter { it.isNotBlank() }
                // Gradle gives workers 512 MB; the CLI's JVM takes a quarter of the memory, as by default.
                if (extra.none { it.startsWith("-Xmx") }) {
                    fork.maxHeapSize = "${physicalMemory() / 4 / MEGABYTE}m"
                }

                fork.jvmArgs(jvmArgs() + extra)
            }
        }
        queue.submit(KotachiWork::class.java) { parameters ->
            parameters.home.set(home.absolutePath)
            parameters.request.set(request(root))
            parameters.outcome.set(result.absolutePath)
        }
        queue.await()
        val outcome = ObjectInputStream(result.inputStream()).use { it.readObject() as Outcome }
        report(root, outcome)
    }

    private fun request(root: File): Request {
        fun list(option: Property<String>): List<String>? =
            option.orNull?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }

        fun path(option: Property<String>): String? =
            option.orNull?.let { (File(it).takeIf(File::isAbsolute) ?: File(root, it)).absolutePath }

        return Request(
            root.absolutePath,
            modelDir.get().asFile.absolutePath,
            settings.orNull,
            ruleProfile.orNull,
            list(only),
            list(ignore),
            list(exclude),
            format.orNull,
            path(baseline),
            path(writeBaseline),
        )
    }

    /** Prints or writes the report and fails the build when kotachi found problems or could not run. */
    private fun report(root: File, outcome: Outcome) {
        val file = output.map { File(it).takeIf(File::isAbsolute) ?: File(root, it) }.orNull
        if (file != null) {
            file.parentFile.mkdirs()
            file.writeText(outcome.report)
        } else if (outcome.report.isNotEmpty()) {
            logger.quiet(outcome.report.trimEnd('\n'))
        }

        if (outcome.messages.isNotBlank()) {
            logger.error(outcome.messages.trimEnd('\n'))
        }

        file?.let { logger.lifecycle("kotachi report: {}", it) }
        when (outcome.exitCode) {
            0 -> Unit
            1 -> throw GradleException("kotachi found problems; see the report ${file?.let { "in $it" } ?: "above"}")
            else -> throw GradleException("kotachi could not check this build; see the error above")
        }
    }

    /** What the CLI's launcher gives the JVM. */
    private fun jvmArgs(): List<String> {
        val args = listOf("-Xss16m", "-XX:+UseParallelGC")
        // The worker runs on Gradle's JVM, as this task does.
        return if (Runtime.version().feature() >= UNSAFE_WARNING_JAVA) {
            args + "--sun-misc-unsafe-memory-access=allow"
        } else {
            args
        }
    }

    private fun physicalMemory(): Long =
        (ManagementFactory.getOperatingSystemMXBean() as com.sun.management.OperatingSystemMXBean).totalMemorySize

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
        if (File(home, CLASSPATH_JAR).isFile) {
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
            if (!File(home, CLASSPATH_JAR).isFile) {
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
        const val CLASSPATH_JAR = "lib/kotachi-classpath.jar"
        const val MEGABYTE = 1024 * 1024
        const val UNSAFE_WARNING_JAVA = 23
    }
}
