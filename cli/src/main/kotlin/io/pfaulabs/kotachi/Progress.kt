package io.pfaulabs.kotachi

import java.io.PrintStream

/**
 * Progress lines on stderr, and only when stderr is a terminal. The launcher script tells
 * the JVM whether it is (`-Dkotachi.stderr.tty`), since Java cannot ask about stderr alone.
 */
internal class Progress(private val enabled: Boolean, private val err: PrintStream) {
    fun say(message: String) {
        if (enabled) {
            err.println("kotachi: $message…")
        }
    }

    companion object {
        fun fromEnvironment(err: PrintStream): Progress = Progress(isTerminal("kotachi.stderr.tty"), err)
    }
}

/**
 * Unix launchers pass `-Dkotachi.stdout.tty` and `-Dkotachi.stderr.tty` from `[ -t 1 ]` and
 * `[ -t 2 ]`. When unset (for example on Windows), fall back to [System.console].
 */
internal fun isTerminal(property: String): Boolean = when (System.getProperty(property)) {
    "true" -> true
    "false" -> false
    else -> System.console() != null
}
