package io.github.onemorelint.kotachi

/**
 * Progress lines on stderr, and only when stderr is a terminal. The launcher script tells
 * the JVM whether it is (`-Dkotachi.stderr.tty`), since Java cannot ask about stderr alone.
 */
class Progress(private val enabled: Boolean) {
    fun say(message: String) {
        if (enabled) {
            System.err.println("kotachi: $message…")
        }
    }

    companion object {
        fun fromEnvironment(): Progress = Progress(isTerminal("kotachi.stderr.tty"))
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
