package io.pfaulabs.kotachi.semantic

import com.intellij.openapi.util.Disposer
import com.intellij.psi.PsiElement
import io.pfaulabs.deslop.jvm.model.SemanticModels
import kotlinx.serialization.Serializable
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.components.KaDiagnosticCheckerFilter
import org.jetbrains.kotlin.analysis.api.diagnostics.KaSeverity
import org.jetbrains.kotlin.analysis.api.renderer.types.impl.KaTypeRendererForSource
import org.jetbrains.kotlin.analysis.api.session.analyze
import org.jetbrains.kotlin.analysis.api.types.KaType
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.types.Variance
import java.nio.file.Path
import java.util.IdentityHashMap
import java.util.TreeMap
import java.util.TreeSet

/** Runs [action] with the Analysis API session that [file] is analyzed in. */
internal fun <R> inSession(file: KtFile, action: KaSession.() -> R): R =
    analyze(file) { contextOf<KaSession>().action() }

/** Renders [type] with qualified names and invariant variance for declaration keys and facts. */
internal fun KaSession.renderType(type: KaType): String =
    type.render(KaTypeRendererForSource.WITH_QUALIFIED_NAMES, Variance.INVARIANT)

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
val NULL_WARNINGS: Set<String> = NullWarnings.ALL

sealed interface ExtractionResult {
    data class Ok(val facts: ProgramFacts, val notes: List<String>, val warnings: List<NullWarning> = emptyList()) :
        ExtractionResult

    /** The project does not compile under kotachi's frontend; no facts are produced. */
    data class Failed(val errors: List<CompilerError>, val notes: List<String>) : ExtractionResult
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
    private val root: Path = Path.of(model.root).normalize()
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
            val sessionBuilder = AnalysisSessionBuilder(root, model, jdkHome)
            val session = sessionBuilder.build(disposable, orderedUnits, pluginNotes, unitNotesByUnit)
            val filesByUnit = collectFilesByUnit(root, session.modulesWithFiles)
            val sourceIndex = SourceIndex(root, filesByUnit)
            val notes = SessionNotes(unsupportedNotes, pluginNotes.distinct(), unitNotesByUnit)
            return action(FileWalker(sourceIndex, model, unitById, filesByUnit, semanticModels), notes)
        } finally {
            Disposer.dispose(disposable)
        }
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

    companion object {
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
    val sourceIndex: SourceIndex,
    private val model: ProjectModel,
    val unitById: Map<String, UnitModel>,
    private val filesByUnit: Map<String, List<KtFile>>,
    private val semanticModels: SemanticModels = SemanticModels.EMPTY,
) {
    val keyByPsi = IdentityHashMap<PsiElement, String>() // determinism: lookup only, never iterated
    val declsByFile = IdentityHashMap<KtFile, ArrayList<Pair<KtDeclaration, String>>>() // determinism: lookup only
    val decls = TreeMap<String, Decl>()
    val refs = TreeSet<Ref>()
    val suppressions = TreeMap<String, Suppression>()
    val fileFacts = TreeMap<String, FileFacts>()
    val stubs = TreeMap<String, Stub>()
    private val directives = DirectiveReader(sourceIndex, suppressions)
    private val declarationPass = DeclarationPass(this, directives)
    private var dirtyUnits: Set<String> = emptySet()

    fun run(orderedUnits: List<UnitModel>, plan: CachePlan, sessionNotes: SessionNotes): ExtractionResult {
        dirtyUnits = plan.dirtyUnits
        plan.cleanUnits.values.forEach { cached -> cached.decls.forEach { decls[it.key] = it } }

        val diagnostics = collectDiagnostics(dirtyUnits)
        if (diagnostics.errors.isNotEmpty()) {
            return ExtractionResult.Failed(diagnostics.errors.sortedBy { it.pos }, sessionNotes.all(orderedUnits))
        }

        val dirtyEntries = filesByUnit.filterKeys { it in dirtyUnits }
        for ((_, files) in dirtyEntries) {
            declarationPass.clearUnitCaches()
            for (file in files) {
                inSession(file) { declarationPass.declarations(this, file) }
            }
        }

        val symbolResolver = SymbolResolver(sourceIndex, ::keyOfPsi)
        val frameBuilder = FrameBuilder(sourceIndex, symbolResolver, keyByPsi)
        val callClassifier = SemanticCallClassifier(semanticModels)
        val referencePass = ReferencePass(this, symbolResolver, frameBuilder, directives, callClassifier)
        val stringNamesByUnit = TreeMap<String, TreeSet<String>>()
        for ((unitId, files) in dirtyEntries) {
            callClassifier.clearUnitCache()
            val unitStringNames = TreeSet<String>()
            for (file in files) {
                inSession(file) { referencePass.references(this, file, unitStringNames) }
            }
            stringNamesByUnit[unitId] = unitStringNames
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
        val unitId = sourceIndex.unitOf(file) ?: return null
        if (unitId in dirtyUnits) {
            return null
        }

        val key = declarationPass.keyOfCleanDeclaration(session, psi, unitId) ?: return null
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
                val at = sourceIndex.pos(file, range.startOffset, range.endOffset)
                when {
                    diagnostic.severity != KaSeverity.ERROR -> if (diagnostic.factoryName in NULL_WARNINGS) {
                        val guard = deadGuard(diagnostic.psi)?.let { sourceIndex.pos(it) }
                        warnings += NullWarning(at, diagnostic.factoryName, guard)
                    }

                    diagnostic.factoryName in RESOLUTION_NEUTRAL_ERRORS -> neutralErrors++

                    else -> errors += CompilerError(at, diagnostic.defaultMessage)
                }
            }
        }

        return neutralErrors
    }
}
