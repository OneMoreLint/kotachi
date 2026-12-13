plugins {
    kotlin("jvm")
    application
}
repositories { mavenCentral() }
dependencies { implementation(project(":core")) }
application { mainClass.set("demo.app.MainKt") }
