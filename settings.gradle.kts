pluginManagement {
    includeBuild("build-logic")
}

rootProject.name = "kotachi"

enableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS")

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories { mavenCentral() }
}

include(":semantic", ":cli", ":detekt-rules")
