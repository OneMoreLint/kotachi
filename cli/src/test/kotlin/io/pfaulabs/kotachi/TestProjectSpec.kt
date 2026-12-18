package io.pfaulabs.kotachi

import io.pfaulabs.kotachi.rules.Program
import io.pfaulabs.kotachi.semantic.ExtractionResult
import io.pfaulabs.kotachi.semantic.Extractor
import io.pfaulabs.kotachi.semantic.ProjectModel
import io.pfaulabs.kotachi.semantic.UnitModel
import java.io.OutputStream
import java.io.PrintStream
import java.nio.file.Path
import javax.tools.ToolProvider
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.assertEquals

internal data class TestProjectSpec(
    val kotlinRoots: List<String> = listOf("src/main/kotlin"),
    val javaRoots: List<String> = emptyList(),
    val resourceRoots: List<String> = emptyList(),
    val generatedRoots: List<String> = emptyList(),
    val otherClassesDirs: List<String> = emptyList(),
    val classpath: List<String> = emptyList(),
    val externalArtifacts: List<String> = emptyList(),
    val config: Config = Config(),
    val cacheDir: Path? = null,
)

internal fun testProjectModel(root: Path, spec: TestProjectSpec = TestProjectSpec()): ProjectModel {
    val unit = UnitModel(
        id = ":/main",
        projectPath = ":",
        sourceSet = "main",
        isTest = false,
        isLibrary = false,
        kotlinRoots = spec.kotlinRoots,
        javaRoots = spec.javaRoots,
        resourceRoots = spec.resourceRoots,
        generatedRoots = spec.generatedRoots,
        classpath = defaultTestClasspath() + spec.classpath,
        dependencies = emptyList(),
        friends = emptyList(),
        languageVersion = null,
        apiVersion = null,
        jvmTarget = "17",
        optIns = emptyList(),
        compilerPlugins = emptyList(),
        freeCompilerArgs = emptyList(),
        mainClasses = emptyList(),
        externalArtifacts = spec.externalArtifacts,
        otherClassesDirs = spec.otherClassesDirs,
    )
    return ProjectModel(root.toAbsolutePath().normalize().toString(), null, listOf(unit))
}

internal fun extractTestProgram(root: Path, spec: TestProjectSpec = TestProjectSpec()): Program {
    val models = Config.resolveModels(root, spec.config)
    val model = testProjectModel(root, spec)
    val jdkHome = Path.of(System.getProperty("java.home"))
    val result = Extractor(model, jdkHome, cacheDir = spec.cacheDir, semanticModels = models.semanticModels()).extract()
    val ok = when (result) {
        is ExtractionResult.Ok -> result
        is ExtractionResult.Failed -> error("extraction failed: ${result.errors}")
    }
    return Program(ok.facts, models)
}

internal fun defaultTestClasspath(): List<String> =
    listOf(Path.of(Unit::class.java.protectionDomain.codeSource.location.toURI()).toAbsolutePath().toString())

internal fun compileJavaSources(sources: List<Path>, outDir: Path, classpath: Path? = null) {
    outDir.createDirectories()
    val compiler = checkNotNull(ToolProvider.getSystemJavaCompiler()) { "JDK compiler required" }
    val args = ArrayList<String>()
    args += listOf("--release", "17", "-d", outDir.toAbsolutePath().toString())
    if (classpath != null) {
        args += listOf("-cp", classpath.toAbsolutePath().toString())
    }

    sources.forEach { args += it.toAbsolutePath().toString() }
    val exit = compiler.run(null, null, null, *args.toTypedArray())
    assertEquals(0, exit, "javac failed compiling $sources")
}

internal fun writeFile(root: Path, rel: String, content: String) {
    val file = root.resolve(rel)
    file.parent.createDirectories()
    file.writeText(content)
}

internal fun silentProgress(): Progress = Progress(false, PrintStream(OutputStream.nullOutputStream()))
