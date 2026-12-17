package io.pfaulabs.kotachi

import io.pfaulabs.kotachi.semantic.ProjectModel
import io.pfaulabs.kotachi.semantic.UnitModel
import io.pfaulabs.kotachi.semantic.kotachiCacheRoot
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.SortedSet
import java.util.TreeSet
import kotlin.io.path.exists
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.isExecutable
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText

/** A failure that ends the run with exit code 2 and [message] on stderr. */
class ToolError(message: String, cause: Throwable? = null) : Exception(message, cause)

@Serializable
private data class RawProject(
    val formatVersion: Int,
    val kotachiVersion: String? = null,
    val projectPath: String,
    val projectDir: String,
    val buildDir: String,
    val kotlinVersion: String? = null,
    val unsupported: List<String> = emptyList(),
    /** The Java toolchain the project compiles with, if it names one. */
    val jdkVersion: Int? = null,
    val jdkHome: String? = null,
    /** An Android module's R class jar, which the modules that depend on it compile against. */
    val rJar: String? = null,
    /** A module kotachi does not read from source: what each of its consumable variants publishes. */
    val artifacts: Map<String, List<String>> = emptyMap(),
    val units: List<RawUnit> = emptyList(),
)

@Serializable
private data class RawUnit(
    val sourceSet: String,
    val kotlinDirs: List<String>,
    val extraKotlinDirs: List<String> = emptyList(),
    val javaDirs: List<String>,
    val otherSourceDirs: List<String> = emptyList(),
    val otherClassesDirs: List<String> = emptyList(),
    val resourceDirs: List<String>,
    /** External libraries, in Gradle's order. */
    val classpath: List<String>,
    /** Resolved external Maven dependency coordinates (`group:artifact:version`). */
    val externalArtifacts: List<String> = emptyList(),
    /** Entries a plugin put on the Java classpath directly; those in a project's build directory are dropped. */
    val directClasspath: List<String> = emptyList(),
    /** Android: the platform. */
    val bootClasspath: List<String> = emptyList(),
    /** Android: this module's own R class jars. Null for other modules. */
    val rJars: List<String>? = null,
    /** Units of this build it depends on, transitively; those kotachi does not analyze are dropped. */
    val dependencies: List<String>,
    /** The variant of each project of this build it depends on, transitively, in Gradle's order. */
    val projectVariants: List<RawVariant> = emptyList(),
    /** Units of the same project whose internals it sees. */
    val friends: List<String>,
    /** The compiler's friend paths: build outputs of other projects whose internals it sees. */
    val friendPaths: List<String> = emptyList(),
    val languageVersion: String? = null,
    val apiVersion: String? = null,
    val jvmTarget: String? = null,
    val optIns: List<String> = emptyList(),
    val freeCompilerArgs: List<String> = emptyList(),
    val compilerPlugins: List<String> = emptyList(),
    val compilerPluginOptions: List<String> = emptyList(),
    val mainClasses: List<String> = emptyList(),
    val referencedNames: List<String> = emptyList(),
    val inactiveDirs: List<String> = emptyList(),
    val commonDirs: List<List<String>> = emptyList(),
    val isLibrary: Boolean = false,
    /** A source set of a project without Kotlin: analyzed only so that Kotlin code using it resolves. */
    val javaOnly: Boolean = false,
)

@Serializable
private data class RawVariant(val project: String, val variant: String)

data class LoadedModel(
    val model: ProjectModel,
    /** Modules left out by `--exclude`. */
    val excluded: List<String>,
    /** Analyzed units that an excluded module depends on, directly or through other units: it may use their API. */
    val usedByExcluded: List<String> = emptyList(),
    /** Production units that only tests of other modules depend on; analyzed as test code. */
    val testSupport: List<String> = emptyList(),
    /** The newest Java toolchain the analyzed modules compile with; null when none names one. */
    val jdkHome: String? = null,
)

private const val MODEL_FORMAT_VERSION = 2
private const val MODEL_HASH_LENGTH = 24
private const val INIT_SCRIPT_NAME = "kotachi-model.init.gradle"
private const val INIT_SCRIPT_RESOURCE = "/io/pfaulabs/kotachi/$INIT_SCRIPT_NAME"
private val json = Json { ignoreUnknownKeys = false }

