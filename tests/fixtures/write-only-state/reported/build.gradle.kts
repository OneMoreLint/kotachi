plugins {
    kotlin("jvm") version "2.5.0"
    application
}
repositories { mavenCentral() }
dependencies {
    compileOnly("jakarta.inject:jakarta.inject-api:2.0.1")
    testImplementation(kotlin("test"))
}
application { mainClass.set("demo.MainKt") }
