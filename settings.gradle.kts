pluginManagement {
    includeBuild("build-logic")
}

rootProject.name = "kotachi"

enableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS")

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        mavenCentral()
        maven {
            url = uri("https://raw.githubusercontent.com/PfauLabs/deslop-jvm-core/gh-pages/maven")
            content {
                includeGroup("io.pfaulabs")
            }
        }
    }
}

if (providers.gradleProperty("localCore").isPresent) {
    val localCoreDir = file("../deslop-jvm-core")
    check(localCoreDir.exists()) {
        "-PlocalCore was set, but ${localCoreDir.absolutePath} does not exist"
    }
    includeBuild(localCoreDir)
}

include(":engine-api", ":semantic", ":cli", ":detekt-rules", ":kotachi-gradle-plugin")
project(":kotachi-gradle-plugin").projectDir = file("gradle-plugin")
