plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    application
}

dependencies {
    implementation(project(":semantic"))
    implementation(libs.clikt)
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testImplementation(kotlin("test-junit5"))
    testRuntimeOnly(libs.junit.launcher)
}

application {
    mainClass.set("io.github.onemorelint.kotachi.MainKt")
    applicationName = "kotachi"
}

tasks.processResources {
    val version = project.version.toString()
    inputs.property("version", version)
    filesMatching("**/kotachi.properties") { expand("version" to version) }
}

// kotachi ships its own launchers instead of Gradle's start scripts: the classpath is
// listed jar by jar in a fixed order (never a `lib/*` wildcard, whose order is up to the
// file system), Java 17+ is checked up front, and nothing is exported to child processes.
// Windows loads the same fixed-order classpath from a pathing jar so long install paths
// never hit cmd.exe's 8191-character command-line limit.
val classpathJar = tasks.register<Jar>("classpathJar") {
    archiveBaseName.set("kotachi-classpath")
    archiveVersion.set("")
    val runtime = configurations.runtimeClasspath
    val jar = tasks.jar
    inputs.files(runtime)
    inputs.files(jar)
    doFirst {
        val names = listOf(jar.get().archiveFileName.get()) + runtime.get().files.map { it.name }
        manifest {
            attributes("Class-Path" to names.joinToString(" "))
        }
    }
}

val launchers = tasks.register("launchers") {
    val runtime = configurations.runtimeClasspath
    val jar = tasks.jar
    val templates = layout.projectDirectory.dir("src/launcher")
    val out = layout.buildDirectory.dir("launchers")
    inputs.files(runtime)
    inputs.files(jar)
    inputs.dir(templates)
    outputs.dir(out)
    doLast {
        val names = listOf(jar.get().archiveFileName.get()) + runtime.get().files.map { it.name }
        val dir = out.get().asFile
        dir.mkdirs()
        val unix = names.joinToString(":") { "\$KOTACHI_HOME_DIR/lib/$it" }
        dir.resolve("kotachi").writeText(templates.file("kotachi.sh").asFile.readText().replace("@CLASSPATH@", unix))
        dir.resolve("kotachi.bat").writeText(
            templates.file("kotachi.bat").asFile.readText().replace("\r\n", "\n").replace("\n", "\r\n"),
        )
    }
}

tasks.startScripts { enabled = false }

distributions {
    main {
        contents {
            from(launchers) {
                into("bin")
                filePermissions { unix("rwxr-xr-x") }
            }
            from(classpathJar) {
                into("lib")
            }
            from(rootProject.file("LICENSE"))
            from(rootProject.file("README.md"))
        }
    }
}

tasks.withType<AbstractArchiveTask>().configureEach {
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}

tasks.named<Tar>("distTar") {
    compression = Compression.GZIP
    archiveExtension.set("tar.gz")
}

tasks.test {
    useJUnitPlatform()
    maxHeapSize = "3g"
    systemProperty("kotachi.repoRoot", rootDir.absolutePath)
    systemProperty("kotachi.scratch", layout.buildDirectory.dir("fixture-runs").get().asFile.absolutePath)
    if (JavaVersion.current() >= JavaVersion.VERSION_23) jvmArgs("--sun-misc-unsafe-memory-access=allow")
    jvmArgs("-Xss16m")
    // Snapshots are rewritten with KOTACHI_BLESS=1; the variable must reach the test JVM.
    System.getenv("KOTACHI_BLESS")?.let { environment("KOTACHI_BLESS", it) }
    inputs.dir(rootProject.layout.projectDirectory.dir("tests/fixtures"))
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
