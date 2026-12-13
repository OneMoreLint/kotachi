plugins {
    kotlin("jvm") version "2.5.0"
    application
}
repositories { mavenCentral() }
dependencies {
    implementation("com.github.ajalt.clikt:clikt-core:5.2.1")
    testImplementation(kotlin("test"))
}
application { mainClass.set("demo.MainKt") }
