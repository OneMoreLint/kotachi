// kotachi-ignore-file[write-only-state]: the debugger reads the state
package demo

fun main() {
    println(used())
    println(alsoUsed())
    println(third())
    println(fourth())
    println(fifth())
}

// kotachi-ignore[unwired-code]: called by the plugin host
fun used(): Int = 1

fun alsoUsed(): Int = 2 // kotachi-ignore[unwired-code]: reflection

// Spring calls it by reflection.
@Suppress("kotachi:unwired-code")
fun third(): Int = 3

// The bean factory reads it.
@Suppress("kotachi:unwired-code", "MagicNumber")
fun fourth(): Int = 4

// kotachi-ignore[unwired-code, long-file]: kept for the plugin API
fun fifth(): Int = 5
