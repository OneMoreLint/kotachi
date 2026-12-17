package io.pfaulabs.kotachi.semantic

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.TreeMap
import java.util.TreeSet
import kotlin.io.path.extension
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile

private const val HASH_PREFIX_LENGTH = 16

private val CACHE_JSON = Json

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

        val cached = runCatching { CACHE_JSON.decodeFromString<CachedUnit>(Files.readString(file)) }.getOrNull()
            ?: return null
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

/** Computes transitive SHA-256 fingerprints over every input that affects a unit's extracted facts. */
internal class UnitFingerprinter(
    root: Path,
    private val model: ProjectModel,
    private val jdkHome: Path,
    private val semanticModelsFingerprint: String = "",
) {
    private val normalizedRoot: Path = root.normalize()
    private val classpathHashes = TreeMap<String, String>()

    fun compute(orderedUnits: List<UnitModel>): Map<String, String> {
        val sessionFp = sessionFingerprint()
        val commonOrder = orderedUnits.filter { it.commonRoots.isNotEmpty() }.map { it.id to it.commonRoots }
        val own = TreeMap<String, String>()
        for (unit in orderedUnits) {
            own[unit.id] = ownFingerprint(unit, sessionFp, commonOrder)
        }

        val transitive = TreeMap<String, String>()
        for (unit in orderedUnits) {
            val hasher = Hasher()
            hasher.field("own", own.getValue(unit.id))
            for (dep in (unit.dependencies + unit.friends).toSortedSet()) {
                if (dep in own) {
                    hasher.field("dep", dep)
                    hasher.field("depFp", transitive[dep] ?: own.getValue(dep))
                }
            }

            transitive[unit.id] = hasher.hex()
        }

        return transitive
    }

    private fun sessionFingerprint(): String {
        val hasher = Hasher()
        hasher.field("formatVersion", FACTS_FORMAT_VERSION.toString())
        hasher.field("frontendKotlin", KotlinVersion.CURRENT.toString())
        hasher.field("projectKotlin", model.kotlinVersion.orEmpty())
        hasher.field("root", model.root)
        hasher.field("jdk", jdkIdentity())
        hasher.field("semanticModels", semanticModelsFingerprint)
        hasher.list("plugins", model.units.flatMap { it.compilerPlugins }.toSortedSet().toList())
        hasher.list("pluginOptions", model.units.flatMap { it.compilerPluginOptions }.distinct())
        return hasher.hex()
    }

    private fun jdkIdentity(): String {
        val canonical = runCatching { jdkHome.toRealPath() }.getOrElse { jdkHome.toAbsolutePath().normalize() }
        val release = jdkHome.resolve("release")
        if (release.isRegularFile()) {
            val hasher = Hasher()
            hasher.field("path", canonical.toString())
            hasher.bytes("release", Files.readAllBytes(release))
            return hasher.hex()
        }

        val modules = jdkHome.resolve("lib/modules")
        if (modules.isRegularFile()) {
            val size = Files.size(modules)
            val mtime = Files.getLastModifiedTime(modules).toMillis()
            return "$canonical|modules|$size|$mtime"
        }

        return "$canonical|missing"
    }

    private fun ownFingerprint(
        unit: UnitModel,
        sessionFp: String,
        commonOrder: List<Pair<String, List<List<String>>>>,
    ): String {
        val hasher = Hasher()
        hasher.field("session", sessionFp)
        hashUnitMetadata(hasher, unit)
        if (unit.commonRoots.isNotEmpty()) {
            for ((otherId, roots) in commonOrder) {
                hasher.field("commonOwner", otherId)
                hasher.list("commonOwnerRoots", roots.map { it.joinToString("\u0000") })
            }
        }

        val sourceDirs = unit.kotlinRoots + unit.javaRoots + unit.generatedRoots + unit.commonRoots.flatten()
        hashMatchingFiles(hasher, "sources", sourceDirs) { it.extension == "kt" || it.extension == "java" }
        hashMatchingFiles(hasher, "inactive", unit.inactiveRoots) { it.extension == "kt" || it.extension == "java" }
        hashMatchingFiles(hasher, "otherSources", unit.otherSourceDirs) { true }
        hashMatchingFiles(hasher, "resources", unit.resourceRoots) { isScannedResource(it) }
        for (dir in unit.otherClassesDirs.toSortedSet()) {
            hasher.field("otherClasses", classpathEntryHash(normalizedRoot.resolve(dir).normalize().toString()))
        }

        val classpath = unit.classpath.toSortedSet()
        hasher.field("classpath.count", classpath.size.toString())
        for (entry in classpath) {
            hasher.field("cp", classpathEntryHash(entry))
        }

        return hasher.hex()
    }

    private fun hashUnitMetadata(hasher: Hasher, unit: UnitModel) {
        hasher.field("id", unit.id)
        hasher.field("projectPath", unit.projectPath)
        hasher.field("sourceSet", unit.sourceSet)
        hasher.field("isTest", unit.isTest.toString())
        hasher.field("isLibrary", unit.isLibrary.toString())
        hasher.field("languageVersion", unit.languageVersion.orEmpty())
        hasher.field("apiVersion", unit.apiVersion.orEmpty())
        hasher.field("jvmTarget", unit.jvmTarget.orEmpty())
        hasher.list("optIns", unit.optIns)
        hasher.list("freeCompilerArgs", unit.freeCompilerArgs)
        hasher.list("compilerPlugins", unit.compilerPlugins)
        hasher.list("compilerPluginOptions", unit.compilerPluginOptions)
        hasher.list("mainClasses", unit.mainClasses)
        hasher.list("referencedNames", unit.referencedNames)
        hasher.list("kotlinRoots", unit.kotlinRoots)
        hasher.list("javaRoots", unit.javaRoots)
        hasher.list("generatedRoots", unit.generatedRoots)
        hasher.list("resourceRoots", unit.resourceRoots)
        hasher.list("inactiveRoots", unit.inactiveRoots)
        hasher.list("commonRoots", unit.commonRoots.map { it.joinToString("\u0000") })
        hasher.list("dependencies", unit.dependencies)
        hasher.list("friends", unit.friends)
        hasher.list("externalArtifacts", unit.externalArtifacts)
        hasher.list("otherSourceDirs", unit.otherSourceDirs)
        hasher.list("otherClassesDirs", unit.otherClassesDirs)
    }

    private fun hashMatchingFiles(hasher: Hasher, tag: String, roots: Collection<String>, include: (Path) -> Boolean) {
        val files = TreeSet<Path>()
        for (dirName in roots.toSortedSet()) {
            val dir = normalizedRoot.resolve(dirName).normalize()
            walkSorted(dir).filter(include).forEach { files.add(it) }
        }

        hasher.field("$tag.count", files.size.toString())
        for (file in files) {
            val rel = if (file.startsWith(normalizedRoot)) normalizedRoot.relativize(file) else file
            hasher.bytes("$tag:${rel.invariantSeparatorsPathString}", Files.readAllBytes(file))
        }
    }

    private fun classpathEntryHash(entry: String): String = classpathHashes.getOrPut(entry) {
        val path = Path.of(entry)
        when {
            !Files.exists(path) -> "missing|$entry"

            path.isRegularFile() -> {
                val canonical = runCatching { path.toRealPath() }.getOrElse { path.toAbsolutePath().normalize() }
                val size = Files.size(path)
                val mtime = Files.getLastModifiedTime(path).toMillis()
                "file|$canonical|$size|$mtime"
            }

            path.isDirectory() -> {
                val canonical = runCatching { path.toRealPath() }.getOrElse { path.toAbsolutePath().normalize() }
                val hasher = Hasher()
                hasher.field("dir", canonical.toString())
                for (file in walkSorted(path)) {
                    val rel = path.relativize(file).invariantSeparatorsPathString
                    val size = Files.size(file)
                    val mtime = Files.getLastModifiedTime(file).toMillis()
                    hasher.field("entry", "$rel|$size|$mtime")
                }

                "dir|${hasher.hex()}"
            }

            else -> "other|$entry"
        }
    }
}

