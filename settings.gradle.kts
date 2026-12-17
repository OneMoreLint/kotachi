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

if (providers.gradleProperty("localCore").isPresent && file("../deslop-jvm-core").exists()) {
    includeBuild("../deslop-jvm-core")
}

include(":engine-api", ":semantic", ":cli", ":detekt-rules", ":kotachi-gradle-plugin")
project(":kotachi-gradle-plugin").projectDir = file("gradle-plugin")
