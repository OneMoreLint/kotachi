// The types the Gradle plugin and the analyzer share. Plain Java, so the plugin, which runs on
// Gradle's Kotlin, and the analyzer, which brings its own, load the same classes without either stdlib.
plugins {
    `java-library`
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
    withSourcesJar()
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(17)
    options.compilerArgs.addAll(listOf("-Xlint:all", "-Werror"))
}
