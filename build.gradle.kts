import dev.detekt.gradle.extensions.DetektExtension
import dev.detekt.gradle.extensions.FailOnSeverity
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension

plugins {
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.detekt) apply false
}

// kotachi runs on Java 17 or newer (the oldest JDK Gradle 9 itself runs on). It is built
// with whatever JDK runs Gradle but emits Java 17 bytecode against the Java 17 API.
subprojects {
    group = "io.github.onemorelint.kotachi"
    version = rootProject.version

    plugins.withId("org.jetbrains.kotlin.jvm") {
        extensions.configure<KotlinJvmProjectExtension> {
            compilerOptions {
                jvmTarget.set(JvmTarget.JVM_17)
                allWarningsAsErrors.set(true)
                freeCompilerArgs.add("-Xjdk-release=17")
            }
        }
        extensions.configure<JavaPluginExtension> {
            sourceCompatibility = JavaVersion.VERSION_17
            targetCompatibility = JavaVersion.VERSION_17
        }

        // detekt with type resolution on every source set, failing on any finding.
        // The plain `detekt` task analyzes without types and would only repeat a subset.
        apply(plugin = "dev.detekt")
        extensions.configure<DetektExtension> {
            buildUponDefaultConfig.set(true)
            config.setFrom(rootProject.file("config/detekt/detekt.yml"))
            baseline.set(rootProject.file("config/detekt/baseline-${project.name}.xml"))
            failOnSeverity.set(FailOnSeverity.Info)
        }
        tasks.named("detekt") { enabled = false }
        dependencies { "detektPlugins"(project(":detekt-rules")) }
        tasks.named("check") { dependsOn("detektMain", "detektTest") }
    }
}
