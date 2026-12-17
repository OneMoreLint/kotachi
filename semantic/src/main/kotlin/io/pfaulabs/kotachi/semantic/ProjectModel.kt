package io.pfaulabs.kotachi.semantic

import kotlinx.serialization.Serializable

/**
 * The build as kotachi sees it: one [UnitModel] per Kotlin source set that is compiled.
 *
 * Paths of sources are relative to [root] and use `/`; library paths are absolute because
 * they live in the build tool's caches. The model is produced fresh by every run.
 */
@Serializable
data class ProjectModel(
    val root: String,
    /** Kotlin Gradle plugin version the project builds with, as the build reports it. */
    val kotlinVersion: String?,
    val units: List<UnitModel>,
)

/**
 * One compiled source set (Gradle: one Kotlin compilation of one project).
 *
 * [id] is `<project path>/<source set>`, for example `:app/main` or `:/test`. It is the
 * identity every declaration key starts with, so it never depends on file paths or names.
 */
@Serializable
data class UnitModel(
    val id: String,
    val projectPath: String,
    val sourceSet: String,
    val isTest: Boolean,
    /** Published library (maven-publish, java-gradle-plugin, explicit API mode): public API is a root. */
    val isLibrary: Boolean,
    val kotlinRoots: List<String>,
    val javaRoots: List<String>,
    val resourceRoots: List<String>,
    /** Roots that a build task generated (under a build directory). Their declarations are never reported. */
    val generatedRoots: List<String>,
    val classpath: List<String>,
    /** Units this unit compiles against (project dependencies, resolved to their source sets). */
    val dependencies: List<String>,
    /** Units whose internal declarations this unit may see (Gradle `associateWith`, e.g. test → main). */
    val friends: List<String>,
    val languageVersion: String?,
    val apiVersion: String?,
    val jvmTarget: String?,
    val optIns: List<String>,
    /** Compiler plugin ids the build applies to this compilation, e.g. `org.jetbrains.kotlinx.serialization`. */
    val compilerPlugins: List<String>,
    /** Options the build passes to compiler plugins, as `<plugin id>:<option>=<value>`, in the build's order. */
    val compilerPluginOptions: List<String> = emptyList(),
    val freeCompilerArgs: List<String>,
    /** `application { mainClass }` and similar launcher declarations, as JVM class names. */
    val mainClasses: List<String>,
    /** Classes the build configuration names, such as the components of an Android manifest. */
    val referencedNames: List<String> = emptyList(),
    /**
     * Sources of other build variants (Android flavors and build types): not analyzed, since they may
     * redeclare this variant's classes, but the names they use count as used.
     */
    val inactiveRoots: List<String> = emptyList(),
    /**
     * Of [kotlinRoots], the multiplatform source sets this compilation's own ones refine, by level: commonMain
     * first, then a jvmAndAndroidMain. Each level is analyzed as a module of its own, refined by the next, so that
     * `expect` and `actual` meet as they do in the build.
     */
    val commonRoots: List<List<String>> = emptyList(),
    /** Resolved external Maven dependency coordinates (`group:artifact:version`) on the compile classpath. */
    val externalArtifacts: List<String> = emptyList(),
    /** Sibling JVM-language source roots (Groovy, Scala) in the same source set. */
    val otherSourceDirs: List<String> = emptyList(),
    /** Compiled sibling JVM bytecode directories (Java, Groovy, Scala) for [BytecodeRefScanner]. */
    val otherClassesDirs: List<String> = emptyList(),
)
