package io.pfaulabs.kotachi.semantic

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.TreeMap
import java.util.TreeSet
import kotlin.io.path.extension
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile

private const val HASH_BUFFER_SIZE = 8192

private val HEX_FORMAT = HexFormat.of()

/** Resolves symlinks when possible, falling back to an absolute normalized path when the target does not exist. */
internal fun Path.realOrNormalized(): Path = try {
    toRealPath()
} catch (_: IOException) {
    toAbsolutePath().normalize()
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
    private val buffer = ByteArray(HASH_BUFFER_SIZE)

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
        val sortedUnits = model.units.sortedBy { it.id }
        hasher.field("formatVersion", FACTS_FORMAT_VERSION.toString())
        hasher.field("frontendKotlin", KotlinVersion.CURRENT.toString())
        hasher.field("projectKotlin", model.kotlinVersion.orEmpty())
        hasher.field("root", model.root)
        hasher.field("jdk", jdkIdentity())
        hasher.field("semanticModels", semanticModelsFingerprint)
        hasher.list("plugins", sortedUnits.flatMap { it.compilerPlugins }.toSortedSet().toList())
        hasher.list("pluginOptions", sortedUnits.flatMap { it.compilerPluginOptions }.distinct())
        return hasher.hex()
    }

    private fun jdkIdentity(): String {
        val canonical = jdkHome.realOrNormalized()
        val release = jdkHome.resolve("release")
        if (release.isRegularFile()) {
            val hasher = Hasher()
            hasher.field("path", canonical.toString())
            hasher.file("release", release, buffer)
            return hasher.hex()
        }

        val modules = jdkHome.resolve("lib/modules")
        if (modules.isRegularFile()) {
            return try {
                val size = Files.size(modules)
                val mtime = Files.getLastModifiedTime(modules).toMillis()
                "$canonical|modules|$size|$mtime"
            } catch (_: IOException) {
                "$canonical|modules|io-error"
            }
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
        hashMatchingFiles(hasher, "otherSources", unit.otherSourceDirs) {
            it.extension.lowercase() in SIBLING_SOURCE_EXTS
        }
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
            hasher.file("$tag:${rel.invariantSeparatorsPathString}", file, buffer)
        }
    }

    private fun classpathEntryHash(entry: String): String = classpathHashes.getOrPut(entry) {
        val path = Path.of(entry)
        when {
            !Files.exists(path) -> "missing|$entry"

            path.isRegularFile() -> {
                val canonical = path.realOrNormalized()
                try {
                    val size = Files.size(path)
                    val mtime = Files.getLastModifiedTime(path).toMillis()
                    "file|$canonical|$size|$mtime"
                } catch (_: IOException) {
                    "file|$canonical|io-error"
                }
            }

            path.isDirectory() -> {
                val canonical = path.realOrNormalized()
                val hasher = Hasher()
                hasher.field("dir", canonical.toString())
                for (file in walkSorted(path)) {
                    val rel = path.relativize(file).invariantSeparatorsPathString
                    val meta = try {
                        "${Files.size(file)}|${Files.getLastModifiedTime(file).toMillis()}"
                    } catch (_: IOException) {
                        "io-error"
                    }
                    hasher.field("entry", "$rel|$meta")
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

    fun file(name: String, path: Path, buffer: ByteArray) {
        updateString(name)
        try {
            val size = Files.size(path)
            updateString("ok")
            updateString(size.toString())
            Files.newInputStream(path).use { input ->
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) {
                        break
                    }

                    digest.update(buffer, 0, read)
                }
            }
            digest.update(0)
        } catch (_: IOException) {
            updateString("io-error")
        }
    }

    fun hex(): String = HEX_FORMAT.formatHex(digest.digest())

    private fun updateString(text: String) {
        val encoded = text.toByteArray(Charsets.UTF_8)
        digest.update(encoded.size.toString().toByteArray(Charsets.UTF_8))
        digest.update(0)
        digest.update(encoded)
        digest.update(0)
    }
}
