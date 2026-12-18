plugins {
    id("kotachi.kotlin-jvm")
    kotlin("plugin.serialization")
    application
}

dependencies {
    implementation(projects.engineApi)
    implementation(projects.semantic)
    implementation(libs.deslop.jvm.core)
    implementation(libs.clikt)
}

application {
    mainClass.set("io.pfaulabs.kotachi.MainKt")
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
val runtimeFiles = configurations.runtimeClasspath.flatMap { it.elements }
val jarNames: Provider<List<String>> = tasks.jar.flatMap { it.archiveFileName }.zip(runtimeFiles) { jar, runtime ->
    listOf(jar) + runtime.map { it.asFile.name }
}

val classpathJar = tasks.register<Jar>("classpathJar") {
    archiveBaseName.set("kotachi-classpath")
    archiveVersion.set("")
    val names = jarNames
    inputs.property("classpath", names)
    doFirst {
        (this as Jar).manifest.attributes("Class-Path" to names.get().joinToString(" "))
    }
}

val launchers = tasks.register("launchers") {
    val names = jarNames
    val templates = layout.projectDirectory.dir("src/launcher")
    val out = layout.buildDirectory.dir("launchers")
    inputs.property("classpath", names)
    inputs.dir(templates)
    outputs.dir(out)
    doLast {
        val names = names.get()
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
            from(isolated.rootProject.projectDirectory.file("LICENSE"))
            from(isolated.rootProject.projectDirectory.file("README.md"))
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
    maxHeapSize = "3g"
    systemProperty("kotachi.repoRoot", isolated.rootProject.projectDirectory.asFile.absolutePath)
    systemProperty("kotachi.scratch", layout.buildDirectory.dir("fixture-runs").get().asFile.absolutePath)
    if (JavaVersion.current() >= JavaVersion.VERSION_23) jvmArgs("--sun-misc-unsafe-memory-access=allow")
    jvmArgs("-Xss16m")
    // Snapshots are rewritten with KOTACHI_BLESS=1; the variable must reach the test JVM.
    providers.environmentVariable("KOTACHI_BLESS").orNull?.let { environment("KOTACHI_BLESS", it) }
    inputs.dir(isolated.rootProject.projectDirectory.dir("tests/fixtures"))
    inputs.dir(isolated.rootProject.projectDirectory.dir("tests/fix"))
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

// The installed distribution, for the Gradle plugin's functional tests to run.
val installation = configurations.consumable("installation") {
    attributes.attribute(Category.CATEGORY_ATTRIBUTE, objects.named("kotachi-installation"))
}
artifacts.add(installation.name, tasks.installDist.map { it.destinationDir }) { builtBy(tasks.installDist) }

// The init script, for the Gradle plugin to bundle instead of reaching into cli's sources.
val modelInitScript = configurations.consumable("modelInitScript") {
    attributes.attribute(Category.CATEGORY_ATTRIBUTE, objects.named("kotachi-model-init-script"))
}
artifacts.add(
    modelInitScript.name,
    layout.projectDirectory.file("src/main/resources/io/pfaulabs/kotachi/kotachi-model.init.gradle"),
)
