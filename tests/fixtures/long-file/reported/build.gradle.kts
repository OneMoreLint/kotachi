plugins {
    kotlin("jvm") version "2.5.0"
    application
}
repositories { mavenCentral() }
application { mainClass.set("demo.MainKt") }
