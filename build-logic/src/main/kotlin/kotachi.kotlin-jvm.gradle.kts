import dev.detekt.gradle.extensions.FailOnSeverity
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// Every kotachi module: Kotlin for Java 17, warnings as errors, detekt with type resolution, JUnit 5.
plugins {
    id("org.jetbrains.kotlin.jvm")
    id("dev.detekt")
}

val libs = versionCatalogs.named("libs")
val repoRoot = isolated.rootProject.projectDirectory

// kotachi runs on Java 17 or newer (the oldest JDK Gradle 9 itself runs on). It is built
// with whatever JDK runs Gradle but emits Java 17 bytecode against the Java 17 API.
kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
        allWarningsAsErrors.set(true)
        freeCompilerArgs.add("-Xjdk-release=17")
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

// detekt with type resolution on every source set, failing on any finding.
// The plain `detekt` task analyzes without types and would only repeat a subset.
detekt {
    buildUponDefaultConfig.set(true)
    config.setFrom(repoRoot.file("config/detekt/detekt.yml"))
    baseline.set(repoRoot.file("config/detekt/baseline-${project.name}.xml"))
    failOnSeverity.set(FailOnSeverity.Info)
}

tasks.named("detekt") { enabled = false }
tasks.named("check") { dependsOn("detektMain", "detektTest") }

dependencies {
    "detektPlugins"(project(":detekt-rules"))
    testImplementation(platform(libs.findLibrary("junit-bom").get()))
    testImplementation(libs.findLibrary("junit-jupiter").get())
    testImplementation(kotlin("test-junit5"))
    testRuntimeOnly(libs.findLibrary("junit-launcher").get())
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
}
