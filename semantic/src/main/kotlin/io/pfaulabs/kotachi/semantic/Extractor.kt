package io.pfaulabs.kotachi.semantic

import com.intellij.openapi.Disposable
import com.intellij.openapi.util.Disposer
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiNameIdentifierOwner
import io.pfaulabs.deslop.jvm.model.SemanticModels
import kotlinx.serialization.Serializable
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.components.KaDiagnosticCheckerFilter
import org.jetbrains.kotlin.analysis.api.diagnostics.KaSeverity
import org.jetbrains.kotlin.analysis.api.platform.projectStructure.KotlinCompilerPluginsProvider
import org.jetbrains.kotlin.analysis.api.projectStructure.KaLibraryModule
import org.jetbrains.kotlin.analysis.api.projectStructure.KaSourceModule
import org.jetbrains.kotlin.analysis.api.renderer.types.impl.KaTypeRendererForSource
import org.jetbrains.kotlin.analysis.api.session.analyze
import org.jetbrains.kotlin.analysis.api.standalone.base.declarations.KotlinStandaloneFirCompilerPluginsProvider
import org.jetbrains.kotlin.analysis.api.standalone.buildStandaloneAnalysisAPISession
import org.jetbrains.kotlin.analysis.api.types.KaType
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
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.types.Variance
import java.nio.file.Files
import java.nio.file.Path
import java.util.IdentityHashMap
import java.util.TreeMap
import java.util.TreeSet
import kotlin.io.path.extension
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.isDirectory

/** Runs [action] with the Analysis API session that [file] is analyzed in. */
internal fun <R> inSession(file: KtFile, action: KaSession.() -> R): R =
    analyze(file) { contextOf<KaSession>().action() }

/** A compiler error that makes the facts incomplete. */
data class CompilerError(val pos: Pos, val message: String)

/**
 * A warning that code handles null where the type rules it out; [factory] is the compiler's name for it.
 * [guard] is set for `x == null` as the whole condition of an `if` without `else` that is a statement of its
 * own: the `if` that can never run its branch.
 */
@Serializable
data class NullWarning(val pos: Pos, val factory: String, val guard: Pos? = null)

/** What the compiler says about the program, without its facts. */
data class Diagnosis(val errors: List<CompilerError>, val warnings: List<NullWarning>)

/** Compiler warnings about null handling that a type rules out, by the compiler's name. */
val NULL_WARNINGS: Set<String> = setOf(
    "UNNECESSARY_SAFE_CALL",
    "UNNECESSARY_NOT_NULL_ASSERTION",
    "USELESS_ELVIS",
    "USELESS_ELVIS_RIGHT_IS_NULL",
    "SENSELESS_COMPARISON",
    "SENSELESS_NULL_IN_WHEN",
)

sealed interface ExtractionResult {
    data class Ok(val facts: ProgramFacts, val notes: List<String>, val warnings: List<NullWarning> = emptyList()) :
        ExtractionResult

    /** The project does not compile under kotachi's frontend; no facts are produced. */
    data class Failed(val errors: List<CompilerError>, val notes: List<String>) : ExtractionResult
}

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

/** Compiler plugins that do not change what code resolves to, so analysis is exact without them. */
private val RESOLUTION_NEUTRAL_PLUGINS = setOf(
    "org.jetbrains.kotlin.powerassert",
    "kotlin.power-assert",
    // Compose checks and lowers composable calls; what they resolve to is the same without it.
    "androidx.compose.compiler.plugins.kotlin",
)

/**
 * Builds one Analysis API session over every unit of [ProjectModel] and extracts [ProgramFacts].
 *
 * The only place in kotachi that talks to the Kotlin compiler.
 */
