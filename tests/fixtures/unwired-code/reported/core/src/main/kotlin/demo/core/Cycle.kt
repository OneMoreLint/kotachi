package demo.core

// Mutual recursion: each refers to the other, nothing else refers to either.
fun isEven(n: Int): Boolean = if (n == 0) true else isOdd(n - 1)

fun isOdd(n: Int): Boolean = if (n == 0) false else isEven(n - 1)

class Formatter(private val prefix: String) {
    fun format(text: String): String = prefix + text

    fun formatAll(texts: List<String>): List<String> = texts.map { format(it) }
}

fun formatForTest(text: String): String = "[test] $text"
