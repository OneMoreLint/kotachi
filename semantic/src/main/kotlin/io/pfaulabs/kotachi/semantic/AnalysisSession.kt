package io.pfaulabs.kotachi.semantic

import com.intellij.openapi.Disposable
import com.intellij.psi.PsiFile
import org.jetbrains.kotlin.analysis.api.platform.projectStructure.KotlinCompilerPluginsProvider
import org.jetbrains.kotlin.analysis.api.projectStructure.KaLibraryModule
import org.jetbrains.kotlin.analysis.api.projectStructure.KaSourceModule
import org.jetbrains.kotlin.analysis.api.standalone.base.declarations.KotlinStandaloneFirCompilerPluginsProvider
import org.jetbrains.kotlin.analysis.api.standalone.buildStandaloneAnalysisAPISession
import org.jetbrains.kotlin.analysis.project.structure.builder.KtSourceModuleBuilder
import org.jetbrains.kotlin.analysis.project.structure.builder.buildKtLibraryModule
import org.jetbrains.kotlin.analysis.project.structure.builder.buildKtSdkModule
import org.jetbrains.kotlin.analysis.project.structure.builder.buildKtSourceModule
import org.jetbrains.kotlin.cli.common.arguments.K2JVMCompilerArguments
import org.jetbrains.kotlin.cli.common.arguments.parseCommandLineArguments
import org.jetbrains.kotlin.cli.common.diagnosticsCollector
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.cli.common.setupLanguageVersionSettings
import org.jetbrains.kotlin.cli.extensionsStorage
import org.jetbrains.kotlin.compiler.plugin.CommandLineProcessor
import org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar
import org.jetbrains.kotlin.config.AnalysisFlags
import org.jetbrains.kotlin.config.ApiVersion
import org.jetbrains.kotlin.config.CommonConfigurationKeys
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.config.JvmTarget
import org.jetbrains.kotlin.config.LanguageVersion
import org.jetbrains.kotlin.config.LanguageVersionSettings
import org.jetbrains.kotlin.config.LanguageVersionSettingsImpl
import org.jetbrains.kotlin.config.languageVersionSettings
import org.jetbrains.kotlin.diagnostics.impl.DiagnosticsCollectorImpl
import org.jetbrains.kotlin.platform.jvm.JvmPlatforms
import org.jetbrains.kotlin.psi.KtFile
import java.nio.file.Files
import java.nio.file.Path
import java.util.TreeMap
import java.util.TreeSet
import kotlin.io.path.extension
import kotlin.io.path.isDirectory

/** A compiler plugin kotachi ships (at its own Kotlin version) and loads when a build applies it. */
private class CompilerPlugin(val registrar: String, val commandLineProcessor: String)

/** Compiler plugins kotachi can load, by the plugin id the Kotlin Gradle plugin reports. */
private val COMPILER_PLUGINS = mapOf(
    "org.jetbrains.kotlinx.serialization" to
        CompilerPlugin(
            "org.jetbrains.kotlinx.serialization.compiler.extensions.SerializationComponentRegistrar",
            "org.jetbrains.kotlinx.serialization.compiler.extensions.SerializationPluginOptions",
        ),
    "org.jetbrains.kotlin.allopen" to
        CompilerPlugin(
            "org.jetbrains.kotlin.allopen.AllOpenComponentRegistrar",
            "org.jetbrains.kotlin.allopen.AllOpenCommandLineProcessor",
        ),
    "org.jetbrains.kotlin.noarg" to
        CompilerPlugin(
            "org.jetbrains.kotlin.noarg.NoArgComponentRegistrar",
            "org.jetbrains.kotlin.noarg.NoArgCommandLineProcessor",
        ),
    "org.jetbrains.kotlin.samWithReceiver" to
        CompilerPlugin(
            "org.jetbrains.kotlin.samWithReceiver.SamWithReceiverComponentRegistrar",
            "org.jetbrains.kotlin.samWithReceiver.SamWithReceiverCommandLineProcessor",
        ),
    "org.jetbrains.kotlin.assignment" to
        CompilerPlugin(
            "org.jetbrains.kotlin.assignment.plugin.AssignmentComponentRegistrar",
            "org.jetbrains.kotlin.assignment.plugin.AssignmentCommandLineProcessor",
        ),
    "org.jetbrains.kotlin.lombok" to
        CompilerPlugin(
            "org.jetbrains.kotlin.lombok.LombokComponentRegistrar",
            "org.jetbrains.kotlin.lombok.LombokCommandLineProcessor",
        ),
    "org.jetbrains.kotlin.parcelize" to
        CompilerPlugin(
            "org.jetbrains.kotlin.parcelize.ParcelizeComponentRegistrar",
            "org.jetbrains.kotlin.parcelize.ParcelizeCommandLineProcessor",
        ),
)

