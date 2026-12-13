// Loads the build's Gradle plugins once, in the root class loader; the modules apply them
// through the conventions in build-logic/.
plugins {
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.detekt) apply false
    alias(libs.plugins.plugin.publish) apply false
}
