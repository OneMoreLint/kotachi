package io.github.onemorelint.kotachi.semantic

import com.intellij.openapi.Disposable
import com.intellij.openapi.util.Disposer
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiNameIdentifierOwner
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
import java.io.File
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
class Extractor(private val model: ProjectModel, private val jdkHome: Path) {
    private val root: Path = Path.of(model.root)
    private val unitById = model.units.associateBy { it.id }

    fun extract(): ExtractionResult {
        val notes = ArrayList<String>()
        val unsupported = model.units
            .flatMap { it.compilerPlugins }
            .filter { it !in COMPILER_PLUGINS && it !in RESOLUTION_NEUTRAL_PLUGINS }
            .toSortedSet()
        if (unsupported.isNotEmpty()) {
            notes += "the build applies compiler plugins kotachi cannot load: ${unsupported.joinToString(", ")}; " +
                "code that depends on them may not resolve"
        }

        val disposable = Disposer.newDisposable("kotachi")
        try {
            val session = buildSession(disposable, notes)
            val filesByUnit = collectFilesByUnit(session.modulesWithFiles)
            return FileWalker(root, model, unitById, filesByUnit, notes).run()
        } finally {
            Disposer.dispose(disposable)
        }
    }

    /** Compiles the program and reports its errors and [NULL_WARNINGS], extracting no facts. */
    fun diagnose(): Diagnosis {
        val disposable = Disposer.newDisposable("kotachi")
        try {
            val session = buildSession(disposable, ArrayList())
            val filesByUnit = collectFilesByUnit(session.modulesWithFiles)
            return FileWalker(root, model, unitById, filesByUnit, ArrayList()).diagnose()
        } finally {
            Disposer.dispose(disposable)
        }
    }

    private fun buildSession(disposable: Disposable, notes: MutableList<String>) =
        buildStandaloneAnalysisAPISession(disposable) {
            registerProjectService(
                KotlinCompilerPluginsProvider::class.java,
                KotlinStandaloneFirCompilerPluginsProvider(pluginConfiguration(notes)),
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
                val libraries = TreeMap<String, KaLibraryModule>()
                for (unit in dependencyOrder()) {
                    val target = jvmTarget(unit)
                    val unitPlatform = JvmPlatforms.jvmPlatformByTargetVersion(target)
                    val classpath = unit.classpath.filter { Files.exists(Path.of(it)) }.sorted()
                    val cacheKey = "${target.description}|${classpath.joinToString(File.pathSeparator)}"
                    val library = libraries.getOrPut(cacheKey) {
                        buildKtLibraryModule {
                            classpath.forEach { addBinaryRoot(Path.of(it)) }
                            platform = unitPlatform
                            libraryName = "classpath of ${unit.id}"
                        }
                    }

                    fun KtSourceModuleBuilder.configure(name: String) {
                        platform = unitPlatform
                        moduleName = name
                        languageVersionSettings = languageSettings(unit, notes)
                        addRegularDependency(jdk)
                        addRegularDependency(library)
                        for (dep in (unit.dependencies + unit.friends).toSortedSet()) {
                            modules[dep].orEmpty().forEach { addRegularDependency(it) }
                        }

                        for (friend in unit.friends.sorted()) {
                            modules[friend].orEmpty().forEach { addFriendDependency(it) }
                        }
                    }

                    // Multiplatform: the common source sets the compilation refines, level by level, with their
                    // `expect`s; each level refines the ones before it.
                    val levels = unit.commonRoots.map { level ->
                        level.map { root.resolve(it).normalize() }.filter { it.isDirectory() }
                    }.filter { it.isNotEmpty() }
                    val common = ArrayList<KaSourceModule>()
                    for ((index, level) in levels.withIndex()) {
                        common += buildKtSourceModule {
                            level.forEach { addSourceRoot(it) }
                            configure("${unit.id}$COMMON_SEPARATOR$index")
                            common.forEach { addDependsOnDependency(it) }
                        }
                    }
                    val commonRoots = levels.flatten().toSet()
                    val module = buildKtSourceModule {
                        sourceRoots(unit).filter { it !in commonRoots }.forEach { addSourceRoot(it) }
                        configure(unit.id)
                        common.forEach { addDependsOnDependency(it) }
                    }
                    modules[unit.id] = listOf(module) + common
                    modules.getValue(unit.id).forEach { addModule(it) }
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

    private fun jvmTarget(unit: UnitModel): JvmTarget =
        unit.jvmTarget?.let { JvmTarget.fromString(it) } ?: JvmTarget.DEFAULT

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

/** Walks every Kotlin file twice: declarations first (so every key is known), then references. */
internal class FileWalker(
    private val root: Path,
    private val model: ProjectModel,
    val unitById: Map<String, UnitModel>,
    private val filesByUnit: Map<String, List<KtFile>>,
    private val notes: MutableList<String>,
) {
    val keyByPsi = IdentityHashMap<PsiElement, String>() // determinism: lookup only, never iterated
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

    fun run(): ExtractionResult {
        for ((unitId, files) in filesByUnit) {
            files.forEach { unitOfFile[it] = unitId }
        }

        val (errors, warnings, neutralErrors) = collectDiagnostics()
        if (errors.isNotEmpty()) {
            return ExtractionResult.Failed(errors.sortedBy { it.pos }, notes.distinct())
        }

        if (neutralErrors > 0) {
            notes += "ignored $neutralErrors compiler errors that do not change what code resolves to " +
                "(opt-in, explicit API, deprecation level ERROR)"
        }

        val declarationPass = DeclarationPass(this, DirectiveReader(this))
        for (file in allFiles()) {
            inSession(file) { with(declarationPass) { declarations(file) } }
        }

        val referencePass = ReferencePass(this, FrameBuilder(this))
        for (file in allFiles()) {
            inSession(file) { with(referencePass) { references(file) } }
        }

        val units = model.units.sortedBy { it.id }.map {
            val libraries = it.classpath.map { path -> path.substringAfterLast('/').substringAfterLast('\\') }
            UnitFacts(
                it.id,
                it.projectPath,
                it.sourceSet,
                it.isTest,
                it.isLibrary,
                it.mainClasses.sorted(),
                libraries.sorted(),
            )
        }
        val facts = ProgramFacts(
            formatVersion = FACTS_FORMAT_VERSION,
            units = units,
            files = fileFacts.values.toList(),
            decls = decls.values.toList(),
            refs = refs.toList(),
            suppressions = suppressions.values.toList(),
            javaIdentifiers = scanJavaIdentifiers(root, model.units),
            resourceNames = scanResourceNames(root, model.units, stringNames),
            stubs = stubs.values.toList(),
        )

        return ExtractionResult.Ok(facts, notes.distinct(), warnings)
    }

    fun diagnose(): Diagnosis {
        for ((unitId, files) in filesByUnit) {
            files.forEach { unitOfFile[it] = unitId }
        }

        val (errors, warnings) = collectDiagnostics()
        return Diagnosis(errors.sortedBy { it.pos }, warnings)
    }

    private data class Diagnostics(val errors: List<CompilerError>, val warnings: List<NullWarning>, val neutral: Int)

    private fun collectDiagnostics(): Diagnostics {
        val errors = ArrayList<CompilerError>()
        val warnings = ArrayList<NullWarning>()
        var neutralErrors = 0
        for (file in allFiles()) {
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
        }

        return Diagnostics(errors, warnings.sortedWith(compareBy({ it.pos }, { it.factory })), neutralErrors)
    }

    private fun allFiles(): List<KtFile> = filesByUnit.values.flatten()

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