/**
 * Runs the project's own Gradle with kotachi's init script and reads back the model it
 * writes. kotachi writes nothing into the project: the init script and the model live in a
 * deterministic directory under kotachi's user cache, so Gradle can reuse its configuration
 * cache across runs while stale model files from removed subprojects are cleared first.
 * Gradle itself keeps its usual `.gradle/` and runs the build's source generators into
 * `build/`, as any `./gradlew` command would.
 */
class GradleModelLoader(private val buildRoot: Path, private val progress: Progress) {
    /** Loads the model; with [written], the one the Gradle plugin's `kotachiModel` tasks already wrote. */
    fun load(exclude: List<String>, written: Path? = null): LoadedModel {
        if (written != null) {
            return read(written, exclude)
        }

        val runner = gradleCommand()
        val cache = kotachiCacheRoot()
        val initScript = installInitScript(cache)
        val modelDir = prepareModelDir(cache, buildRoot)
        val command = runner +
            listOf(
                "--init-script", initScript.toString(),
                "-Pkotachi.modelDir=$modelDir",
                "-Pkotachi.version=${Version.current}",
                "-Pkotachi.needArtifacts=${exclude.isNotEmpty()}",
                "--warning-mode=none",
                "--console=plain",
                "--quiet",
                "kotachiModel",
            )
        progress.say("loading the Gradle build model")
        val result = runProcess(command, buildRoot)
        if (result.exitCode != 0) {
            val tail = result.stderr.lines().filter { it.isNotBlank() }.takeLast(40).joinToString("\n")
            throw ToolError("Gradle could not load the build model (exit code ${result.exitCode}):\n$tail")
        }

        return read(modelDir, exclude)
    }

    private fun read(modelDir: Path, exclude: List<String>): LoadedModel {
        @Suppress("ForbiddenMethodCall") // sorted before anyone sees the order
        val files = if (modelDir.exists()) modelDir.listDirectoryEntries("*.json").sorted() else emptyList()
        if (files.isEmpty()) {
            throw ToolError(
                "no build model in $modelDir; is ${buildRoot.toAbsolutePath()} a Gradle build root?",
            )
        }

        val projects = files.map { json.decodeFromString<RawProject>(it.readText()) }
        return toModel(projects, exclude)
    }

