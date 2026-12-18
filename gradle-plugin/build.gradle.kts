import org.gradle.plugin.compatibility.compatibility
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion

// Gradle loads the plugin next to its own Kotlin stdlib (2.0 in Gradle 8.14), so the plugin is
// compiled for the oldest language and API this compiler still emits, and brings no stdlib of
// its own (gradle.properties). KotachiPluginTest runs it on Gradle 8.14.
plugins {
    `java-gradle-plugin`
    id("kotachi.kotlin-jvm")
    id("com.gradle.plugin-publish")
}

kotlin {
    compilerOptions {
        apiVersion.set(KotlinVersion.KOTLIN_2_2)
        languageVersion.set(KotlinVersion.KOTLIN_2_2)
        // 2.2 is deprecated but still emitted; every other warning still fails the build.
        freeCompilerArgs.add("-Xsuppress-version-warnings")
    }
}

gradlePlugin {
    website.set("https://github.com/PfauLabs/kotachi#readme")
    vcsUrl.set("https://github.com/PfauLabs/kotachi.git")
    plugins {
        create("kotachi") {
            id = "io.pfaulabs.kotachi"
            implementationClass = "io.pfaulabs.kotachi.gradle.KotachiPlugin"
            displayName = "kotachi"
            description = "Deterministic whole-program Kotlin linter against AI slop: dead code, overwide " +
                "contracts, blocking calls in coroutines. Adds kotachiCheck to every check."
            tags.set(listOf("kotlin", "android", "linter", "static-analysis", "code-quality", "deslop"))
            compatibility {
                features {
                    configurationCache = true
                    isolatedProjects = true
                }
            }
        }
    }
}

// The plugin runs the kotachi release of its own version, checked against this SHA-256.
// Release builds pass it; a development build has none and runs a local install (-Pkotachi.home).
val distSha256: Provider<String> = providers.gradleProperty("kotachi.distSha256").orElse("")

val pluginInfo = tasks.register("pluginInfo") {
    val version = project.version.toString()
    val sha = distSha256
    val out = layout.buildDirectory.dir("generated/plugin-info")
    inputs.property("version", version)
    inputs.property("sha256", sha)
    outputs.dir(out)
    doLast {
        val file = out.get().file("io/pfaulabs/kotachi/gradle/kotachi-plugin.properties").asFile
        file.parentFile.mkdirs()
        file.writeText("version=$version\nsha256=${sha.get()}\n")
    }
}

sourceSets.main {
    resources.srcDir(pluginInfo)
}

// The types shared with the analyzer, bundled into the plugin's jar: the Plugin Portal serves the
// plugin alone, so it can depend on nothing this repository does not publish elsewhere.
val engineApi = configurations.dependencyScope("engineApi")
val engineApiJar = configurations.resolvable("engineApiJar") {
    extendsFrom(engineApi.get())
    attributes.attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
    attributes.attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
    attributes.attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
}
val engineApiSources = configurations.resolvable("engineApiSources") {
    extendsFrom(engineApi.get())
    attributes.attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.DOCUMENTATION))
    attributes.attribute(DocsType.DOCS_TYPE_ATTRIBUTE, objects.named(DocsType.SOURCES))
}

// The init script the CLI passes with --init-script; the plugin applies the same file.
val kotachiInitScript = configurations.dependencyScope("kotachiInitScript")
val kotachiInitScriptPath = configurations.resolvable("kotachiInitScriptPath") {
    extendsFrom(kotachiInitScript.get())
    attributes.attribute(Category.CATEGORY_ATTRIBUTE, objects.named("kotachi-model-init-script"))
}

tasks.processResources {
    from(kotachiInitScriptPath) {
        into("io/pfaulabs/kotachi/gradle")
    }
}

tasks.jar {
    from(zipTree(engineApiJar.flatMap { it.elements }.map { it.single().asFile })) {
        exclude("META-INF/**")
    }
}

tasks.withType<Jar>().matching { it.name == "sourcesJar" }.configureEach {
    from(zipTree(engineApiSources.flatMap { it.elements }.map { it.single().asFile })) {
        exclude("META-INF/**")
    }
}

tasks.pluginUnderTestMetadata {
    pluginClasspath.from(engineApiJar)
}

tasks.named("publishPlugins") {
    val sha = distSha256
    doFirst {
        check(sha.get().isNotEmpty()) {
            "publish with -Pkotachi.distSha256=<SHA-256 of the released kotachi tarball>"
        }
    }
}

tasks.validatePlugins {
    enableStricterValidation.set(true)
}

// The kotachi this repository builds, installed, for the functional tests.
val kotachiInstallation = configurations.dependencyScope("kotachiInstallation")
val kotachiInstallationPath = configurations.resolvable("kotachiInstallationPath") {
    extendsFrom(kotachiInstallation.get())
    attributes.attribute(Category.CATEGORY_ATTRIBUTE, objects.named("kotachi-installation"))
}

dependencies {
    compileOnly(kotlin("stdlib"))
    compileOnly(projects.engineApi)
    testImplementation(kotlin("stdlib"))
    testImplementation(projects.engineApi)
    "engineApi"(projects.engineApi)
    "kotachiInitScript"(projects.cli)
    "kotachiInstallation"(projects.cli)
}

// Functional tests run the plugin on a fixture build with the kotachi this repository builds.
tasks.test {
    val home = files(kotachiInstallationPath)
    val repoRoot = isolated.rootProject.projectDirectory
    // Gradle 8 runs on Java 24 at most; fall back to a Java 21 toolchain only on newer JDKs.
    val gradle8Java: Provider<String> = if (JavaVersion.current() > JavaVersion.VERSION_24) {
        javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(21)) }
            .map { it.metadata.installationPath.asFile.absolutePath }
    } else {
        providers.systemProperty("java.home")
    }
    inputs.files(home)
    inputs.dir(repoRoot.dir("tests/fixtures/unwired-code/reported"))
    jvmArgumentProviders.add {
        listOf(
            "-Dkotachi.home=${home.singleFile.absolutePath}",
            "-Dkotachi.repoRoot=${repoRoot.asFile.absolutePath}",
            "-Dkotachi.gradle8JavaHome=${gradle8Java.get()}",
        )
    }
    maxHeapSize = "1g"
}
