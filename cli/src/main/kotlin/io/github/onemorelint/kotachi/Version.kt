package io.github.onemorelint.kotachi

import java.util.Properties

object Version {
    /** The version the build stamped into the distribution (see `gradle.properties`). */
    val current: String by lazy {
        val properties = Properties()
        Version::class.java.getResourceAsStream("/io/github/onemorelint/kotachi/kotachi.properties")?.use {
            properties.load(it)
        }
        properties.getProperty("version") ?: "unknown"
    }
}
