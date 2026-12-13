plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    compilerOptions {
        allWarningsAsErrors.set(true)
        optIn.addAll(
            "org.jetbrains.kotlin.analysis.api.KaExperimentalApi",
            "org.jetbrains.kotlin.analysis.api.KaPlatformInterface",
            "org.jetbrains.kotlin.analysis.api.KaImplementationDetail",
            "org.jetbrains.kotlin.analysis.api.KaNonPublicApi",
            "org.jetbrains.kotlin.analysis.api.KaContextParameterApi",
            "org.jetbrains.kotlin.config.CompilerConfiguration.Internals",
            "org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi",
            "org.jetbrains.kotlin.config.MessageCollectorAccess",
        )
    }
}

dependencies {
    api(libs.serialization.json)
    implementation(libs.aa.surface)
    implementation(libs.aa.standalone.surface)
    implementation(libs.aa.intellij.surface)
    implementation(libs.aa.implementation)
    implementation(libs.aa.standalone.implementation)
    runtimeOnly(libs.aa.fir.diagnostics)
    runtimeOnly(libs.aa.intellij.implementation)
    // Compiler plugins kotachi loads into its own session when the analyzed project
    // applies them (Extractor.COMPILER_PLUGINS). They must match the Analysis API version
    // exactly, so they ship with kotachi instead of being taken from the user's build.
    runtimeOnly(libs.serialization.plugin)
    runtimeOnly(libs.allopen.plugin)
    runtimeOnly(libs.noarg.plugin)
    runtimeOnly(libs.sam.with.receiver.plugin)
    runtimeOnly(libs.assignment.plugin)
    runtimeOnly(libs.lombok.plugin)
    runtimeOnly(libs.parcelize.plugin)
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testImplementation(kotlin("test-junit5"))
    testRuntimeOnly(libs.junit.launcher)
}

tasks.test {
    useJUnitPlatform()
}
