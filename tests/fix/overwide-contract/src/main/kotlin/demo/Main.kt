package demo

fun main() {
    println(greet("world"))
    println(shout("hey"))
    println("name".describe())
    println(length("abc"))
    println(widen("x"))
    println(kind("y"))
    println(Banner("title").render())
    println(callCrlf())
}

/** Greets [name]. */
fun greet(name: String?): String {
    val shown = name ?: "stranger"
    return "Hello, $shown (${name?.length ?: 0} letters, ${name!!.trim()})"
}

fun shout(text: String? = null): String = text?.uppercase() ?: ""

fun String?.describe(): String = this?.let { "[$it]" } ?: "[]"

fun length(value: String?): Int {
    if (value == null) return 0
    return value.length
}

fun widen(value: String?): String {
    var copy = value
    copy = null
    return copy ?: "none"
}

fun kind(value: String?): String = when (value) {
    null -> "nothing"
    else -> "something"
}

class Banner(private val title: String?) {
    fun render(): String = "== ${title?.trim()} =="
}
