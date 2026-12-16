package io.pfaulabs.kotachi

import io.pfaulabs.kotachi.semantic.ExtractionResult
import io.pfaulabs.kotachi.semantic.Extractor
import io.pfaulabs.kotachi.semantic.ProgramFacts
import io.pfaulabs.kotachi.semantic.ProjectModel
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.time.Instant
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

private const val HASH_PREFIX_LENGTH = 16
private const val STALE_OFFSET_SECONDS = 60L

/**
 * Verifies the per-unit incremental cache: byte-identical results across cold, warm and
 * partial runs, dependency-aware invalidation, and no cache writes on compiler errors.
 */
class UnitCacheTest {
    private val json = Json { encodeDefaults = true }

    private class TestEnv(val model: ProjectModel, val jdk: Path, val cacheDir: Path) {
        val coreMain: Path = unitCacheFile(cacheDir, model.root, ":core/main")
        val coreTest: Path = unitCacheFile(cacheDir, model.root, ":core/test")
        val appMain: Path = unitCacheFile(cacheDir, model.root, ":app/main")
        val toolMain: Path = unitCacheFile(cacheDir, model.root, ":tool/main")
        val all: List<Path> = listOf(coreMain, coreTest, appMain, toolMain)
        val staleTime: FileTime = FileTime.from(Instant.now().minusSeconds(STALE_OFFSET_SECONDS))

        fun markStale() {
            all.forEach { Files.setLastModifiedTime(it, staleTime) }
        }
    }

    @Test
    fun `cold, warm, leaf edit, upstream edit, and error runs stay exact`() {
        val case = Fixtures.repoRoot.resolve("tests/fixtures/unwired-code/reported")
        val run = Fixtures.prepare(case, "unit-cache/reported")
        val cacheDir = Files.createTempDirectory(Path.of(System.getProperty("kotachi.scratch")), "unit-cache")

        try {
            val env = TestEnv(run.loaded.model, jdkOf(run.loaded), cacheDir)
            val baseline = verifyColdAndWarm(env)

            val appMainKt = run.dir.resolve("app/src/main/kotlin/demo/app/Main.kt")
            val handlersKt = run.dir.resolve("core/src/main/kotlin/demo/core/Handlers.kt")
            val originalApp = appMainKt.readText()
            val originalHandlers = handlersKt.readText()

            verifyLeafEdit(env, appMainKt, originalApp)
            verifyUpstreamEdit(env, handlersKt, originalHandlers)
            verifyCompilerError(env, appMainKt, originalApp)

            appMainKt.writeText(originalApp)
            handlersKt.writeText(originalHandlers)
            val recovered = assertOk(Extractor(env.model, env.jdk, cacheDir = env.cacheDir).extract())
            assertSameExtraction(baseline, recovered, "recovered run differs from baseline")
        } finally {
            cacheDir.toFile().deleteRecursively()
        }
    }

    private fun verifyColdAndWarm(env: TestEnv): ExtractionResult.Ok {
        val baseline = assertOk(Extractor(env.model, env.jdk, cacheDir = null).extract())
        val cold = assertOk(Extractor(env.model, env.jdk, cacheDir = env.cacheDir).extract())
        assertSameExtraction(baseline, cold, "cold cached run differs from no-cache baseline")
        env.all.forEach { assertTrue(Files.isRegularFile(it), "missing cache file $it") }

        env.markStale()
        val warm = assertOk(Extractor(env.model, env.jdk, cacheDir = env.cacheDir).extract())
        assertSameExtraction(baseline, warm, "warm 100% hit differs from baseline")
        env.all.forEach { file ->
            assertEquals(env.staleTime, Files.getLastModifiedTime(file), "warm hit rewrote $file")
        }

        return baseline
    }

    private fun verifyLeafEdit(env: TestEnv, appMainKt: Path, originalApp: String) {
        env.markStale()
        val oldCall = """println(demo.core.Labelled("x").label)"""
        val newCall = """println(demo.core.Labelled(label = "y").label)""" + "\n" + """    println(over("hi"))"""
        appMainKt.writeText(originalApp.replace(oldCall, newCall))

        val expected = assertOk(Extractor(env.model, env.jdk, cacheDir = null).extract())
        val actual = assertOk(Extractor(env.model, env.jdk, cacheDir = env.cacheDir).extract())
        assertSameExtraction(expected, actual, "leaf incremental run differs from cold run")
        assertTrue(Files.getLastModifiedTime(env.appMain) > env.staleTime, ":app/main should be rewritten")
        assertEquals(env.staleTime, Files.getLastModifiedTime(env.coreMain), ":core/main should hit cache")
        assertEquals(env.staleTime, Files.getLastModifiedTime(env.coreTest), ":core/test should hit cache")
        assertEquals(env.staleTime, Files.getLastModifiedTime(env.toolMain), ":tool/main should hit cache")
    }

    private fun verifyUpstreamEdit(env: TestEnv, handlersKt: Path, originalHandlers: String) {
        env.markStale()
        handlersKt.writeText(originalHandlers + "\nfun extraHelper(): Int = 7\n")

        val expected = assertOk(Extractor(env.model, env.jdk, cacheDir = null).extract())
        val actual = assertOk(Extractor(env.model, env.jdk, cacheDir = env.cacheDir).extract())
        assertSameExtraction(expected, actual, "upstream incremental run differs from cold run")
        assertTrue(Files.getLastModifiedTime(env.coreMain) > env.staleTime, ":core/main should be rewritten")
        assertTrue(Files.getLastModifiedTime(env.coreTest) > env.staleTime, ":core/test should be rewritten")
        assertTrue(Files.getLastModifiedTime(env.appMain) > env.staleTime, ":app/main should be rewritten")
        assertEquals(env.staleTime, Files.getLastModifiedTime(env.toolMain), ":tool/main should hit cache")
    }

    private fun verifyCompilerError(env: TestEnv, appMainKt: Path, originalApp: String) {
        env.markStale()
        val appCacheBeforeError = env.appMain.readText()
        appMainKt.writeText(originalApp + "\n" + """fun broken(): Int = "not an int"""" + "\n")

        val failed = Extractor(env.model, env.jdk, cacheDir = env.cacheDir).extract()
        assertIs<ExtractionResult.Failed>(failed, "expected compiler error to fail extraction")
        assertEquals(env.staleTime, Files.getLastModifiedTime(env.appMain), "failed run must not rewrite cache")
        assertEquals(appCacheBeforeError, env.appMain.readText(), "failed run must not poison cache")
    }

    private fun assertOk(result: ExtractionResult): ExtractionResult.Ok =
        assertIs<ExtractionResult.Ok>(result, "expected Ok extraction result, got $result")

    private fun assertSameExtraction(expected: ExtractionResult.Ok, actual: ExtractionResult.Ok, message: String) {
        assertEquals(
            json.encodeToString(ProgramFacts.serializer(), expected.facts),
            json.encodeToString(ProgramFacts.serializer(), actual.facts),
            "$message (facts)",
        )
        assertEquals(expected.warnings, actual.warnings, "$message (warnings)")
        assertEquals(expected.notes, actual.notes, "$message (notes)")
    }
}

private fun unitCacheFile(cacheRoot: Path, repoRoot: String, unitId: String): Path {
    val repoHash = sha256Prefix(repoRoot)
    val unitHash = sha256Prefix(unitId)
    return cacheRoot.resolve(repoHash).resolve("$unitHash.json")
}

private fun sha256Prefix(value: String): String {
    val digest = MessageDigest.getInstance("SHA-256")
    return digest.digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
        .take(HASH_PREFIX_LENGTH)
}
