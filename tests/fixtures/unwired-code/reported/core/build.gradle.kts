plugins { kotlin("jvm") }
dependencies {
    compileOnly("org.jetbrains:annotations:26.0.2")
    compileOnly("jakarta.inject:jakarta.inject-api:2.0.1")
    compileOnly("org.jetbrains.compose.runtime:runtime-desktop:1.7.3")
    testImplementation(kotlin("test"))
}