class Extractor(
    private val model: ProjectModel,
    private val jdkHome: Path,
    private val cacheDir: Path? = defaultCacheDir(),
    private val semanticModels: SemanticModels = SemanticModels.EMPTY,
) {
    private val root: Path = Path.of(model.root)
    private val unitById = model.units.associateBy { it.id }

    fun extract(): ExtractionResult {
        val unsupportedNotes = unsupportedPluginNotes(model)
        val orderedUnits = dependencyOrder()
        val cache = cacheDir?.let { UnitCache(it, root) }
        val fingerprints = if (cache != null) {
            UnitFingerprinter(root, model, jdkHome, semanticModels.fingerprint()).compute(orderedUnits)
        } else {
            emptyMap()
        }
        val cleanUnits = TreeMap<String, CachedUnit>()
        val dirtyUnits = TreeSet<String>()
        for (unit in orderedUnits) {
            val cached = cache?.read(unit.id, fingerprints.getValue(unit.id))
            if (cached != null) {
                cleanUnits[unit.id] = cached
            } else {
                dirtyUnits += unit.id
            }
        }

        if (dirtyUnits.isEmpty()) {
            return mergeCachedUnits(model, orderedUnits, cleanUnits, unsupportedNotes)
        }

        val plan = CachePlan(cleanUnits, dirtyUnits, fingerprints, cache)
        return withWalker(orderedUnits, unsupportedNotes) { walker, sessionNotes ->
            walker.run(orderedUnits, plan, sessionNotes)
        }
    }

    /** Compiles the program (or only [onlyUnits] when given) and reports its errors and [NULL_WARNINGS]. */
    fun diagnose(onlyUnits: Set<String>? = null): Diagnosis {
        if (onlyUnits != null && onlyUnits.isEmpty()) {
            return Diagnosis(emptyList(), emptyList())
        }

        return withWalker(dependencyOrder(), emptyList()) { walker, _ -> walker.diagnose(onlyUnits) }
    }

    private fun <R> withWalker(
        orderedUnits: List<UnitModel>,
        unsupportedNotes: List<String>,
        action: (FileWalker, SessionNotes) -> R,
    ): R {
        val disposable = Disposer.newDisposable("kotachi")
        try {
            val pluginNotes = ArrayList<String>()
            val unitNotesByUnit = TreeMap<String, List<String>>()
            val session = buildSession(disposable, orderedUnits, pluginNotes, unitNotesByUnit)
            val filesByUnit = collectFilesByUnit(session.modulesWithFiles)
            val notes = SessionNotes(unsupportedNotes, pluginNotes.distinct(), unitNotesByUnit)
            return action(FileWalker(root, model, unitById, filesByUnit, semanticModels), notes)
        } finally {
            Disposer.dispose(disposable)
        }
    }

    private fun buildSession(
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

    private fun collectFilesByUnit(modulesWithFiles: Map<KaSourceModule, List<PsiFile>>): Map<String, List<KtFile>> {
        val filesByUnit = TreeMap<String, List<KtFile>>()
        val claimed = TreeSet<String>()
        for ((module, psiFiles) in modulesWithFiles) {
            val files = psiFiles
                .filterIsInstance<KtFile>()
                .filter { claimed.add(relPath(root, it)) }
                .sortedBy { relPath(root, it) }
            val unit = module.name.substringBefore(COMMON_SEPARATOR)
            filesByUnit[unit] = (filesByUnit[unit].orEmpty() + files).sortedBy { relPath(root, it) }
        }

        return filesByUnit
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
        val wanted = model.units.flatMap { it.compilerPlugins }.toSortedSet()
        val options = model.units.flatMap { it.compilerPluginOptions }.distinct()
        val registrars = ArrayList<CompilerPluginRegistrar>()
        for (id in wanted) {
            val plugin = COMPILER_PLUGINS[id] ?: continue
            val processorClass = Class.forName(plugin.commandLineProcessor)
            val processor = processorClass.getDeclaredConstructor().newInstance() as CommandLineProcessor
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

                runCatching { processor.processOption(cliOption, value, configuration) }
                    .onFailure { notes += "compiler plugin $id: option $name=$value was rejected (${it.message})" }
            }

            registrars +=
                Class.forName(plugin.registrar).getDeclaredConstructor().newInstance() as CompilerPluginRegistrar
        }

        configuration.addAll(CompilerPluginRegistrar.COMPILER_PLUGIN_REGISTRARS, registrars)
        return configuration
    }

    /** Units sorted so that every unit comes after the units it depends on; ties by id. */
    private fun dependencyOrder(): List<UnitModel> {
        val done = LinkedHashMap<String, UnitModel>()

        fun visit(unit: UnitModel, stack: MutableSet<String>) {
            if (unit.id in done || !stack.add(unit.id)) {
                return
            }

            for (dep in (unit.dependencies + unit.friends).sorted()) {
                unitById[dep]?.let { visit(it, stack) }
            }

            stack.remove(unit.id)
            done[unit.id] = unit
        }

        model.units.sortedBy { it.id }.forEach { visit(it, LinkedHashSet()) }
        return done.values.toList()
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
        fun clamp(requested: String?): LanguageVersion {
            val parsed =
                requested?.let { LanguageVersion.fromVersionString(it) } ?: return LanguageVersion.LATEST_STABLE
            return when {
                parsed < LanguageVersion.FIRST_SUPPORTED -> {
                    notes += "${unit.id}: language version $requested is older than kotachi's frontend supports; " +
                        "analyzed as ${LanguageVersion.FIRST_SUPPORTED.versionString}"
                    LanguageVersion.FIRST_SUPPORTED
                }

                parsed > LanguageVersion.LATEST_STABLE -> {
                    notes += "${unit.id}: language version $requested is newer than kotachi's frontend " +
                        "(${LanguageVersion.LATEST_STABLE.versionString}); " +
                        "analyzed as ${LanguageVersion.LATEST_STABLE.versionString}"
                    LanguageVersion.LATEST_STABLE
                }

                else -> parsed
            }
        }

        // Unset versions default to the project's Kotlin, as in its own compiler.
        val projectDefault = model.kotlinVersion?.let { Regex("""^(\d+\.\d+)""").find(it)?.value }
        val language = clamp(unit.languageVersion ?: projectDefault)
        val api = clamp(unit.apiVersion ?: unit.languageVersion ?: projectDefault).coerceAtMost(language)
        val passThrough =
            unit.freeCompilerArgs.filterNot { arg -> VERSION_FLAGS.any { arg == it || arg.startsWith("$it=") } }
        val arguments = K2JVMCompilerArguments().also { args ->
            parseCommandLineArguments(passThrough + unit.optIns.map { "-opt-in=$it" }, args)
            args.languageVersion = language.versionString
            args.apiVersion = api.versionString
        }
        return runCatching {
            val configuration = CompilerConfiguration()
            configuration.put(CommonConfigurationKeys.MESSAGE_COLLECTOR_KEY, MessageCollector.NONE)
            val diagnostics = DiagnosticsCollectorImpl()
            configuration.diagnosticsCollector = diagnostics
            configuration.setupLanguageVersionSettings(arguments)
            for (diagnostic in diagnostics.diagnostics.map { it.factoryName }.distinct().sorted()) {
                notes += "${unit.id}: the compiler arguments produce $diagnostic"
            }

            configuration.languageVersionSettings
        }.getOrElse {
            notes += "${unit.id}: kotachi could not read the compiler arguments (${it.message}); " +
                "analyzed with default settings"
            LanguageVersionSettingsImpl(
                language,
                ApiVersion.createByLanguageVersion(api),
                mapOf(AnalysisFlags.optIn to unit.optIns.sorted()),
                emptyMap(),
            )
        }
    }

    companion object {
        /** Versions come from the model's own fields (clamped to the frontend's range), not from free arguments. */
        private val VERSION_FLAGS = listOf("-language-version", "-api-version")

        fun computeLineStarts(text: String): IntArray {
            val starts = ArrayList<Int>()
            starts += 0
            text.forEachIndexed { index, c ->
                if (c == '\n') {
                    starts += index + 1
                }
            }

            return starts.toIntArray()
        }
    }
}

