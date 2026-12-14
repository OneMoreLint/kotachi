pluginManagement {
    includeBuild("build-logic")
}

rootProject.name = "kotachi"

enableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS")

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories { mavenCentral() }
}

include(":engine-api", ":semantic", ":cli", ":detekt-rules", ":kotachi-gradle-plugin")
project(":kotachi-gradle-plugin").projectDir = file("gradle-plugin")
