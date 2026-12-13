package demo.core

// Regression (corpus key collisions): file-private names repeat across files, overloads
// differ only in type-parameter bounds, and enum entry bodies have members without an fq name.
private val tag = "a"

private fun describe(): String = tag

fun first(): String = describe()

interface Named

interface Sized

object NamedThing : Named

object SizedThing : Sized

fun <T : Named> T.label(): String = "named"

fun <T : Sized> T.label(): String = "sized"

enum class Mode {
    FAST {
        override fun speed() = 2
    },
    SLOW {
        override fun speed() = 1
    },
    ;

    abstract fun speed(): Int
}
