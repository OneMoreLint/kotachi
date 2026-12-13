// kotachi's own style rules for detekt. Used only by this build (detektPlugins); never shipped.
plugins {
    id("kotachi.kotlin-jvm")
}

dependencies {
    compileOnly(libs.detekt.api)
    testImplementation(libs.detekt.test)
}
