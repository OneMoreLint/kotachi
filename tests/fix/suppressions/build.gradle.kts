plugins {
    kotlin("jvm") version "2.5.0"
    application
}
repositories { mavenCentral() }
dependencies { testImplementation(kotlin("test")) }
application { mainClass.set("demo.MainKt") }
