plugins {
    kotlin("jvm")
    application
}
dependencies { implementation(project(":core")) }
application { mainClass.set("demo.app.MainKt") }
