package io.pfaulabs.kotachi

import java.util.Properties

internal object Version {
    /** The version the build stamped into the distribution (see `gradle.properties`). */
    val current: String by lazy {
        val properties = Properties()
        Version::class.java.getResourceAsStream("/io/pfaulabs/kotachi/kotachi.properties")?.use {
            properties.load(it)
        }
        properties.getProperty("version") ?: "unknown"
    }
}