/** Separates a unit's id from the level of the module that holds a level of its common source sets. */
private const val COMMON_SEPARATOR = "#common"

/** Top-level packages of the platform, whose classes a source set may only stand in for. */
private val PLATFORM_PACKAGES = listOf("android", "java", "javax")

/** Versions come from the model's own fields (clamped to the frontend's range), not from free arguments. */
private val VERSION_FLAGS = listOf("-language-version", "-api-version")

/** Extracts `major.minor` from a full Kotlin version string such as `2.1.20`. */
private val KOTLIN_MINOR_VERSION = Regex("""^(\d+\.\d+)""")

/** Compiler plugins that do not change what code resolves to, so analysis is exact without them. */
private val RESOLUTION_NEUTRAL_PLUGINS = setOf(
    "org.jetbrains.kotlin.powerassert",
    "kotlin.power-assert",
    // Compose checks and lowers composable calls; what they resolve to is the same without it.
    "androidx.compose.compiler.plugins.kotlin",
)

private class LibraryGroup(val target: JvmTarget, val index: Int, val jars: Set<String>, val unitIds: Set<String>)

/** Configures and builds one standalone Analysis API session for a [ProjectModel]. */
internal class AnalysisSessionBuilder(
    private val root: Path,
    private val model: ProjectModel,
    private val jdkHome: Path,
) {
    fun build(
        disposable: Disposable,
        orderedUnits: List<UnitModel>,
        pluginNotes: MutableList<String>,
        unitNotesByUnit: MutableMap<String, List<String>>,
    ) = buildStandaloneAnalysisAPISession(disposable) {
        registerProjectService(
            KotlinCompilerPluginsProvider::class.java,
            KotlinStandaloneFirCompilerPluginsProvider(pluginConfiguration(pluginNotes)),
        )
        buildKtModuleProvider {
            val defaultPlatform = JvmPlatforms.defaultJvmPlatform
            platform = defaultPlatform
            val jdk = buildKtSdkModule {
                addBinaryRootsFromJdkHome(jdkHome, isJre = false)
                platform = defaultPlatform
                libraryName = "jdk"
            }
            // Each unit's modules: its own, and for a multiplatform compilation the common one it refines.
            val modules = TreeMap<String, List<KaSourceModule>>()
            val libraryModulesByUnit = mapLibraryModules(orderedUnits) { group ->
                buildKtLibraryModule {
                    group.jars.forEach { addBinaryRoot(Path.of(it)) }
                    platform = JvmPlatforms.jvmPlatformByTargetVersion(group.target)
                    libraryName = "classpath-${group.target.description}-${group.index}"
                }
            }

            for (unit in orderedUnits) {
                val unitPlatform = JvmPlatforms.jvmPlatformByTargetVersion(jvmTarget(unit))
                val unitNotes = ArrayList<String>()
                val settings = languageSettings(unit, unitNotes)
                unitNotesByUnit[unit.id] = unitNotes.distinct()
                val unitLibraries = libraryModulesByUnit[unit.id].orEmpty()
                val regularDeps = (unit.dependencies + unit.friends).toSortedSet()
                val friendDeps = unit.friends.sorted()

                fun KtSourceModuleBuilder.configure(name: String) {
                    platform = unitPlatform
                    moduleName = name
                    languageVersionSettings = settings
                    addRegularDependency(jdk)
                    unitLibraries.forEach(::addRegularDependency)
                    regularDeps.flatMap { modules[it].orEmpty() }.forEach(::addRegularDependency)
                    friendDeps.flatMap { modules[it].orEmpty() }.forEach(::addFriendDependency)
                }

                // Multiplatform: the common source sets the compilation refines, level by level, with their
                // `expect`s; each level refines the ones before it.
                val levels = commonLevels(unit)
                val common = ArrayList<KaSourceModule>()
                for ((index, level) in levels.withIndex()) {
                    common += buildKtSourceModule {
                        level.forEach(::addSourceRoot)
                        configure("${unit.id}$COMMON_SEPARATOR$index")
                        common.forEach(::addDependsOnDependency)
                    }
                }

                val commonRoots = levels.flatten().toSet()
                val module = buildKtSourceModule {
                    sourceRoots(unit).filterNot { it in commonRoots }.forEach(::addSourceRoot)
                    configure(unit.id)
                    common.forEach(::addDependsOnDependency)
                }
                modules[unit.id] = listOf(module) + common
                modules.getValue(unit.id).forEach(::addModule)
            }
        }
    }

    /**
     * One plugin configuration for the whole session (the standalone API takes one): every
     * applied plugin, with the options of every unit, read by the plugin's own command line
     * processor as the compiler would.
     */
    private fun pluginConfiguration(notes: MutableList<String>): CompilerConfiguration {
        val configuration = CompilerConfiguration()
        configuration.extensionsStorage = CompilerPluginRegistrar.ExtensionStorage()
        configuration.put(CommonConfigurationKeys.MESSAGE_COLLECTOR_KEY, MessageCollector.NONE)
        val sortedUnits = model.units.sortedBy { it.id }
        val wanted = sortedUnits.flatMap { it.compilerPlugins }.toSortedSet()
        val options = sortedUnits.flatMap { it.compilerPluginOptions }.distinct()
        val registrars = ArrayList<CompilerPluginRegistrar>()
        for (id in wanted) {
            val plugin = COMPILER_PLUGINS[id] ?: continue
            val processor = Class.forName(plugin.commandLineProcessor)
                .getDeclaredConstructor()
                .newInstance() as CommandLineProcessor
            for (option in options) {
                if (!option.startsWith("$id:")) {
                    continue
                }

                val (name, value) = option.removePrefix("$id:").split('=', limit = 2).let {
                    it[0] to it.getOrElse(1) { "" }
                }
                val cliOption = processor.pluginOptions.firstOrNull { it.optionName == name }
                if (cliOption == null) {
                    notes += "compiler plugin $id: kotachi does not know option $name; it is ignored"
                    continue
                }

                try {
                    processor.processOption(cliOption, value, configuration)
                } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                    notes += "compiler plugin $id: option $name=$value was rejected (${e.message})"
                }
            }

            registrars +=
                Class.forName(plugin.registrar).getDeclaredConstructor().newInstance() as CompilerPluginRegistrar
        }

        configuration.addAll(CompilerPluginRegistrar.COMPILER_PLUGIN_REGISTRARS, registrars)
        return configuration
    }

    private fun commonLevels(unit: UnitModel): List<List<Path>> = unit.commonRoots.map { level ->
        level.map { root.resolve(it).normalize() }.filter { it.isDirectory() }
    }.filter { it.isNotEmpty() }

    /**
     * The unit's source directories. A directory holding Java stand-ins for platform classes
     * (`src/test/java/android/util/Log.java`, for JVM unit tests of Android code) is given file by
     * file without them: the frontend lets a source class shadow the binary one in every module,
     * so `android.util.Log` would stop resolving in production code too. The real class is on
     * the classpath anyway.
     */
    private fun sourceRoots(unit: UnitModel): List<Path> = (unit.kotlinRoots + unit.javaRoots + unit.generatedRoots)
        .toSortedSet()
        .map { root.resolve(it).normalize() }
        .filter { it.isDirectory() }
        .flatMap { dir ->
            if (PLATFORM_PACKAGES.none { dir.resolve(it).isDirectory() }) {
                listOf(dir)
            } else {
                walkSorted(dir).filter { file ->
                    (file.extension == "kt" || file.extension == "java") &&
                        PLATFORM_PACKAGES.none { file.startsWith(dir.resolve(it)) }
                }
            }
        }

    /**
     * The unit's language settings, read the way the compiler reads them: kotachi feeds the
     * compile task's free arguments, opt-ins and versions to the compiler's own argument
     * parser, so `-opt-in`, `-Xcontext-parameters`, `-XXLanguage:` and friends all apply.
     */
    private fun languageSettings(unit: UnitModel, notes: MutableList<String>): LanguageVersionSettings {
        // Unset versions default to the project's Kotlin, as in its own compiler.
        val projectDefault = model.kotlinVersion?.let { KOTLIN_MINOR_VERSION.find(it)?.value }
        val language = clampLanguageVersion(unit.id, unit.languageVersion ?: projectDefault, notes)
        val api = clampLanguageVersion(unit.id, unit.apiVersion ?: unit.languageVersion ?: projectDefault, notes)
            .coerceAtMost(language)
        val passThrough =
            unit.freeCompilerArgs.filterNot { arg -> VERSION_FLAGS.any { arg == it || arg.startsWith("$it=") } }
        val arguments = K2JVMCompilerArguments().also { args ->
            parseCommandLineArguments(passThrough + unit.optIns.map { "-opt-in=$it" }, args)
            args.languageVersion = language.versionString
            args.apiVersion = api.versionString
        }

        return try {
            val configuration = CompilerConfiguration()
            configuration.put(CommonConfigurationKeys.MESSAGE_COLLECTOR_KEY, MessageCollector.NONE)
            val diagnostics = DiagnosticsCollectorImpl()
            configuration.diagnosticsCollector = diagnostics
            configuration.setupLanguageVersionSettings(arguments)
            for (diagnostic in diagnostics.diagnostics.map { it.factoryName }.distinct().sorted()) {
                notes += "${unit.id}: the compiler arguments produce $diagnostic"
            }

            configuration.languageVersionSettings
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            notes += "${unit.id}: kotachi could not read the compiler arguments (${e.message}); " +
                "analyzed with default settings"
            LanguageVersionSettingsImpl(
                language,
                ApiVersion.createByLanguageVersion(api),
                mapOf(AnalysisFlags.optIn to unit.optIns.sorted()),
                emptyMap(),
            )
        }
    }

    private fun clampLanguageVersion(unitId: String, requested: String?, notes: MutableList<String>): LanguageVersion {
        val parsed = requested?.let { LanguageVersion.fromVersionString(it) } ?: return LanguageVersion.LATEST_STABLE
        return when {
            parsed < LanguageVersion.FIRST_SUPPORTED -> {
                notes += "$unitId: language version $requested is older than kotachi's frontend supports; " +
                    "analyzed as ${LanguageVersion.FIRST_SUPPORTED.versionString}"
                LanguageVersion.FIRST_SUPPORTED
            }

            parsed > LanguageVersion.LATEST_STABLE -> {
                notes += "$unitId: language version $requested is newer than kotachi's frontend " +
                    "(${LanguageVersion.LATEST_STABLE.versionString}); " +
                    "analyzed as ${LanguageVersion.LATEST_STABLE.versionString}"
                LanguageVersion.LATEST_STABLE
            }

            else -> parsed
        }
    }
}

