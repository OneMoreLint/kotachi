package demo.lib

// Public API of a published library: callers live in other builds.
fun parse(text: String): List<String> = text.split(',').map { normalize(it) }

class Parser {
    fun parse(text: String): List<String> = demo.lib.parse(text)
}

internal fun normalize(token: String): String = token.trim()

// Internal and unused: no other build can call it.
internal fun unusedInternal(): Int = 42

internal class Hidden {
    fun visibleButUnreachable(): Int = 1
}
