package io.pfaulabs.kotachi.semantic

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.HexFormat
import java.util.TreeMap
import java.util.TreeSet
import kotlin.io.path.isRegularFile

private const val HASH_PREFIX_LENGTH = 16

private val CACHE_JSON = Json
private val CACHE_HEX_FORMAT = HexFormat.of()

/** Extracted facts and diagnostics of one [UnitModel], cached by its transitive input fingerprint. */
@Serializable
internal data class CachedUnit(
    val formatVersion: Int,
    val fingerprint: String,
    val unitId: String,
    val files: List<FileFacts>,
    val decls: List<Decl>,
    val refs: List<Ref>,
    val suppressions: List<Suppression>,
    val stubs: List<Stub>,
    val externalRefs: ExternalRefs = ExternalRefs(),
    val warnings: List<NullWarning>,
    val neutralErrors: Int,
    val notes: List<String> = emptyList(),
    val pluginNotes: List<String> = emptyList(),
)

/** User-level cache directory for kotachi, outside any analyzed project. */
fun kotachiCacheRoot(): Path {
    val explicit = System.getenv("KOTACHI_CACHE_DIR")?.takeIf { it.isNotBlank() }
    if (explicit != null) {
        return Path.of(explicit)
    }

    val xdg = System.getenv("XDG_CACHE_HOME")?.takeIf { it.isNotBlank() }
    return if (xdg != null) Path.of(xdg, "kotachi") else Path.of(System.getProperty("user.home"), ".cache", "kotachi")
}

/** Default on-disk unit cache root, or null when caching is disabled via `KOTACHI_NO_CACHE=1`. */
internal fun defaultCacheDir(): Path? =
    if (System.getenv("KOTACHI_NO_CACHE") == "1") null else kotachiCacheRoot().resolve("units")

/** Reads and writes per-unit [CachedUnit] JSON files outside the analyzed project. */
internal class UnitCache(cacheRoot: Path, repoRoot: Path) {
    private val repoDir: Path = cacheRoot.resolve(sha256Hex(repoRoot.toString()).take(HASH_PREFIX_LENGTH))

    fun read(unitId: String, expectedFingerprint: String): CachedUnit? {
        val file = unitFile(unitId)
        if (!file.isRegularFile()) {
            return null
        }

        val cached = try {
            CACHE_JSON.decodeFromString<CachedUnit>(Files.readString(file))
        } catch (_: IOException) {
            return null
        } catch (_: SerializationException) {
            return null
        } catch (_: IllegalArgumentException) {
            return null
        }
        val valid = cached.formatVersion == FACTS_FORMAT_VERSION &&
            cached.fingerprint == expectedFingerprint &&
            cached.unitId == unitId

        return if (valid) cached else null
    }

    fun write(unit: CachedUnit) {
        try {
            Files.createDirectories(repoDir)
            val target = unitFile(unit.unitId)
            val prefix = "${target.fileName.toString().removeSuffix(".json")}-"
            val tmp = Files.createTempFile(repoDir, prefix, ".tmp")
            try {
                Files.writeString(tmp, CACHE_JSON.encodeToString(unit))
                try {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
                }
            } finally {
                try {
                    Files.deleteIfExists(tmp)
                } catch (_: IOException) {
                    // Best-effort cleanup of temp file.
                }
            }
        } catch (_: IOException) {
            // Cache writes are best-effort; a read-only cache directory never fails analysis.
        }
    }

    private fun unitFile(unitId: String): Path = repoDir.resolve("${sha256Hex(unitId).take(HASH_PREFIX_LENGTH)}.json")
}

internal fun mergeCachedUnits(
    model: ProjectModel,
    orderedUnits: List<UnitModel>,
    cachedByUnit: Map<String, CachedUnit>,
    unsupportedNotes: List<String>,
): ExtractionResult.Ok {
    val files = TreeMap<String, FileFacts>()
    val decls = TreeMap<String, Decl>()
    val refs = TreeSet<Ref>()
    val suppressions = TreeMap<String, Suppression>()
    val stubs = TreeMap<String, Stub>()
    val unitRefs = ArrayList<ExternalRefs>()
    val warnings = ArrayList<NullWarning>()
    val notes = ArrayList<String>()
    notes += unsupportedNotes
    orderedUnits.firstNotNullOfOrNull { cachedByUnit[it.id] }?.let { notes += it.pluginNotes }

    var neutralErrors = 0
    for (unit in orderedUnits) {
        val cached = cachedByUnit[unit.id] ?: continue
        cached.files.forEach { files[it.path] = it }
        cached.decls.forEach { decls[it.key] = it }
        refs += cached.refs
        cached.suppressions.forEach { suppressions[it.id] = it }
        cached.stubs.forEach { stubs[it.decl] = it }
        unitRefs += cached.externalRefs
        warnings += cached.warnings
        notes += cached.notes
        neutralErrors += cached.neutralErrors
    }

    if (neutralErrors > 0) {
        notes += "ignored $neutralErrors compiler errors that do not change what code resolves to " +
            "(opt-in, explicit API, deprecation level ERROR)"
    }

    warnings.sortWith(compareBy({ it.pos }, { it.factory }))
    val facts = ProgramFacts(
        formatVersion = FACTS_FORMAT_VERSION,
        units = unitFactsOf(model),
        files = files.values.toList(),
        decls = decls.values.toList(),
        refs = refs.toList(),
        suppressions = suppressions.values.toList(),
        externalRefs = mergeExternalRefs(unitRefs),
        stubs = stubs.values.toList(),
    )

    return ExtractionResult.Ok(facts, notes.distinct(), warnings)
}