internal fun collectFilesByUnit(
    root: Path,
    modulesWithFiles: Map<KaSourceModule, List<PsiFile>>,
): Map<String, List<KtFile>> {
    val filesByUnit = TreeMap<String, ArrayList<Pair<KtFile, String>>>()
    val claimed = TreeSet<String>()
    val sortedModules = modulesWithFiles.entries.sortedBy { it.key.name }
    for ((module, psiFiles) in sortedModules) {
        val unit = module.name.substringBefore(COMMON_SEPARATOR)
        val unitFiles = filesByUnit.getOrPut(unit) { ArrayList() }
        val moduleFiles = psiFiles
            .filterIsInstance<KtFile>()
            .map { it to relativePath(root, it) }
            .sortedBy { it.second }
        for (entry in moduleFiles) {
            if (claimed.add(entry.second)) {
                unitFiles += entry
            }
        }
    }

    return filesByUnit.mapValuesTo(TreeMap()) { (_, entries) ->
        entries.sortedBy { it.second }.map { it.first }
    }
}

internal fun unsupportedPluginNotes(model: ProjectModel): List<String> {
    val unsupported = model.units
        .flatMap { it.compilerPlugins }
        .filter { it !in COMPILER_PLUGINS && it !in RESOLUTION_NEUTRAL_PLUGINS }
        .toSortedSet()
    if (unsupported.isEmpty()) {
        return emptyList()
    }

    return listOf(
        "the build applies compiler plugins kotachi cannot load: ${unsupported.joinToString(", ")}; " +
            "code that depends on them may not resolve",
    )
}