    private fun toModel(projects: List<RawProject>, exclude: List<String>): LoadedModel {
        for (project in projects) {
            if (project.formatVersion != MODEL_FORMAT_VERSION || project.kotachiVersion != Version.current) {
                throw ToolError(
                    "the build model for ${project.projectPath} comes from another kotachi version; rerun kotachi",
                )
            }
        }

        val paths = projects.map { it.projectPath }.toSortedSet()
        for (pattern in exclude) {
            if (paths.none { matchesModule(it, pattern) }) {
                throw ToolError("--exclude $pattern matches no module; modules are: ${paths.joinToString(", ")}")
            }
        }

        val included = projects.filter { p -> exclude.none { matchesModule(p.projectPath, it) } }
        val unsupported = included.filter { it.unsupported.isNotEmpty() }
        if (unsupported.isNotEmpty()) {
            val list = unsupported.joinToString("\n") { "  ${it.projectPath}: ${it.unsupported.joinToString(", ")}" }
            val flags = unsupported.joinToString(" ") { "--exclude ${it.projectPath}" }
            throw ToolError(
                "kotachi analyzes Kotlin/JVM and Android modules only, " +
                    "and these modules use unsupported Kotlin targets:\n" +
                    "$list\n" +
                    "Exclude them to analyze the rest ($flags); declarations they use are then treated as public API.",
            )
        }

        val root = buildRoot.toRealPath()
        val units = ArrayList<UnitModel>()
        val unitIds = included.flatMap { p -> p.units.map { unitId(p.projectPath, it.sourceSet) } }.toSortedSet()
        val links = ProjectLinks(projects, included.map { it.projectPath }.toSet())
        for (project in included.sortedBy { it.projectPath }) {
            val buildDir = Path.of(project.buildDir)
            for (raw in project.units.sortedBy { it.sourceSet }) {
                val kotlinDirs = (raw.kotlinDirs + raw.extraKotlinDirs).map { Path.of(it) }
                val (generated, handWritten) = kotlinDirs.partition { it.startsWith(buildDir) }
                val kotlinRoots = handWritten.map { rel(root, it) }.sorted()
                val kotlinRootSet = kotlinRoots.toSet()
                val generatedRoots = generated.map { rel(root, it) }.sorted()
                units += UnitModel(
                    id = unitId(project.projectPath, raw.sourceSet),
                    projectPath = project.projectPath,
                    sourceSet = raw.sourceSet,
                    isTest = raw.sourceSet.contains("test", ignoreCase = true),
                    isLibrary = raw.isLibrary,
                    kotlinRoots = kotlinRoots,
                    javaRoots = raw.javaDirs.map {
                        rel(root, Path.of(it))
                    }.filter { it !in kotlinRootSet }.sorted(),
                    resourceRoots = raw.resourceDirs.map { rel(root, Path.of(it)) }.sorted(),
                    generatedRoots = generatedRoots,
                    classpath = links.classpath(project.projectPath, raw),
                    dependencies = raw.dependencies.filter { it in unitIds }.sorted(),
                    friends = (raw.friends + links.friends(project.projectPath, raw)).filter {
                        it in unitIds && it != unitId(project.projectPath, raw.sourceSet)
                    }.toSortedSet().toList(),
                    languageVersion = raw.languageVersion,
                    apiVersion = raw.apiVersion,
                    jvmTarget = raw.jvmTarget,
                    optIns = raw.optIns.sorted(),
                    compilerPlugins = raw.compilerPlugins.sorted(),
                    compilerPluginOptions = raw.compilerPluginOptions,
                    freeCompilerArgs = raw.freeCompilerArgs,
                    mainClasses = raw.mainClasses.sorted(),
                    referencedNames = raw.referencedNames.sorted(),
                    inactiveRoots = raw.inactiveDirs.map { rel(root, Path.of(it)) }.sorted(),
                    commonRoots = raw.commonDirs.map { level ->
                        level.map { rel(root, Path.of(it)) }
                            .filter { it in kotlinRootSet || it in generatedRoots }
                            .sorted()
                    }.filter { it.isNotEmpty() },
                    externalArtifacts = raw.externalArtifacts.sorted(),
                    otherSourceDirs = raw.otherSourceDirs.map { rel(root, Path.of(it)) }.sorted(),
                    otherClassesDirs = raw.otherClassesDirs.map { rel(root, Path.of(it)) }.sorted(),
                )
            }
        }

        val javaOnly = included.flatMap { p ->
            p.units.filter { it.javaOnly }.map { unitId(p.projectPath, it.sourceSet) }
        }.toSet()
        if (units.all { it.id in javaOnly }) {
            throw ToolError(
                "no Kotlin/JVM module found in ${buildRoot.toAbsolutePath()}; " +
                    "apply the org.jetbrains.kotlin.jvm plugin, or point kotachi at the build root",
            )
        }

        val testSupport = testSupportUnits(units) - javaOnly
        val marked = units.map { if (it.id in testSupport) it.copy(isTest = true) else it }
        val kotlinVersion = included.mapNotNull { it.kotlinVersion }.toSortedSet().lastOrNull()
        val excludedPaths = projects.map { it.projectPath }.filter { p -> exclude.any { matchesModule(p, it) } }
        val usedByExcluded = dependencyClosure(
            projects.filter { it.projectPath in excludedPaths }.flatMap { p -> p.units.flatMap { it.dependencies } },
            units,
        )

        val jdkHome = included.filter { it.jdkHome != null }.maxByOrNull { it.jdkVersion ?: 0 }?.jdkHome
        return LoadedModel(
            ProjectModel(root.toString(), kotlinVersion, marked),
            excludedPaths,
            usedByExcluded.toList(),
            testSupport.toList(),
            jdkHome,
        )
    }

    /** [start] and every unit they depend on, transitively, among [units]. */
    private fun dependencyClosure(start: List<String>, units: List<UnitModel>): SortedSet<String> {
        val byId = units.associateBy { it.id }
        val closure = TreeSet<String>()
        val work = ArrayDeque(start.filter { it in byId })
        while (work.isNotEmpty()) {
            val id = work.removeFirst()
            if (closure.add(id)) {
                work += byId.getValue(id).dependencies
            }
        }

        return closure
    }