private class Hasher {
    private val digest: MessageDigest = MessageDigest.getInstance("SHA-256")

    fun field(name: String, value: String) {
        updateString(name)
        updateString(value)
    }

    fun list(name: String, values: List<String>) {
        field(name, values.size.toString())
        for (value in values) {
            updateString(value)
        }
    }

    fun bytes(name: String, data: ByteArray) {
        field(name, data.size.toString())
        digest.update(data)
        digest.update(0)
    }

    fun hex(): String = digest.digest().joinToString("") { "%02x".format(it) }

    private fun updateString(text: String) {
        val encoded = text.toByteArray(Charsets.UTF_8)
        digest.update(encoded.size.toString().toByteArray(Charsets.UTF_8))
        digest.update(0)
        digest.update(encoded)
        digest.update(0)
    }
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
    val serviceProviders = TreeSet<String>()
    val resourceFqNames = TreeSet<String>()
    val graphqlTypeFields = TreeMap<String, TreeSet<String>>()
    val bytecodeTypes = TreeSet<String>()
    val bytecodeMethods = TreeSet<String>()
    val bytecodeFields = TreeSet<String>()
    val bytecodeImpls = TreeMap<String, TreeSet<String>>()
    var scannedOtherBytecode = false

    for (ext in items) {
        otherLangIdentifiers += ext.otherLangIdentifiers
        serviceProviders += ext.serviceProviders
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
        serviceProviders = serviceProviders.toList(),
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
            externalRefs = scanUnitExternalRefs(walker.root, unit, stringNamesByUnit[unitId].orEmpty()),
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
    return digest.digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
}
