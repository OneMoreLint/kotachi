plugins {
    kotlin("jvm")
    application
}
dependencies { implementation(project(":shared")) }
application { mainClass.set("demo.app.MainKt") }
