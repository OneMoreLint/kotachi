package demo.shared

expect fun platformName(): String

fun greeting(): String = "hello from ${platformName()}"

// Reported: common code nothing calls.
fun farewell(): String = "bye"

// Not reported: the iOS sources, which kotachi does not compile, call it.
fun iosOnlyHelper(): String = "ios"

// Reported as test-only: only the JVM tests call it.
fun testedOnly(): Int = 1

// Reported as test-only: common tests see internal declarations too.
internal fun internalTestedOnly(): Int = 2

expect class Clock() {
    fun now(): Long
}

expect class Lock()

fun stamp(): String = "${Clock().now()} ${Lock()}"

// An intermediate source set (jvmAndIosMain) holds the actual.
expect fun lineSeparator(): String

fun lines(vararg parts: String): String = parts.joinToString(lineSeparator())

// Reported: an expect and its actuals that nothing calls.
expect fun deviceName(): String
