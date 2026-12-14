import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi

plugins { kotlin("multiplatform") }
kotlin {
    jvm()
    iosArm64()
    @OptIn(ExperimentalKotlinGradlePluginApi::class)
    applyDefaultHierarchyTemplate {
        common {
            group("jvmAndIos") {
                withJvm()
                group("ios")
            }
        }
    }
    sourceSets {
        commonTest.dependencies { implementation(kotlin("test")) }
    }
}