    /**
     * Production units that exist for tests: modules named as test support (`:testing`,
     * `:exposed-tests`, `:test-utils`, `:integration-tests`), or modules that at least one other
     * module depends on and every such dependent is test code (their own tests do not count).
     * Published modules and modules with a main class are never test support.
     */
    private fun testSupportUnits(units: List<UnitModel>): Set<String> {
        val support = TreeSet<String>()
        do {
            val before = support.size
            for (unit in units) {
                if (unit.isTest || unit.isLibrary || unit.mainClasses.isNotEmpty() || unit.id in support) {
                    continue
                }

                val dependents =
                    units.filter { other -> other.projectPath != unit.projectPath && unit.id in other.dependencies }
                val usedByTestsOnly =
                    dependents.isNotEmpty() && dependents.all { it.isTest || it.id in support }
                val namedForTests = unit.sourceSet == "main" &&
                    TEST_SUPPORT_NAME.containsMatchIn(unit.projectPath.substringAfterLast(':'))
                if (usedByTestsOnly || namedForTests) {
                    support += unit.id
                }
            }
        } while (support.size != before)

        return support
    }

    private fun gradleCommand(): List<String> {
        val windows = System.getProperty("os.name").lowercase().contains("windows")
        val wrapper = buildRoot.resolve(if (windows) "gradlew.bat" else "gradlew")
        if (wrapper.isRegularFile()) {
            return if (wrapper.isExecutable() || windows) {
                listOf(wrapper.toAbsolutePath().toString())
            } else {
                listOf("sh", wrapper.toAbsolutePath().toString())
            }
        }

        val onPath = System.getenv("PATH").orEmpty().split(File.pathSeparator).map {
            Path.of(it, if (windows) "gradle.bat" else "gradle")
        }.firstOrNull {
            it.isRegularFile() && (windows || it.isExecutable())
        }

        return onPath?.let { listOf(it.toString()) }
            ?: throw ToolError(
                "no Gradle wrapper (gradlew) in ${buildRoot.toAbsolutePath()} and no `gradle` on PATH; " +
                    "run kotachi from the build root, or install Gradle",
            )
    }

    companion object {
        fun unitId(projectPath: String, sourceSet: String): String = "$projectPath/$sourceSet"

        fun matchesModule(projectPath: String, pattern: String): Boolean =
            projectPath == pattern || projectPath.startsWith("$pattern:")

        private fun rel(root: Path, path: Path): String {
            val real = runCatching { path.toRealPath() }.getOrDefault(path.normalize())
            val shown = if (real.startsWith(root)) root.relativize(real) else real
            return shown.invariantSeparatorsPathString
        }

        /** Locates the Gradle build root for [start]: the directory with the settings file. */
        fun findBuildRoot(start: Path): Path {
            val dir = start.toAbsolutePath().normalize()
            var current: Path? = dir
            while (current != null) {
                if (listOf("settings.gradle.kts", "settings.gradle").any { current.resolve(it).isRegularFile() }) {
                    return current
                }

                current = current.parent
            }

            if (listOf("build.gradle.kts", "build.gradle").any { dir.resolve(it).isRegularFile() }) {
                return dir
            }

            if (dir.resolve("pom.xml").isRegularFile()) {
                throw ToolError(
                    "$dir is a Maven build; kotachi reads Gradle builds only for now",
                )
            }

            throw ToolError(
                "no Gradle build at $dir: expected settings.gradle.kts, settings.gradle, " +
                    "build.gradle.kts or build.gradle",
            )
        }
    }
}

/**
 * What joins the projects of a build, which each project's model leaves out: a project reads only
 * itself under isolated projects. [projects] are all of them, modules left out by `--exclude` included.
 */
private class ProjectLinks(projects: List<RawProject>, private val analyzed: Set<String>) {
    /** Project path -> its build directory with a trailing separator, in project path order. */
    private val buildDirs =
        projects.sortedBy { it.projectPath }.associate { it.projectPath to it.buildDir + File.separator }
    private val rJars = projects.mapNotNull { p -> p.rJar?.let { p.projectPath to it } }.toMap()
    private val artifacts = projects.associate { it.projectPath to it.artifacts }