/**
 * Errors that do not make facts incomplete: the call or declaration still resolves.
 * They come from build settings kotachi does not mirror, and the build reports them anyway.
 */
private val RESOLUTION_NEUTRAL_ERRORS = setOf(
    "OPT_IN_USAGE_ERROR",
    "OPT_IN_OVERRIDE_ERROR",
    "OPT_IN_TO_INHERITANCE_ERROR",
    "OPT_IN_USAGE_FUTURE_ERROR",
    "NO_EXPLICIT_VISIBILITY_IN_API_MODE",
    "NO_EXPLICIT_RETURN_TYPE_IN_API_MODE",
    "DEPRECATION_ERROR",
    "TYPEALIAS_EXPANSION_DEPRECATION_ERROR",
    "VERSION_REQUIREMENT_DEPRECATION_ERROR",
)

private fun relPath(root: Path, file: KtFile): String {
    val path = Path.of(file.virtualFile.path)
    val shown = if (path.startsWith(root)) root.relativize(path) else path
    return shown.invariantSeparatorsPathString
}

private fun jvmTarget(unit: UnitModel): JvmTarget =
    unit.jvmTarget?.let { JvmTarget.fromString(it) } ?: JvmTarget.DEFAULT

private fun unsupportedPluginNotes(model: ProjectModel): List<String> {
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

private class LibraryGroup(val target: JvmTarget, val index: Int, val jars: Set<String>, val unitIds: Set<String>)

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

internal data class UnitDiagnostics(
    val errors: List<CompilerError>,
    val warningsByUnit: Map<String, List<NullWarning>>,
    val neutralByUnit: Map<String, Int>,
)

internal class CachePlan(
    val cleanUnits: Map<String, CachedUnit>,
    val dirtyUnits: Set<String>,
    val fingerprints: Map<String, String>,
    val cache: UnitCache?,
)

internal class SessionNotes(
    val unsupported: List<String>,
    val plugin: List<String>,
    val byUnit: Map<String, List<String>>,
) {
    fun all(orderedUnits: List<UnitModel>): List<String> {
        val combined = ArrayList<String>()
        combined += unsupported
        combined += plugin
        for (unit in orderedUnits) {
            combined += byUnit[unit.id].orEmpty()
        }

        return combined.distinct()
    }
}

/** Walks every Kotlin file twice: declarations first (so every key is known), then references. */
internal class FileWalker(
    val root: Path,
    private val model: ProjectModel,
    val unitById: Map<String, UnitModel>,
    private val filesByUnit: Map<String, List<KtFile>>,
    private val semanticModels: SemanticModels = SemanticModels.EMPTY,
) {
    val keyByPsi = IdentityHashMap<PsiElement, String>() // determinism: lookup only, never iterated
    val declsByFile = IdentityHashMap<KtFile, ArrayList<Pair<KtDeclaration, String>>>() // determinism: lookup only
    val unitOfFile = IdentityHashMap<KtFile, String>() // determinism: lookup only, never iterated
    private val lineStarts = IdentityHashMap<KtFile, IntArray>() // determinism: lookup only, never iterated
    val decls = TreeMap<String, Decl>()
    val refs = TreeSet<Ref>()
    val suppressions = TreeMap<String, Suppression>()
    val fileFacts = TreeMap<String, FileFacts>()
    val frameCache = IdentityHashMap<PsiElement, Frame>() // determinism: lookup only, never iterated
    val argumentCallCache = IdentityHashMap<KtElement, String>() // determinism: lookup only, never iterated
    val stringNames = TreeSet<String>()
    val stubs = TreeMap<String, Stub>()
    val stubReader = StubReader { pos(it) }
    private val directives = DirectiveReader(this)
    private val declarationPass = DeclarationPass(this, directives)
    private var dirtyUnits: Set<String> = emptySet()

    fun run(orderedUnits: List<UnitModel>, plan: CachePlan, sessionNotes: SessionNotes): ExtractionResult {
        filesByUnit.forEach { (unitId, files) -> files.forEach { unitOfFile[it] = unitId } }
        dirtyUnits = plan.dirtyUnits
        plan.cleanUnits.values.forEach { cached -> cached.decls.forEach { decls[it.key] = it } }

        val diagnostics = collectDiagnostics(dirtyUnits)
        if (diagnostics.errors.isNotEmpty()) {
            return ExtractionResult.Failed(diagnostics.errors.sortedBy { it.pos }, sessionNotes.all(orderedUnits))
        }

        val dirtyEntries = filesByUnit.filterKeys { it in dirtyUnits }
        dirtyEntries.values.flatten().forEach { file ->
            inSession(file) { with(declarationPass) { declarations(file) } }
        }

        val referencePass = ReferencePass(this, FrameBuilder(this), directives, SemanticCallClassifier(semanticModels))
        val stringNamesByUnit = TreeMap<String, TreeSet<String>>()
        for ((unitId, files) in dirtyEntries) {
            stringNames.clear()
            files.forEach { file -> inSession(file) { with(referencePass) { references(file) } } }
            stringNamesByUnit[unitId] = TreeSet(stringNames)
        }

        val allUnits = TreeMap(plan.cleanUnits)
        val built = buildDirtyUnits(this, plan, sessionNotes, stringNamesByUnit, diagnostics)
        built.forEach { cached ->
            plan.cache?.write(cached)
            allUnits[cached.unitId] = cached
        }

        return mergeCachedUnits(model, orderedUnits, allUnits, sessionNotes.unsupported)
    }

    /** Returns the declaration key for [psi], computing it lazily if [psi] lives in a clean (cached) unit. */
    fun keyOfPsi(session: KaSession, psi: PsiElement): String? {
        keyByPsi[psi]?.let { return it }
        if (psi !is KtDeclaration) {
            return null
        }

        val file = psi.containingFile as? KtFile ?: return null
        val unitId = unitOfFile[file] ?: return null
        if (unitId in dirtyUnits) {
            return null
        }

        val key = with(declarationPass) { session.keyOfCleanDeclaration(psi, unitId) } ?: return null
        keyByPsi[psi] = key
        return key
    }

    fun diagnose(onlyUnits: Set<String>? = null): Diagnosis {
        val diagnostics = collectDiagnostics(onlyUnits)
        val warnings = diagnostics.warningsByUnit.values.flatten().sortedWith(compareBy({ it.pos }, { it.factory }))
        return Diagnosis(diagnostics.errors.sortedBy { it.pos }, warnings)
    }

    private fun collectDiagnostics(onlyUnits: Set<String>?): UnitDiagnostics {
        val errors = ArrayList<CompilerError>()
        val warningsByUnit = TreeMap<String, List<NullWarning>>()
        val neutralByUnit = TreeMap<String, Int>()
        for ((unitId, files) in filesByUnit) {
            if (onlyUnits != null && unitId !in onlyUnits) {
                continue
            }

            val unitWarnings = ArrayList<NullWarning>()
            var neutralErrors = 0
            for (file in files) {
                neutralErrors += collectFileDiagnostics(file, errors, unitWarnings)
            }

            warningsByUnit[unitId] = unitWarnings.sortedWith(compareBy({ it.pos }, { it.factory }))
            neutralByUnit[unitId] = neutralErrors
        }

        return UnitDiagnostics(errors, warningsByUnit, neutralByUnit)
    }

    private fun collectFileDiagnostics(
        file: KtFile,
        errors: MutableList<CompilerError>,
        warnings: MutableList<NullWarning>,
    ): Int {
        var neutralErrors = 0
        inSession(file) {
            for (diagnostic in file.collectDiagnostics(KaDiagnosticCheckerFilter.ONLY_COMMON_CHECKERS)) {
                val range = diagnostic.textRanges.firstOrNull() ?: diagnostic.psi.textRange
                val at = pos(file, range.startOffset, range.endOffset)
                when {
                    diagnostic.severity != KaSeverity.ERROR -> if (diagnostic.factoryName in NULL_WARNINGS) {
                        val guard = deadGuard(diagnostic.psi)?.let { pos(it) }
                        warnings += NullWarning(at, diagnostic.factoryName, guard)
                    }

                    diagnostic.factoryName in RESOLUTION_NEUTRAL_ERRORS -> neutralErrors++

                    else -> errors += CompilerError(at, diagnostic.defaultMessage)
                }
            }
        }

        return neutralErrors
    }

    fun relPath(file: KtFile): String = relPath(root, file)

    fun lineStartsOf(file: KtFile): IntArray = lineStarts.getOrPut(file) { Extractor.computeLineStarts(file.text) }

    fun pos(file: KtFile, start: Int, end: Int): Pos {
        val starts = lineStartsOf(file)

        fun lineCol(offset: Int): Pair<Int, Int> {
            var index = starts.binarySearch(offset)
            if (index < 0) {
                index = -index - 2
            }

            return (index + 1) to (offset - starts[index] + 1)
        }

        val (line, col) = lineCol(start)
        val (endLine, endCol) = lineCol(end.coerceAtLeast(start))

        return Pos(relPath(file), line, col, endLine, endCol)
    }

    fun pos(element: PsiElement): Pos {
        val range = element.textRange
        return pos(element.containingFile as KtFile, range.startOffset, range.endOffset)
    }

    fun namePos(declaration: KtDeclaration): Pos {
        val anchor = (declaration as? PsiNameIdentifierOwner)?.nameIdentifier ?: declaration
        return pos(anchor)
    }

    fun KaSession.render(type: KaType): String =
        type.render(KaTypeRendererForSource.WITH_QUALIFIED_NAMES, Variance.INVARIANT)
}