private fun jvmTarget(unit: UnitModel): JvmTarget =
    unit.jvmTarget?.let { JvmTarget.fromString(it) } ?: JvmTarget.DEFAULT

/**
 * Partitions classpath jars into exact `(jvmTarget, usingUnits)` equivalence classes so each
 * `(jvmTarget, jar)` binary root is indexed once across the session.
 */
private fun partitionLibraries(orderedUnits: List<UnitModel>): List<LibraryGroup> {
    val usersByTargetAndJar = TreeMap<JvmTarget, TreeMap<String, TreeSet<String>>>(compareBy { it.description })
    for (unit in orderedUnits) {
        val jarMap = usersByTargetAndJar.getOrPut(jvmTarget(unit)) { TreeMap() }
        for (jar in unit.classpath) {
            jarMap.getOrPut(jar) { TreeSet() }.add(unit.id)
        }
    }

    val result = ArrayList<LibraryGroup>()
    for ((target, jarMap) in usersByTargetAndJar) {
        val groups = TreeMap<String, Pair<TreeSet<String>, TreeSet<String>>>()
        for ((jar, unitIds) in jarMap) {
            if (!Files.exists(Path.of(jar))) {
                continue
            }

            val groupKey = unitIds.joinToString("\u0000")
            groups.getOrPut(groupKey) { TreeSet<String>() to unitIds }.first.add(jar)
        }

        for ((index, entry) in groups.values.withIndex()) {
            result += LibraryGroup(target, index, entry.first, entry.second)
        }
    }

    return result
}

private fun mapLibraryModules(
    orderedUnits: List<UnitModel>,
    build: (LibraryGroup) -> KaLibraryModule,
): Map<String, List<KaLibraryModule>> {
    val modulesByUnit = TreeMap<String, MutableList<KaLibraryModule>>()
    for (group in partitionLibraries(orderedUnits)) {
        val library = build(group)
        for (unitId in group.unitIds) {
            modulesByUnit.getOrPut(unitId) { ArrayList() }.add(library)
        }
    }

    return modulesByUnit
}
