plugins {
    kotlin("jvm") version "2.5.0"
    application
}
repositories { mavenCentral() }
dependencies {
    implementation("com.google.dagger:dagger:2.59")
    implementation("com.fasterxml.jackson.core:jackson-databind:2.17.2")
}
application { mainClass.set("demo.MainKt") }