    /**
     * The compiler's classpath: platform and R classes on Android, the classes of the modules kotachi
     * does not read from source (other Kotlin targets, modules left out), libraries, then direct entries.
     */
    fun classpath(projectPath: String, unit: RawUnit): List<String> {
        // Only Android units have R classes, and they also see those of the Android modules they depend on.
        val dependencyRs = if (unit.rJars == null) {
            emptyList()
        } else {
            unit.projectVariants.map { it.project }.distinct().filter { it != projectPath }.mapNotNull { rJars[it] }
        }
        val direct = unit.directClasspath.filter { path -> buildDirs.values.none { path.startsWith(it) } }
        val modules = unit.projectVariants.filter { it.project !in analyzed }
            .flatMap { artifacts[it.project]?.get(it.variant).orEmpty() }.distinct()
        return unit.bootClasspath + unit.rJars.orEmpty() + dependencyRs + modules + unit.classpath + direct
    }

    /** Units of other projects whose classes a friend path names, as `-Xfriend-paths` grants their internals. */
    fun friends(projectPath: String, unit: RawUnit): List<String> = unit.friendPaths.mapNotNull { path ->
        val owner = buildDirs.entries.firstOrNull { (p, dir) -> p != projectPath && path.startsWith(dir) }?.key
        owner?.let {
            val classes = FRIEND_CLASSES.find(path.replace('\\', '/'))
            GradleModelLoader.unitId(it, classes?.groupValues?.get(1) ?: "main")
        }
    }
}

private val FRIEND_CLASSES = Regex("""classes/(?:kotlin|java)/([^/]+)""")

data class ProcessResult(val exitCode: Int, val stdout: String, val stderr: String)

/**
 * Runs [command] with the user's environment minus kotachi's own `KOTACHI_*` settings: the
 * build sees the environment it would see without kotachi, and kotachi adds nothing to it.
 */
fun runProcess(command: List<String>, dir: Path): ProcessResult {
    val process = ProcessBuilder(command)
        .directory(dir.toFile())
        .redirectInput(
            ProcessBuilder.Redirect.from(
                File(if (System.getProperty("os.name").lowercase().contains("windows")) "NUL" else "/dev/null"),
            ),
        )
        .apply { environment().keys.removeIf { it.startsWith("KOTACHI_") } }
        .start()
    var stdout = ""
    val reader = Thread { stdout = process.inputStream.bufferedReader().readText() }
    reader.start()
    val stderr = process.errorStream.bufferedReader().readText()
    reader.join()

    return ProcessResult(process.waitFor(), stdout, stderr)
}

private fun installInitScript(cache: Path): Path {
    val bytes = GradleModelLoader::class.java.getResourceAsStream(INIT_SCRIPT_RESOURCE)?.use { it.readBytes() }
        ?: throw ToolError("the kotachi distribution is incomplete: the Gradle init script is missing")
    val dir = cache.resolve("init").resolve(Version.current)
    val target = dir.resolve(INIT_SCRIPT_NAME)
    if (target.isRegularFile() && Files.readAllBytes(target).contentEquals(bytes)) {
        return target
    }

    Files.createDirectories(dir)
    val temp = Files.createTempFile(dir, INIT_SCRIPT_NAME, ".tmp")
    try {
        Files.write(temp, bytes)
        try {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING)
        }
    } finally {
        Files.deleteIfExists(temp)
    }

    return target
}

private fun prepareModelDir(cache: Path, buildRoot: Path): Path {
    val digest = MessageDigest.getInstance("SHA-256")
        .digest(buildRoot.toRealPath().toString().toByteArray(Charsets.UTF_8))
    val key = digest.joinToString("") { "%02x".format(it) }.take(MODEL_HASH_LENGTH)
    val modelDir = cache.resolve("models").resolve(key)
    Files.createDirectories(modelDir)
    @Suppress("ForbiddenMethodCall") // deleting every stale model file; order does not matter
    for (file in modelDir.listDirectoryEntries("*.json")) {
        Files.deleteIfExists(file)
    }

    return modelDir
}

private val TEST_SUPPORT_NAME = Regex(
    """(^|[-_.])(tests?|testing|test-?utils?|test-?support|test-?fixtures|test-?kit|testkit|""" +
        """integration-?tests?|e2e)$""",
    RegexOption.IGNORE_CASE,
)