private fun mergeExternalRefs(items: List<ExternalRefs>): ExternalRefs {
    val otherLangIdentifiers = TreeSet<String>()
    val resourceFqNames = TreeSet<String>()
    val graphqlTypeFields = TreeMap<String, TreeSet<String>>()
    val bytecodeTypes = TreeSet<String>()
    val bytecodeMethods = TreeSet<String>()
    val bytecodeFields = TreeSet<String>()
    val bytecodeImpls = TreeMap<String, TreeSet<String>>()
    var scannedOtherBytecode = false

    for (ext in items) {
        otherLangIdentifiers += ext.otherLangIdentifiers
        resourceFqNames += ext.resourceFqNames
        ext.graphqlTypeFields.forEach { (type, fields) ->
            graphqlTypeFields.getOrPut(type) { TreeSet() }.addAll(fields)
        }
        bytecodeTypes += ext.bytecodeTypes
        bytecodeMethods += ext.bytecodeMethods
        bytecodeFields += ext.bytecodeFields
        ext.bytecodeImplementorsBySuperFq.forEach { (sup, impls) ->
            bytecodeImpls.getOrPut(sup) { TreeSet() }.addAll(impls)
        }
        if (ext.scannedOtherBytecode) {
            scannedOtherBytecode = true
        }
    }

    return ExternalRefs(
        otherLangIdentifiers = otherLangIdentifiers.toList(),
        resourceFqNames = resourceFqNames.toList(),
        graphqlTypeFields = graphqlTypeFields.mapValuesTo(TreeMap()) { (_, v) -> v.toList() },
        bytecodeTypes = bytecodeTypes.toList(),
        bytecodeMethods = bytecodeMethods.toList(),
        bytecodeFields = bytecodeFields.toList(),
        bytecodeImplementorsBySuperFq = bytecodeImpls.mapValuesTo(TreeMap()) { (_, v) -> v.toList() },
        scannedOtherBytecode = scannedOtherBytecode,
    )
}

internal fun buildDirtyUnits(
    walker: FileWalker,
    plan: CachePlan,
    sessionNotes: SessionNotes,
    stringNamesByUnit: Map<String, Set<String>>,
    diagnostics: UnitDiagnostics,
): List<CachedUnit> {
    val unitByPath = TreeMap<String, String>()
    walker.fileFacts.values.forEach { unitByPath[it.path] = it.unit }
    val filesByUnitId = walker.fileFacts.values.groupBy { it.unit }
    val declsByUnitId = walker.decls.values.filter { it.unit in plan.dirtyUnits }.groupBy { it.unit }
    val refsByUnitId = walker.refs.groupBy { unitByPath[it.pos.file] }
    val suppressionsByUnitId = walker.suppressions.values.groupBy { unitByPath[it.pos.file] }
    val stubsByUnitId = walker.stubs.values.groupBy { unitByPath[it.pos.file] }

    return plan.dirtyUnits.map { unitId ->
        val unit = walker.unitById.getValue(unitId)
        CachedUnit(
            formatVersion = FACTS_FORMAT_VERSION,
            fingerprint = plan.fingerprints[unitId].orEmpty(),
            unitId = unitId,
            files = filesByUnitId[unitId].orEmpty(),
            decls = declsByUnitId[unitId].orEmpty(),
            refs = refsByUnitId[unitId].orEmpty(),
            suppressions = suppressionsByUnitId[unitId].orEmpty(),
            stubs = stubsByUnitId[unitId].orEmpty(),
            externalRefs = scanUnitExternalRefs(walker.sourceIndex.root, unit, stringNamesByUnit[unitId].orEmpty()),
            warnings = diagnostics.warningsByUnit[unitId].orEmpty(),
            neutralErrors = diagnostics.neutralByUnit[unitId] ?: 0,
            notes = sessionNotes.byUnit[unitId].orEmpty(),
            pluginNotes = sessionNotes.plugin,
        )
    }
}

private fun unitFactsOf(model: ProjectModel): List<UnitFacts> = model.units.sortedBy { it.id }.map { unit ->
    val libraries = unit.classpath.map { path -> path.substringAfterLast('/').substringAfterLast('\\') }
    UnitFacts(
        unit.id,
        unit.projectPath,
        unit.sourceSet,
        unit.isTest,
        unit.isLibrary,
        unit.mainClasses.sorted(),
        libraries.sorted(),
        unit.externalArtifacts.sorted(),
    )
}

private fun sha256Hex(value: String): String {
    val digest = MessageDigest.getInstance("SHA-256")
    return CACHE_HEX_FORMAT.formatHex(digest.digest(value.toByteArray(Charsets.UTF_8)))
}
