rootProject.name = "kotachi"

dependencyResolutionManagement {
    repositories { mavenCentral() }
}

include(":semantic", ":cli", ":detekt-rules")
